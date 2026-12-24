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
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.account.v1.AccountServiceGrpc;
import net.firedevops.firemud.account.v1.AccountServiceGrpc.AccountServiceBlockingStub;
import net.firedevops.firemud.account.v1.CommitTenantCapacityAdmissionRequest;
import net.firedevops.firemud.account.v1.CommitTenantCapacityAdmissionResponse;
import net.firedevops.firemud.common.account.capacity.FinalizedCapacityRetirementGrpcCodec;
import net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt;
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
import net.firedevops.firemud.gamesession.OperationDeadline;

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
  private static final Duration TRANSPORT_WALL_SAMPLING_HEADROOM = Duration.ofMillis(1);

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
    return commit(request, legacyDeadline(absoluteDeadlineMillis, null));
  }

  public Result commit(Request request, OperationDeadline deadline) {
    var caller = Context.current();
    var operation = deadline.withLimit(caller.getDeadline());
    return invoke(
        request,
        operation,
        (stub, wire) -> {
          var effective = operation.withLimit(stub.getCallOptions().getDeadline());
          var response = stub.commitTenantCapacityAdmission(wire);
          final Result result;
          try {
            result = readCommitResult(request, response);
          } catch (CapacityRefusedException denial) {
            requireBudgetOpen(effective, caller);
            throw denial;
          }
          // A late result does not prove this mutation went unsent.
          requireBudgetOpen(effective, caller);
          return result;
        });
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
    return invokeWithOwnedSendBoundary(
        request,
        legacyDeadline(absoluteDeadlineMillis, enclosingDeadline),
        deadline -> {
          var sample = deadline.sampleWallProjection(clock);
          var narrowed = sample.conservative();
          final long cutoff;
          try {
            cutoff = narrowed.toEpochCutoff(Clock.fixed(sample.instant(), ZoneOffset.UTC));
          } catch (IllegalStateException expired) {
            throw Status.DEADLINE_EXCEEDED.withCause(expired).asRuntimeException();
          }
          return new AuthorizedSend(narrowed, authorize.apply(cutoff, narrowed.toGrpcDeadline()));
        });
  }

  public Result commitWithOwnedSendBoundary(
      Request request,
      OperationDeadline deadline,
      Function<OperationDeadline, SendClaim> authorize) {
    return invokeWithOwnedSendBoundary(
        request, deadline, effective -> new AuthorizedSend(effective, authorize.apply(effective)));
  }

  private record AuthorizedSend(OperationDeadline deadline, SendClaim claim) {}

  private Result invokeWithOwnedSendBoundary(
      Request request,
      OperationDeadline deadline,
      Function<OperationDeadline, AuthorizedSend> authorize) {
    var operation = deadline.withLimit(Context.current().getDeadline());
    return invoke(
        request,
        operation,
        (stub, wire) -> {
          var bounded = operation.withLimit(stub.getCallOptions().getDeadline());
          // The wall clock may have moved since invoke projected the stub deadline.
          var effective = bounded.withLimit(bounded.toGrpcDeadline(clock));
          if (effective.remainingNanos() < TimeUnit.MILLISECONDS.toNanos(1)) {
            throw Status.DEADLINE_EXCEEDED.asRuntimeException();
          }
          Context caller = Context.current();
          if (caller.isCancelled()) throw Status.CANCELLED.asRuntimeException();
          var authorized = authorize.apply(effective);
          var ownedBudget = authorized.deadline();
          var claim = authorized.claim();
          if (claim.retainedDenial() != null) {
            requireBudgetOpen(ownedBudget, caller);
            throw CapacityRefusedException.retainedAdmissionDenial(claim.retainedDenial());
          }
          return switch (claim.disposition()) {
            case AUTHORIZE_NEW -> {
              CreatingSendBoundary send;
              try {
                send = new CreatingSendBoundary(request, claim, ownedBudget, caller);
              } catch (RuntimeException stopped) {
                claim.finish().accept(false);
                throw stopped;
              }
              try {
                send.retainInitialCutoff();
                var response = stub.withInterceptors(send).commitTenantCapacityAdmission(wire);
                Result result;
                try {
                  result = readCommitResult(request, response);
                } catch (CapacityRefusedException denial) {
                  send.requireResultOpen();
                  throw denial;
                }
                // A valid reply can be late without proving the creating request went unsent.
                send.requireResultOpen();
                yield result;
              } finally {
                send.finish(send.bodyDelegateEntered);
              }
            }
            case READ_RETAINED -> readRetainedReservationOrDenial(stub, wire, request, ownedBudget);
            case EXPIRED_UNSENT -> throw Status.DEADLINE_EXCEEDED.asRuntimeException();
          };
        });
  }

  private Status localStop(OperationDeadline deadline, Context caller) {
    return deadline.isExpiredIncludingWallCutoff(clock)
        ? Status.DEADLINE_EXCEEDED
        : Contexts.statusFromCancelled(caller);
  }

  /** Per-call interceptor on the synchronous creating unary RPC. */
  private final class CreatingSendBoundary implements ClientInterceptor {
    private final Request request;
    private final SendClaim claim;
    private final OperationDeadline sendDeadline;
    private final Context caller;
    private Deadline initialCutoff;
    private Deadline transportCutoff;
    private boolean bodyDelegateEntered;
    private boolean finished;

    private CreatingSendBoundary(
        Request request, SendClaim claim, OperationDeadline deadline, Context caller) {
      this.request = request;
      this.claim = claim;
      this.caller = caller;
      // The evidence has its own physical expiry at the precision of the retained SQL charge.
      sendDeadline =
          deadline.withWallLimit(
              clock, request.evidence().applicationExpiresAt().truncatedTo(ChronoUnit.MICROS));
    }

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
        MethodDescriptor<ReqT, RespT> method, CallOptions options, Channel next) {
      ClientCall<ReqT, RespT> call;
      Deadline cutoff;
      try {
        cutoff =
            sendDeadline
                .sampleWallProjection(clock, TRANSPORT_WALL_SAMPLING_HEADROOM)
                .conservative()
                .withLimit(initialCutoff)
                .withLimit(options.getDeadline())
                .toGrpcDeadline();
        call = next.newCall(method, options.withDeadline(cutoff));
        transportCutoff = cutoff;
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
          requireOpen(cutoff);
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

    private void retainInitialCutoff() {
      initialCutoff = requireOpen(null).toGrpcDeadline();
    }

    private OperationDeadline requireOpen(Deadline cutoff) {
      for (int bracket = 0; bracket < MAX_CLOCK_BRACKETS; bracket++) {
        var sample = sendDeadline.sampleWallProjection(clock);
        var conservative = sample.conservative();
        if (conservative.isExpired() || (cutoff != null && cutoff.isExpired())) break;
        var stopped = Contexts.statusFromCancelled(caller);
        if (stopped != null) {
          finish(false);
          throw new SendClaimNotInvoked(request, stopped);
        }
        if (cutoff == null || !conservative.toGrpcDeadline().isBefore(cutoff)) {
          return conservative;
        }
        if (sample.forTransportComparison().isBefore(cutoff)) break;
        // The sampling window straddled the transport cutoff. A fresh bracket may
        // prove the budget fits; an unresolved bracket cannot authorize the send.
      }
      finish(false);
      throw new SendClaimNotInvoked(request, Status.DEADLINE_EXCEEDED);
    }

    private void requireResultOpen() {
      var stopped = localStop(sendDeadline, caller);
      if (stopped != null) throw stopped.asRuntimeException();
      if (transportCutoff == null || transportCutoff.isExpired()) {
        throw Status.DEADLINE_EXCEEDED.asRuntimeException();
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

  /**
   * Delivers one retained terminal receipt. Any failure leaves the outcome unknown, so the caller
   * redelivers the same receipt; only the exact acknowledgement settles it.
   */
  public void retireFinalized(
      FinalizedCapacityTerminalReceipt receipt, OperationDeadline deadline) {
    var operation = deadline.withLimit(Context.current().getDeadline());
    invoke(
        receipt.execution().request(),
        operation,
        (stub, attempt) -> {
          var response =
              stub.retireFinalizedTenantCapacity(
                  FinalizedCapacityRetirementGrpcCodec.toRequest(receipt));
          try {
            FinalizedCapacityRetirementGrpcCodec.requireResponse(receipt, response);
          } catch (IllegalArgumentException inexactResponse) {
            throw Status.UNKNOWN
                .withDescription("Account capacity retirement was not proven")
                .asRuntimeException();
          }
          return receipt;
        });
  }

  /** Reads eligible retained custody with the original bounded Account call. */
  public Result readRetainedReservationOrDenial(Request request, long absoluteDeadlineMillis) {
    return readRetainedReservationOrDenial(request, legacyDeadline(absoluteDeadlineMillis, null));
  }

  public Result readRetainedReservationOrDenial(Request request, OperationDeadline deadline) {
    var operation = deadline.withLimit(Context.current().getDeadline());
    return invoke(
        request,
        operation,
        (stub, wire) -> readRetainedReservationOrDenial(stub, wire, request, operation));
  }

  private Result readRetainedReservationOrDenial(
      AccountServiceBlockingStub stub,
      CommitTenantCapacityAdmissionRequest wire,
      Request request,
      OperationDeadline deadline) {
    Context caller = Context.current();
    requireBudgetOpen(deadline, caller);
    var reservationDeadline =
        deadline.withLimit(stub.getCallOptions().getDeadline()).toGrpcDeadline(clock);
    var retainedBudget = deadline.withLimit(reservationDeadline);
    if (reservationDeadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    final CommitTenantCapacityAdmissionResponse reservation;
    try {
      reservation =
          stub.withDeadline(reservationDeadline).readTenantCapacityAdmissionReservation(wire);
    } catch (StatusRuntimeException unavailable) {
      if (unavailable.getStatus().getCode() != Status.Code.UNAVAILABLE) throw unavailable;
      requireBudgetOpen(retainedBudget, caller);
      // Account may have committed after the reservation read. The outcome read
      // corroborates the exact reservation or proves a denial under the same deadline.
      var fallbackDeadline = retainedBudget.toGrpcDeadline(clock);
      if (fallbackDeadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
      var response = stub.withDeadline(fallbackDeadline).readTenantCapacityAdmissionOutcome(wire);
      var fallbackBudget = retainedBudget.withLimit(fallbackDeadline);
      requireBudgetOpen(fallbackBudget, caller);
      return readRetainedOutcome(request, response, fallbackBudget, caller);
    }
    requireBudgetOpen(retainedBudget, caller);
    final Result result;
    try {
      result = TenantCapacityAdmissionGrpcCodec.requireResponse(request, reservation);
    } catch (IllegalArgumentException inexactResponse) {
      throw Status.UNKNOWN
          .withDescription("Account retained reservation was not proven")
          .asRuntimeException();
    }
    requireBudgetOpen(retainedBudget, caller);
    return result;
  }

  private void requireBudgetOpen(OperationDeadline deadline, Context caller) {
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
   * Reads the exact original outcome without granting a second commit. Recovery can outlive the
   * cancelled admission Context and has its own deadline.
   */
  public Result readRetainedAdmissionOutcome(Request request, long absoluteDeadlineMillis) {
    return readRetainedAdmissionOutcome(
        request, () -> legacyDeadline(absoluteDeadlineMillis, null));
  }

  public Result readRetainedAdmissionOutcome(Request request, OperationDeadline deadline) {
    return readRetainedAdmissionOutcome(request, () -> deadline);
  }

  private Result readRetainedAdmissionOutcome(
      Request request, Supplier<OperationDeadline> deadline) {
    Context recovery = Context.current().fork();
    Context previous = recovery.attach();
    try {
      return readRetainedAdmissionOutcome(request, deadline.get(), recovery);
    } finally {
      recovery.detach(previous);
    }
  }

  /** Live admission must respect the incoming cancellation and deadline. */
  public Result readRetainedAdmissionOutcomeWithinCaller(
      Request request, long absoluteDeadlineMillis, Deadline admissionDeadline) {
    return readRetainedAdmissionOutcomeWithinCaller(
        request, legacyDeadline(absoluteDeadlineMillis, Objects.requireNonNull(admissionDeadline)));
  }

  public Result readRetainedAdmissionOutcomeWithinCaller(
      Request request, OperationDeadline deadline) {
    var caller = Context.current();
    return readRetainedAdmissionOutcome(request, deadline.withLimit(caller.getDeadline()), caller);
  }

  private Result readRetainedAdmissionOutcome(
      Request request, OperationDeadline operation, Context caller) {
    return invoke(
        request,
        operation,
        (stub, wire) -> {
          var effective = operation.withLimit(stub.getCallOptions().getDeadline());
          requireBudgetOpen(effective, caller);
          var response = stub.readTenantCapacityAdmissionOutcome(wire);
          requireBudgetOpen(effective, caller);
          return readRetainedOutcome(request, response, effective, caller);
        });
  }

  private Result readRetainedOutcome(
      Request request,
      CommitTenantCapacityAdmissionResponse response,
      OperationDeadline effective,
      Context caller) {
    final Result result;
    try {
      var refusal = TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, response);
      if (refusal.isPresent()) {
        var denial = refusal.orElseThrow();
        if (denial.durableDenialId() == null) throw new IllegalArgumentException();
        var retainedDenial = CapacityRefusedException.retainedAdmissionDenial(denial);
        requireBudgetOpen(effective, caller);
        throw retainedDenial;
      }
      result = TenantCapacityAdmissionGrpcCodec.requireResponse(request, response);
    } catch (IllegalArgumentException inexactResponse) {
      throw Status.UNKNOWN
          .withDescription("Account retained admission outcome was not proven")
          .asRuntimeException();
    }
    requireBudgetOpen(effective, caller);
    return result;
  }

  /** Grants settlement evidence only for a durable denial. */
  public Refusal readRetainedAdmissionDenial(Request request, long absoluteDeadlineMillis) {
    return readRetainedAdmissionDenial(request, absoluteDeadlineMillis, null);
  }

  /** Reads under the recovery deadline independently of the original admission Context. */
  public Refusal readRetainedAdmissionDenial(
      Request request, long absoluteDeadlineMillis, Deadline recoveryDeadline) {
    return readRetainedAdmissionDenial(
        request, () -> legacyDeadline(absoluteDeadlineMillis, recoveryDeadline));
  }

  public Refusal readRetainedAdmissionDenial(Request request, OperationDeadline deadline) {
    return readRetainedAdmissionDenial(request, () -> deadline);
  }

  private Refusal readRetainedAdmissionDenial(
      Request request, Supplier<OperationDeadline> deadline) {
    try {
      readRetainedAdmissionOutcome(request, deadline);
    } catch (CapacityRefusedException denial) {
      return new Refusal(denial.code(), denial.durableDenialId());
    }
    throw Status.UNKNOWN
        .withDescription("Account retained admission denial was not proven")
        .asRuntimeException();
  }

  private OperationDeadline legacyDeadline(
      long absoluteDeadlineMillis, Deadline enclosingDeadline) {
    requireNoAmbientSql("Capacity request requires no ambient SQL");
    long maximumMillis =
        TimeUnit.SECONDS.toMillis(TenantCapacityAdmissionGrpcCodec.CALL_DEADLINE_SECONDS);
    Deadline maximum =
        enclosingDeadline == null
            ? Deadline.after(maximumMillis, TimeUnit.MILLISECONDS)
            : OperationDeadline.capGrpcDeadline(
                enclosingDeadline, maximumMillis, TimeUnit.MILLISECONDS);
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
    return OperationDeadline.start(clock, Long.MAX_VALUE)
        .withLimit(selectDeadline(maximum, sampledAt, absoluteDeadlineMillis, sampledInstant))
        .withWallLimit(clock, absoluteDeadlineMillis);
  }

  private <T> T invoke(
      Request request,
      OperationDeadline operation,
      BiFunction<AccountServiceBlockingStub, CommitTenantCapacityAdmissionRequest, T> call) {
    requireNoAmbientSql("Capacity request requires no ambient SQL");
    var wire = TenantCapacityAdmissionGrpcCodec.toRequest(request);
    if (request.context().owner() != TenantCapacityAdmission.Owner.GAME_SESSION
        || !namespace.equals(request.targetNamespace()))
      throw new IllegalArgumentException("Exact Game Session context required");
    try {
      return withPublishedInitializedStub(
          "Account capacity unavailable",
          stub -> {
            Deadline deadline = operation.toGrpcDeadline(clock);
            if (deadline.isExpired()) {
              throw Status.DEADLINE_EXCEEDED.asRuntimeException();
            }
            var caller = Context.current();
            var cancelled = Contexts.statusFromCancelled(caller);
            if (cancelled != null) throw cancelled.asRuntimeException();
            var incoming = caller.getDeadline();
            if (incoming != null) {
              try {
                // gRPC also compares CallOptions against the actual, still-attached Context.
                deadline = deadline.minimum(incoming);
              } catch (AssertionError differentTickers) {
                throw Status.DEADLINE_EXCEEDED
                    .withDescription(
                        "Account capacity requires a compatible caller deadline ticker")
                    .asRuntimeException();
              }
            }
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
      Deadline maximum, Deadline sampledAt, long absoluteDeadlineMillis, Instant sampledInstant) {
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
    return maximum.minimum(absoluteDeadline);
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
