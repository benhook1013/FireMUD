package net.firedevops.firemud.common.authoring;

import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.worldmanagement.v1.StageWorldPartRequest;
import net.firedevops.firemud.worldmanagement.v1.WorldOriginalDraftGraphApplyServiceGrpc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Opt-in file-backed mTLS client for exact original World graph apply/recovery. */
public final class WorldOriginalDraftGraphApplyClient
    extends AbstractReloadingBlockingGrpcClient<
        WorldOriginalDraftGraphApplyServiceGrpc.WorldOriginalDraftGraphApplyServiceBlockingStub> {
  private static final long STAGE_DEADLINE_SECONDS = 5L;
  // World writes every room and exit in this one call. Game Design makes it outside SQL, and
  // Account waits 70 seconds for the whole commit.
  private static final long APPLY_DEADLINE_SECONDS = 30L;

  private final String workloadNamespace;

  public WorldOriginalDraftGraphApplyClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProperties,
      GrpcChannelFactory channelFactory,
      String workloadNamespace) {
    super(
        endpoints,
        FileBackedMtls.require(tlsProperties, "World original graph apply"),
        channelFactory,
        WorldOriginalDraftGraphApplyClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(workloadNamespace)) {
      throw new IllegalArgumentException("Workload namespace must be one canonical DNS label");
    }
    this.workloadNamespace = workloadNamespace;
  }

  /** Initializes only when the owning Game Design service explicitly starts this opt-in client. */
  public void init() throws SSLException, IOException {
    initOnce(
        "World original graph apply client is closed",
        "World original graph apply client has no gRPC stub");
  }

  /**
   * Applies or recovers the unchanged original operation; transport failures propagate unchanged.
   */
  public WorldOriginalDraftGraphApplyEvidence.Result apply(
      WorldOriginalDraftGraphApplyEvidence.Request request) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException(
          "World original graph apply must run outside an active transaction or synchronization");
    }
    Objects.requireNonNull(request, "request");
    if (!workloadNamespace.equals(request.targetNamespace())) {
      throw new IllegalArgumentException(
          "World original graph apply request must use the configured workload namespace");
    }
    var response =
        requireInitializedStub("World original graph apply client is not initialized and available")
            .withDeadlineAfter(APPLY_DEADLINE_SECONDS, TimeUnit.SECONDS)
            .applyOriginalDraftGraph(WorldOriginalDraftGraphApplyGrpcCodec.toRequest(request));
    try {
      return WorldOriginalDraftGraphApplyGrpcCodec.fromResponse(request, response);
    } catch (IllegalArgumentException exception) {
      throw new IllegalStateException(
          "World returned invalid original graph apply evidence", exception);
    }
  }

  public void stage(StageWorldPartRequest wire, DevReviewedDraftGrpcCodec.Upload upload) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive())
      throw new IllegalStateException("Part dispatch requires no ambient transaction");
    var reply =
        requireInitializedStub("World graph client is unavailable")
            .withDeadlineAfter(STAGE_DEADLINE_SECONDS, TimeUnit.SECONDS)
            .stageWorldPart(wire);
    if (!reply.equals(DevReviewedDraftGrpcCodec.receipt(upload.commitId(), wire.getDigest())))
      throw new IllegalStateException("World part receipt differs");
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getWorldManagementService();
  }

  @Override
  protected String defaultTarget() {
    return "world-management-service:6565";
  }

  @Override
  protected WorldOriginalDraftGraphApplyServiceGrpc.WorldOriginalDraftGraphApplyServiceBlockingStub
      buildStub(ManagedChannel channel) {
    String expectedPeerUri =
        "spiffe://firemud/ns/" + workloadNamespace + "/sa/world-management-service";
    return WorldOriginalDraftGraphApplyServiceGrpc.newBlockingStub(channel)
        .withMaxInboundMessageSize(WorldOriginalDraftGraphApplyGrpcCodec.MAX_RESPONSE_WIRE_BYTES)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(expectedPeerUri))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(expectedPeerUri))
        .withCompression("gzip");
  }

  public String workloadNamespace() {
    return workloadNamespace;
  }
}
