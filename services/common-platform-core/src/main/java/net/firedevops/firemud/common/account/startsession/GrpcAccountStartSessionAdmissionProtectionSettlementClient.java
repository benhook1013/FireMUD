package net.firedevops.firemud.common.account.startsession;

import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.account.v1.AccountStartSessionAdmissionProtectionSettlementServiceGrpc;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedGrpcMtlsPolicy;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicit file-backed mTLS client pinned to Account in the configured Game Session namespace. */
public final class GrpcAccountStartSessionAdmissionProtectionSettlementClient
    extends AbstractReloadingBlockingGrpcClient<
        AccountStartSessionAdmissionProtectionSettlementServiceGrpc
            .AccountStartSessionAdmissionProtectionSettlementServiceBlockingStub>
    implements AccountStartSessionAdmissionProtectionSettlementClient {
  private static final long CALL_DEADLINE_SECONDS = 180L;

  private final String workloadNamespace;

  public GrpcAccountStartSessionAdmissionProtectionSettlementClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProperties,
      GrpcChannelFactory channelFactory,
      String workloadNamespace) {
    super(
        endpoints,
        requireFileBackedMtls(tlsProperties),
        channelFactory,
        GrpcAccountStartSessionAdmissionProtectionSettlementClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(workloadNamespace)) {
      throw new IllegalArgumentException(
          "Game Session workload namespace must be one canonical DNS label");
    }
    this.workloadNamespace = workloadNamespace;
  }

  /** Initializes this explicit dependency only when an owning Game Session service starts it. */
  public synchronized void init() throws SSLException, IOException {
    initOnce(
        "Account admission protection settlement client is closed",
        "Account admission protection settlement client has no gRPC stub");
  }

  @Override
  public AccountStartSessionAdmissionProtectionSettlementEvidence settle(
      AccountStartSessionAdmissionProtectionSettlementInput input) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException(
          "Account admission protection settlement requires no ambient Game Session transaction");
    }
    Objects.requireNonNull(input, "Admission protection settlement input required");
    if (!workloadNamespace.equals(input.targetNamespace())) {
      throw new IllegalArgumentException(
          "Account admission protection settlement target namespace differs");
    }
    var response =
        requireStub()
            .withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
            .settleOriginalStartSessionAdmissionProtection(
                AccountStartSessionAdmissionProtectionSettlementGrpcCodec.toRequest(input));
    try {
      return AccountStartSessionAdmissionProtectionSettlementGrpcCodec.fromResponse(
          input, response);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalStateException(
          "Account returned invalid original StartSession Admission protection settlement evidence",
          invalid);
    }
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getAccountService();
  }

  @Override
  protected String defaultTarget() {
    return "account-service:6565";
  }

  @Override
  protected AccountStartSessionAdmissionProtectionSettlementServiceGrpc
          .AccountStartSessionAdmissionProtectionSettlementServiceBlockingStub
      buildStub(ManagedChannel channel) {
    String expectedPeerUri = "spiffe://firemud/ns/" + workloadNamespace + "/sa/account-service";
    return AccountStartSessionAdmissionProtectionSettlementServiceGrpc.newBlockingStub(channel)
        .withMaxInboundMessageSize(
            AccountStartSessionAdmissionProtectionSettlementGrpcCodec.MAX_RESPONSE_WIRE_BYTES)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(expectedPeerUri))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(expectedPeerUri))
        .withCompression("gzip");
  }

  private AccountStartSessionAdmissionProtectionSettlementServiceGrpc
          .AccountStartSessionAdmissionProtectionSettlementServiceBlockingStub
      requireStub() {
    return requireInitializedStub(
        "Account admission protection settlement client is not initialized and available");
  }

  private static CommonGrpcClientProperties requireFileBackedMtls(
      CommonGrpcClientProperties tlsProperties) {
    return FileBackedGrpcMtlsPolicy.require(
        tlsProperties,
        "Account admission protection settlement",
        "Account admission protection settlement requires workload mTLS",
        "Account admission protection settlement requires workload mTLS");
  }
}
