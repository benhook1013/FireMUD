package net.firedevops.firemud.entitymanagement.client;

import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.common.world.CanonicalGameplayRunOwnedFixtureSourceEvidence;
import net.firedevops.firemud.common.world.PreseededActorAssignmentOwnerReadEvidence;
import net.firedevops.firemud.common.world.PreseededActorAssignmentOwnerReadEvidence.FixtureRequest;
import net.firedevops.firemud.common.world.PreseededActorAssignmentOwnerReadGrpcCodec;
import net.firedevops.firemud.gamesession.v1.CanonicalGameplayRosterOwnerReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.GetPreseededActorAssignmentOwnerReadResponse;

/** Entity client for the selector-only, non-admitting Game Session assignment source read. */
public final class GameSessionPreseededActorAssignmentOwnerReadClient
    extends AbstractReloadingBlockingGrpcClient<
        CanonicalGameplayRosterOwnerReadServiceGrpc
            .CanonicalGameplayRosterOwnerReadServiceBlockingStub> {
  private static final long CALL_DEADLINE_SECONDS = 5L;

  private final String workloadNamespace;
  private final GrpcServerPeerIdentityClientInterceptor serverPeerIdentityInterceptor;

  public GameSessionPreseededActorAssignmentOwnerReadClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProps,
      GrpcChannelFactory channelFactory,
      String workloadNamespace) {
    super(
        endpoints,
        EntityManagementSourceClientValidation.requireEntityManagementMtls(
            tlsProps, "Actor assignment owner reads"),
        channelFactory,
        GameSessionPreseededActorAssignmentOwnerReadClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(workloadNamespace)) {
      throw new IllegalArgumentException(
          "Entity Management workload namespace must be one DNS label");
    }
    this.workloadNamespace = workloadNamespace;
    this.serverPeerIdentityInterceptor =
        new GrpcServerPeerIdentityClientInterceptor(
            "spiffe://firemud/ns/" + workloadNamespace + "/sa/game-session-service");
  }

  /** Initializes file-backed workload mTLS only when run-owned assignment is enabled. */
  public void init() throws SSLException, IOException {
    initOnce(
        "Game Session actor assignment owner read client is closed",
        "Game Session actor assignment owner read client is not initialized");
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getGameSessionService();
  }

  @Override
  protected String defaultTarget() {
    return "game-session-service:6565";
  }

  @Override
  protected CanonicalGameplayRosterOwnerReadServiceGrpc
          .CanonicalGameplayRosterOwnerReadServiceBlockingStub
      buildStub(ManagedChannel channel) {
    return CanonicalGameplayRosterOwnerReadServiceGrpc.newBlockingStub(channel)
        .withInterceptors(serverPeerIdentityInterceptor)
        .withCompression("gzip");
  }

  /**
   * Reads complete, request-bound source evidence. The request intentionally has no pointer or
   * active-epoch counters; Game Session derives those from its current owner rows.
   */
  public PreseededActorAssignmentOwnerReadEvidence getPreseededActorAssignmentOwnerRead(
      PreseededActorAssignmentOwnerReadEvidence.Request request) {
    Objects.requireNonNull(request, "request");
    if (!workloadNamespace.equals(request.targetNamespace())) {
      throw new IllegalArgumentException(
          "Actor assignment owner read target namespace does not match Entity Management");
    }

    var currentStub =
        requireInitializedStub(
            "Game Session actor assignment owner read client is not initialized");
    GetPreseededActorAssignmentOwnerReadResponse response =
        currentStub
            .withMaxInboundMessageSize(
                PreseededActorAssignmentOwnerReadGrpcCodec.MAX_RESPONSE_BYTES)
            .withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
            .getPreseededActorAssignmentOwnerRead(
                PreseededActorAssignmentOwnerReadGrpcCodec.toRequest(request));
    if (response == null) {
      throw new IllegalStateException("Game Session actor assignment owner response is absent");
    }
    try {
      return PreseededActorAssignmentOwnerReadGrpcCodec.fromResponse(request, response);
    } catch (IllegalArgumentException exception) {
      throw new IllegalStateException(
          "Game Session actor assignment owner response is invalid", exception);
    }
  }

  /**
   * Reads only a committed, current sealed fixture route through the same exact Game Session peer.
   */
  public CanonicalGameplayRunOwnedFixtureSourceEvidence getFixtureAssignmentOwnerRead(
      FixtureRequest request) {
    Objects.requireNonNull(request, "request");
    if (!workloadNamespace.equals(request.targetNamespace())) {
      throw new IllegalArgumentException(
          "Fixture actor assignment source belongs to another namespace");
    }
    var response =
        withPublishedInitializedStub(
            "Game Session actor assignment owner read client is not initialized",
            currentStub ->
                currentStub
                    .withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
                    .withMaxInboundMessageSize(
                        CanonicalGameplayRunOwnedFixtureSourceEvidence.MAX_CANONICAL_BYTES + 2048)
                    .getPreseededActorAssignmentOwnerRead(
                        PreseededActorAssignmentOwnerReadGrpcCodec.toFixtureRequest(request)));
    return PreseededActorAssignmentOwnerReadGrpcCodec.fromFixtureResponse(request, response);
  }
}
