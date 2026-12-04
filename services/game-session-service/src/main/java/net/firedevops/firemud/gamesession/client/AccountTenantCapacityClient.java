package net.firedevops.firemud.gamesession.client;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Deadline;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import net.firedevops.firemud.account.v1.AccountServiceGrpc;
import net.firedevops.firemud.account.v1.AccountServiceGrpc.AccountServiceBlockingStub;
import net.firedevops.firemud.account.v1.CommitTenantCapacityAdmissionRequest;
import net.firedevops.firemud.account.v1.CommitTenantCapacityAdmissionResponse;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;

/**
 * Unregistered exact Account capacity adapter. It performs no admission or owner activation CAS.
 */
public final class AccountTenantCapacityClient
    extends AbstractReloadingBlockingGrpcClient<AccountServiceGrpc.AccountServiceBlockingStub> {
  private final String namespace;
  private final Clock clock;
  private final String expectedPeer;

  public AccountTenantCapacityClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      String namespace,
      Clock clock) {
    super(
        endpoints,
        requireFileBackedMtls(tls, "Tenant capacity commitment"),
        channels,
        AccountTenantCapacityClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(namespace))
      throw new IllegalArgumentException("Namespace required");
    this.namespace = namespace;
    this.expectedPeer = "spiffe://firemud/ns/" + namespace + "/sa/account-service";
    this.clock = Objects.requireNonNull(clock);
  }

  private static final long MAX_CLOCK_BRACKET_MILLIS = 50;
  private static final int MAX_CLOCK_BRACKETS = 3;

  public void init() throws IOException {
    requireNoAmbientSql("Capacity client initialization requires no SQL transaction");
    initOnce("Capacity client is closed", "Account capacity unavailable");
  }

  /**
   * The caller must obtain its typed context from current owned player state, not text/metadata.
   * Retries retain this exact request. The Account call consumes the remaining absolute admission
   * budget, capped at five seconds and the incoming deadline. A timeout or an inexact response
   * leaves the commitment indeterminate. Collect read-only evidence for the original attempt first;
   * only replay this mutation with the exact original request when reconciliation permits it.
   */
  public Result commit(Request request, long absoluteDeadlineMillis) {
    var response =
        invoke(
            request,
            absoluteDeadlineMillis,
            AccountServiceBlockingStub::commitTenantCapacityAdmission);
    return readCommitResult(request, response);
  }

  public enum SendDisposition {
    AUTHORIZE_NEW,
    READ_RETAINED,
    EXPIRED_UNSENT
  }

  /** A creating claim carries the admitted slot until the client decides whether to invoke. */
  public record SendClaim(
      SendDisposition disposition, Consumer<Boolean> finish, Refusal retainedDenial) {
    public SendClaim(SendDisposition disposition, Consumer<Boolean> finish) {
      this(disposition, finish, null);
    }

    public SendClaim {
      Objects.requireNonNull(disposition);
      Objects.requireNonNull(finish);
      if (retainedDenial != null
          && (disposition != SendDisposition.READ_RETAINED
              || retainedDenial.durableDenialId() == null)) {
        throw new IllegalArgumentException("A claim denial requires exact retained evidence");
      }
    }
  }

  public Result commitWithOwnedSendBoundary(
      Request request,
      long absoluteDeadlineMillis,
      BiFunction<Long, Deadline, SendClaim> authorize) {
    return commitWithOwnedSendBoundary(request, absoluteDeadlineMillis, null, authorize);
  }

  public Result commitWithOwnedSendBoundary(
      Request request,
      long absoluteDeadlineMillis,
      Deadline enclosingDeadline,
      BiFunction<Long, Deadline, SendClaim> authorize) {
    return invoke(
        request,
        absoluteDeadlineMillis,
        enclosingDeadline,
        (stub, wire) -> {
          // Never acquire a durable claim when the original RPC budget is already exhausted.
          Deadline rpcDeadline = stub.getCallOptions().getDeadline();
          long sampledMillis = clock.millis();
          long remainingMillis = rpcDeadline.timeRemaining(TimeUnit.MILLISECONDS);
          if (remainingMillis <= 0 || sampledMillis >= absoluteDeadlineMillis) {
            throw Status.DEADLINE_EXCEEDED.asRuntimeException();
          }
          Context caller = Context.current();
          if (caller.isCancelled()) throw Status.CANCELLED.asRuntimeException();
          long sendClaimDeadlineMillis =
              Math.min(absoluteDeadlineMillis, Math.addExact(sampledMillis, remainingMillis));
          SendClaim claim = authorize.apply(sendClaimDeadlineMillis, rpcDeadline);
          if (claim.retainedDenial() != null) {
            throw CapacityRefusedException.retainedAdmissionDenial(claim.retainedDenial());
          }
          return switch (claim.disposition()) {
            case AUTHORIZE_NEW -> {
              var send =
                  new CreatingSendBoundary(
                      request, claim, rpcDeadline, caller, absoluteDeadlineMillis);
              try {
                send.requireOpen();
                yield readCommitResult(
                    request, stub.withInterceptors(send).commitTenantCapacityAdmission(wire));
              } finally {
                send.finish(send.bodyDelegateEntered);
              }
            }
            case READ_RETAINED ->
                readRetainedReservationOrDenial(stub, wire, request, absoluteDeadlineMillis);
            case EXPIRED_UNSENT -> throw Status.DEADLINE_EXCEEDED.asRuntimeException();
          };
        });
  }

  private static Status localStop(Deadline deadline, Context caller) {
    return deadline.isExpired() ? Status.DEADLINE_EXCEEDED : Contexts.statusFromCancelled(caller);
  }

  /** Per-call interceptor on the synchronous creating unary RPC. */
  private final class CreatingSendBoundary implements ClientInterceptor {
    private final Request request;
    private final SendClaim claim;
    private final Deadline sendDeadline;
    private final Context caller;
    private final Instant wallCutoff;
    private boolean bodyDelegateEntered;
    private boolean finished;

    private CreatingSendBoundary(
        Request request,
        SendClaim claim,
        Deadline deadline,
        Context caller,
        long absoluteDeadlineMillis) {
      this.request = request;
      this.claim = claim;
      this.caller = caller;
      // Match the precision of the durable Game Session charge.
      Instant evidenceExpiry =
          request.evidence().applicationExpiresAt().truncatedTo(ChronoUnit.MICROS);
      Instant admissionCutoff = Instant.ofEpochMilli(absoluteDeadlineMillis);
      wallCutoff = evidenceExpiry.isBefore(admissionCutoff) ? evidenceExpiry : admissionCutoff;
      Deadline sampledAt = Deadline.after(0, TimeUnit.NANOSECONDS);
      Duration remaining = Duration.between(clock.instant(), wallCutoff);
      long rpcRemainingNanos = Math.max(0, deadline.timeRemaining(TimeUnit.NANOSECONDS));
      Duration bounded =
          remaining.compareTo(Duration.ofNanos(rpcRemainingNanos)) > 0
              ? Duration.ofNanos(rpcRemainingNanos)
              : remaining;
      sendDeadline =
          deadline.minimum(
              sampledAt.offset(bounded.isNegative() ? 0 : bounded.toNanos(), TimeUnit.NANOSECONDS));
    }

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
        MethodDescriptor<ReqT, RespT> method, CallOptions options, Channel next) {
      ClientCall<ReqT, RespT> call;
      try {
        call = next.newCall(method, options);
      } catch (RuntimeException failure) {
        // Channel call construction has not received the creating request body and cannot
        // have entered this call's send delegate.
        finish(false);
        throw new SendClaimNotInvoked(request, Status.UNAVAILABLE.withCause(failure));
      }
      return new SimpleForwardingClientCall<>(call) {
        @Override
        public void start(Listener<RespT> listener, Metadata headers) {
          try {
            super.start(listener, headers);
          } catch (RuntimeException failure) {
            finish(false);
            throw new SendClaimNotInvoked(request, Status.UNAVAILABLE.withCause(failure));
          }
        }

        @Override
        public void sendMessage(ReqT message) {
          // Call setup can consume the remaining budget. Only this call can hand the creating
          // request to gRPC, so a stop here proves that the Account handler cannot receive it.
          requireOpen();
          bodyDelegateEntered = true;
          try {
            super.sendMessage(message);
          } finally {
            // Entry to the delegate makes delivery ambiguous, including on a throw.
            finish(true);
          }
        }
      };
    }

    private void requireOpen() {
      Status stopped =
          clock.instant().isBefore(wallCutoff)
              ? localStop(sendDeadline, caller)
              : Status.DEADLINE_EXCEEDED;
      if (stopped != null) {
        finish(false);
        throw new SendClaimNotInvoked(request, stopped);
      }
    }

    private void finish(boolean mayHaveSent) {
      if (!finished) {
        finished = true;
        claim.finish().accept(mayHaveSent);
      }
    }
  }

  /** Local evidence that the Account creating request body was never handed to gRPC. */
  public static final class SendClaimNotInvoked extends StatusRuntimeException {
    private final UUID attemptId;
    private final String mutationDigest;

    private SendClaimNotInvoked(Request request, Status stopped) {
      super(stopped);
      attemptId = request.admissionAttemptId();
      mutationDigest = request.mutationDigest();
    }

    public boolean matches(Request request) {
      return attemptId.equals(request.admissionAttemptId())
          && mutationDigest.equals(request.mutationDigest());
    }
  }

  /** Reads eligible retained custody with the original bounded Account call. */
  public Result readRetainedReservationOrDenial(Request request, long absoluteDeadlineMillis) {
    return invoke(
        request,
        absoluteDeadlineMillis,
        (stub, wire) ->
            readRetainedReservationOrDenial(stub, wire, request, absoluteDeadlineMillis));
  }

  private Result readRetainedReservationOrDenial(
      AccountServiceBlockingStub stub,
      CommitTenantCapacityAdmissionRequest wire,
      Request request,
      long absoluteDeadlineMillis) {
    Deadline deadline = stub.getCallOptions().getDeadline();
    Context caller = Context.current();
    requireRetainedReadOpen(deadline, caller, absoluteDeadlineMillis);
    final CommitTenantCapacityAdmissionResponse reservation;
    try {
      reservation = stub.readTenantCapacityAdmissionReservation(wire);
    } catch (StatusRuntimeException unavailable) {
      if (unavailable.getStatus().getCode() != Status.Code.UNAVAILABLE) throw unavailable;
      requireRetainedReadOpen(deadline, caller, absoluteDeadlineMillis);
      // Account may have committed after the reservation read. The outcome read
      // corroborates the exact reservation or proves a denial under the same deadline.
      return readRetainedOutcome(request, stub.readTenantCapacityAdmissionOutcome(wire));
    }
    try {
      return TenantCapacityAdmissionGrpcCodec.requireResponse(request, reservation);
    } catch (IllegalArgumentException inexactResponse) {
      throw Status.UNKNOWN
          .withDescription("Account retained reservation was not proven")
          .asRuntimeException();
    }
  }

  private void requireRetainedReadOpen(
      Deadline deadline, Context caller, long absoluteDeadlineMillis) {
    if (clock.millis() >= absoluteDeadlineMillis)
      throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    Status stopped = localStop(deadline, caller);
    if (stopped != null) throw stopped.asRuntimeException();
  }

  private static Result readCommitResult(
      Request request, CommitTenantCapacityAdmissionResponse response) {
    try {
      var refusal = TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, response);
      if (refusal.isPresent()) throw new CapacityRefusedException(refusal.orElseThrow());
      // Exact retry may replay an expired/terminal reservation. The final owner still checks it.
      return TenantCapacityAdmissionGrpcCodec.requireResponse(request, response);
    } catch (IllegalArgumentException inexactResponse) {
      throw Status.UNKNOWN
          .withDescription("Account capacity commitment response was inexact")
          .asRuntimeException();
    }
  }

  /**
   * Reads the exact original outcome without granting a second commit. Recovery usually follows an
   * expired or cancelled admission call, so the read runs in a forked Context bounded only by its
   * own absolute deadline and the five-second cap.
   */
  public Result readRetainedAdmissionOutcome(Request request, long absoluteDeadlineMillis) {
    Context recovery = Context.current().fork();
    Context previous = recovery.attach();
    try {
      return readRetainedOutcome(
          request,
          invoke(
              request,
              absoluteDeadlineMillis,
              AccountServiceBlockingStub::readTenantCapacityAdmissionOutcome));
    } finally {
      recovery.detach(previous);
    }
  }

  /** Live admission must respect the incoming cancellation and deadline. */
  public Result readRetainedAdmissionOutcomeWithinCaller(
      Request request, long absoluteDeadlineMillis, Deadline admissionDeadline) {
    return readRetainedOutcome(
        request,
        invoke(
            request,
            absoluteDeadlineMillis,
            Objects.requireNonNull(admissionDeadline),
            (stub, wire) -> {
              requireRetainedReadOpen(
                  stub.getCallOptions().getDeadline(), Context.current(), absoluteDeadlineMillis);
              return stub.readTenantCapacityAdmissionOutcome(wire);
            }));
  }

  private static Result readRetainedOutcome(
      Request request, CommitTenantCapacityAdmissionResponse response) {
    try {
      var refusal = TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, response);
      if (refusal.isPresent()) {
        var denial = refusal.orElseThrow();
        if (denial.durableDenialId() == null) throw new IllegalArgumentException();
        throw CapacityRefusedException.retainedAdmissionDenial(denial);
      }
      return TenantCapacityAdmissionGrpcCodec.requireResponse(request, response);
    } catch (IllegalArgumentException inexactResponse) {
      throw Status.UNKNOWN
          .withDescription("Account retained admission outcome was not proven")
          .asRuntimeException();
    }
  }

  /** Grants settlement evidence only for a durable denial. */
  public Refusal readRetainedAdmissionDenial(Request request, long absoluteDeadlineMillis) {
    try {
      readRetainedAdmissionOutcome(request, absoluteDeadlineMillis);
    } catch (CapacityRefusedException denial) {
      return new Refusal(denial.code(), denial.durableDenialId());
    }
    throw Status.UNKNOWN
        .withDescription("Account retained admission denial was not proven")
        .asRuntimeException();
  }

  private <T> T invoke(
      Request request,
      long absoluteDeadlineMillis,
      BiFunction<AccountServiceBlockingStub, CommitTenantCapacityAdmissionRequest, T> call) {
    return invoke(request, absoluteDeadlineMillis, null, call);
  }

  private <T> T invoke(
      Request request,
      long absoluteDeadlineMillis,
      Deadline enclosingDeadline,
      BiFunction<AccountServiceBlockingStub, CommitTenantCapacityAdmissionRequest, T> call) {
    long maximumMillis =
        TimeUnit.SECONDS.toMillis(TenantCapacityAdmissionGrpcCodec.CALL_DEADLINE_SECONDS);
    Deadline maximum = Deadline.after(maximumMillis, TimeUnit.MILLISECONDS);
    if (enclosingDeadline != null) maximum = maximum.minimum(enclosingDeadline);
    requireNoAmbientSql("Capacity request requires no ambient SQL");
    // Bracket the wall-clock read with monotonic samples and anchor on the earlier edge, so the
    // conversion can only shorten the caller budget. A bracket widened by a pause would waste
    // that pause, so it is sampled again while the invocation cap still allows.
    Deadline sampledAt;
    Instant sampledInstant;
    int brackets = 0;
    do {
      sampledAt = Deadline.after(0, TimeUnit.NANOSECONDS);
      sampledInstant = clock.instant();
    } while (bracketWastesBudget(sampledAt, sampledInstant, absoluteDeadlineMillis)
        && ++brackets < MAX_CLOCK_BRACKETS
        && !maximum.isExpired());
    var wire = TenantCapacityAdmissionGrpcCodec.toRequest(request);
    if (request.context().owner() != TenantCapacityAdmission.Owner.GAME_SESSION
        || !namespace.equals(request.targetNamespace()))
      throw new IllegalArgumentException("Exact Game Session context required");
    Deadline deadline =
        selectDeadline(
            maximum,
            sampledAt,
            Context.current().getDeadline(),
            absoluteDeadlineMillis,
            sampledInstant);
    try {
      return withPublishedInitializedStub(
          "Account capacity unavailable",
          stub -> {
            if (deadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
            var bounded =
                stub.withDeadline(deadline)
                    .withMaxOutboundMessageSize(
                        TenantCapacityAdmissionGrpcCodec.MAX_REQUEST_WIRE_BYTES)
                    .withMaxInboundMessageSize(
                        TenantCapacityAdmissionGrpcCodec.MAX_RESPONSE_WIRE_BYTES);
            return call.apply(bounded, wire);
          });
    } catch (StatusRuntimeException failure) {
      throw TenantCapacityAdmissionGrpcCodec.validateFailure(failure);
    }
  }

  /**
   * A bracket is retried when it is wide, or when the pause inside it already used up a budget that
   * the wall sample still shows as positive.
   */
  private static boolean bracketWastesBudget(
      Deadline sampledAt, Instant sampledInstant, long absoluteDeadlineMillis) {
    long bracketMillis = -sampledAt.timeRemaining(TimeUnit.MILLISECONDS);
    long wallRemainingMillis = absoluteDeadlineMillis - sampledInstant.toEpochMilli();
    return bracketMillis > MAX_CLOCK_BRACKET_MILLIS
        || (wallRemainingMillis > 0 && bracketMillis >= wallRemainingMillis);
  }

  /** Converts paired clock samples without resetting the invocation or incoming cap. */
  static Deadline selectDeadline(
      Deadline maximum,
      Deadline sampledAt,
      Deadline incoming,
      long absoluteDeadlineMillis,
      Instant sampledInstant) {
    Duration maximumBudget =
        Duration.ofSeconds(TenantCapacityAdmissionGrpcCodec.CALL_DEADLINE_SECONDS);
    Duration remaining =
        Duration.between(sampledInstant, Instant.ofEpochMilli(absoluteDeadlineMillis));
    // Cap before converting to nanos: extreme epoch-millisecond deadlines may exceed long nanos.
    long remainingNanos =
        remaining.isNegative()
            ? 0
            : (remaining.compareTo(maximumBudget) > 0 ? maximumBudget : remaining).toNanos();
    Deadline absoluteDeadline = sampledAt.offset(remainingNanos, TimeUnit.NANOSECONDS);
    Deadline selected = maximum.minimum(absoluteDeadline);
    return incoming == null ? selected : selected.minimum(incoming);
  }

  /** Exact Account domain refusal without a capacity commitment. */
  public static final class CapacityRefusedException extends IllegalStateException {
    private final TenantCapacityAdmissionGrpcCodec.Failure code;
    private final UUID durableDenialId;

    private CapacityRefusedException(TenantCapacityAdmissionGrpcCodec.Refusal refusal) {
      super(refusal.code().name());
      this.code = refusal.code();
      this.durableDenialId = refusal.durableDenialId();
    }

    /** Replays a denial after the local owner verifies its exact retained binding. */
    public static CapacityRefusedException retainedAdmissionDenial(Refusal denial) {
      if (denial == null || denial.durableDenialId() == null) {
        throw new IllegalArgumentException("A retained capacity denial requires its decision ID");
      }
      return new CapacityRefusedException(denial);
    }

    public TenantCapacityAdmissionGrpcCodec.Failure code() {
      return code;
    }

    /** The exact Account denial receipt, if the authenticated response carried one. */
    public UUID durableDenialId() {
      return durableDenialId;
    }
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    String target = endpoints.getAccountService();
    if (target == null || target.isBlank()) {
      return null;
    }
    // Supported targets are a plain host:port or dns:///host:port. Any other resolver scheme
    // fails the address checks below and is refused.
    boolean dnsTarget = target.regionMatches(true, 0, "dns:/", 0, 5);
    // The gRPC DNS provider accepts only the lowercase scheme. A single-slash path has no
    // authority, so write it in the canonical empty-authority form.
    if (dnsTarget) target = "dns:" + (target.startsWith("//", 4) ? "" : "//") + target.substring(4);
    try {
      String endpoint = target;
      if (dnsTarget) {
        URI resolver = URI.create(target);
        String path = resolver.getPath();
        // The pinned gRPC DNS provider ignores a resolver authority, so refuse one.
        if (resolver.getRawAuthority() != null
            || path == null
            || path.length() <= 1
            || path.indexOf('/', 1) >= 0
            || resolver.getRawQuery() != null
            || resolver.getRawFragment() != null) {
          return null;
        }
        endpoint = path.substring(1);
      }
      URI address = URI.create("grpc://" + endpoint);
      int port = address.getPort();
      if (address.getHost() != null
          && address.getRawUserInfo() == null
          && address.getRawPath().isEmpty()
          && address.getRawQuery() == null
          && address.getRawFragment() == null
          && port > 0
          && port <= 65535) {
        // Give every bare address an explicit DNS target: the shared builder splits bare targets
        // on colons (IPv6), and a host named like a scheme (dns:7443) would read as one.
        if (!dnsTarget) {
          return new URI("dns", "", "/" + endpoint, null).toASCIIString();
        }
        return target;
      }
    } catch (IllegalArgumentException | URISyntaxException ignored) {
      // Treat a malformed address as an absent explicit target.
    }
    return null;
  }

  @Override
  protected String defaultTarget() {
    throw new IllegalStateException("Explicit private Account capacity target is required");
  }

  @Override
  protected boolean channelRetriesEnabled() {
    // Even a trailers-only failure is indeterminate until the exact original is reconciled.
    return false;
  }

  @Override
  protected AccountServiceGrpc.AccountServiceBlockingStub buildStub(ManagedChannel channel) {
    return AccountServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(expectedPeer))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(expectedPeer));
  }
}
