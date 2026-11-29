package net.firedevops.firemud.gamesession.client;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Supplier;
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

  /** Selects exactly one creating send only after its durable local claim has committed. */
  public Result commitWithSendBoundary(
      Request request, long absoluteDeadlineMillis, Supplier<SendDisposition> authorize) {
    return invoke(
        request,
        absoluteDeadlineMillis,
        (stub, wire) -> {
          SendDisposition disposition = authorize.get();
          if (stub.getCallOptions().getDeadline().isExpired()) {
            throw Status.DEADLINE_EXCEEDED.asRuntimeException();
          }
          return switch (disposition) {
            case AUTHORIZE_NEW ->
                readCommitResult(request, stub.commitTenantCapacityAdmission(wire));
            case READ_RETAINED -> readRetainedReservationOrDenial(stub, wire, request);
            case EXPIRED_UNSENT -> throw Status.DEADLINE_EXCEEDED.asRuntimeException();
          };
        });
  }

  /** Reads eligible retained custody with the original bounded Account call. */
  public Result readRetainedReservationOrDenial(Request request, long absoluteDeadlineMillis) {
    return invoke(
        request,
        absoluteDeadlineMillis,
        (stub, wire) -> readRetainedReservationOrDenial(stub, wire, request));
  }

  private static Result readRetainedReservationOrDenial(
      AccountServiceBlockingStub stub, CommitTenantCapacityAdmissionRequest wire, Request request) {
    final CommitTenantCapacityAdmissionResponse reservation;
    try {
      reservation = stub.readTenantCapacityAdmissionReservation(wire);
    } catch (StatusRuntimeException unavailable) {
      if (unavailable.getStatus().getCode() != Status.Code.UNAVAILABLE
          || stub.getCallOptions().getDeadline().isExpired()) {
        throw unavailable;
      }
      // Reservation eligibility was not proven. Only an exact typed denial can settle
      // the charge here, and it must use the same peer and deadline.
      readRetainedOutcome(request, stub.readTenantCapacityAdmissionOutcome(wire));
      throw unavailable;
    }
    try {
      return TenantCapacityAdmissionGrpcCodec.requireResponse(request, reservation);
    } catch (IllegalArgumentException inexactResponse) {
      throw Status.UNKNOWN
          .withDescription("Account retained reservation was not proven")
          .asRuntimeException();
    }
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

  /** Reads the exact original outcome without granting a second commit. */
  public Result readRetainedAdmissionOutcome(Request request, long absoluteDeadlineMillis) {
    var response =
        invoke(
            request,
            absoluteDeadlineMillis,
            AccountServiceBlockingStub::readTenantCapacityAdmissionOutcome);
    return readRetainedOutcome(request, response);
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
    long maximumMillis =
        TimeUnit.SECONDS.toMillis(TenantCapacityAdmissionGrpcCodec.CALL_DEADLINE_SECONDS);
    Deadline maximum = Deadline.after(maximumMillis, TimeUnit.MILLISECONDS);
    requireNoAmbientSql("Capacity request requires no ambient SQL");
    // Anchor conversion near the wall-clock sample, not at invocation entry. A pause
    // during sampling can only shorten the bound; it must never extend the caller budget.
    Deadline sampledAt = Deadline.after(0, TimeUnit.NANOSECONDS);
    Instant sampledInstant = clock.instant();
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
    boolean resolverTarget = target.contains("://");
    // Non-DNS resolvers own their socket addresses, including the port.
    if (resolverTarget && !target.regionMatches(true, 0, "dns://", 0, 6)) {
      return target;
    }
    String endpoint = resolverTarget ? target.substring(target.lastIndexOf('/') + 1) : target;
    try {
      URI address = URI.create("grpc://" + endpoint);
      int port = address.getPort();
      if (address.getHost() != null
          && address.getRawUserInfo() == null
          && address.getRawPath().isEmpty()
          && address.getRawQuery() == null
          && address.getRawFragment() == null
          && port > 0
          && port <= 65535) {
        return target;
      }
    } catch (IllegalArgumentException ignored) {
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
