package net.firedevops.firemud.gamesession.client;

import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.account.v1.AuthorizeFirstWalkLaunchRequest;
import net.firedevops.firemud.account.v1.FirstWalkLaunchAuthorizationServiceGrpc;
import net.firedevops.firemud.account.v1.FirstWalkLaunchAuthorizationServiceGrpc.FirstWalkLaunchAuthorizationServiceBlockingStub;
import net.firedevops.firemud.account.v1.SettleFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedGrpcMtlsPolicy;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Asks Account to authorize or settle one creator-held launch, naming only the operator operation.
 * It never retries: a repeated launch call asks again.
 */
public final class FirstWalkLaunchAuthorizationClient
    extends AbstractReloadingBlockingGrpcClient<FirstWalkLaunchAuthorizationServiceBlockingStub> {
  private static final String ACCOUNT = "spiffe://firemud/ns/playable-dev/sa/account-service";
  private static final String CLIENT_UNAVAILABLE = "Launch authorization client is not initialized";
  private static final long CALL_DEADLINE_SECONDS = 10L;
  private static final int MAX_RESPONSE_BYTES =
      StartSessionPostAuthorizationExecutionTuple.MAX_CANONICAL_TUPLE_BYTES
          + OrdinaryFirstWalkLaunchRequest.MAX_CANONICAL_BYTES
          + 1024;

  /** The held request, its original tuple and the transient one-time reference. */
  public record Authorization(
      OrdinaryFirstWalkLaunchRequest request,
      StartSessionPostAuthorizationExecutionTuple tuple,
      String transientReference) {
    @Override
    public String toString() {
      return "Authorization[operation=" + request.operatorOperationId() + ", reference redacted]";
    }
  }

  /**
   * @param custodyListener endpoints whose Account address is Account's operator custody listener
   */
  public FirstWalkLaunchAuthorizationClient(
      ServiceEndpointsProperties custodyListener,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      String namespace) {
    super(
        custodyListener,
        FileBackedGrpcMtlsPolicy.require(
            tls,
            "First-walk launch authorization",
            "First-walk launch authorization requires mTLS",
            "First-walk launch authorization refuses plaintext"),
        channels,
        FirstWalkLaunchAuthorizationClient.class);
    if (!OrdinaryFirstWalkLaunchRequest.NAMESPACE.equals(namespace)) {
      throw new IllegalArgumentException("Launch authorization exists only in playable-dev");
    }
  }

  public void init() throws SSLException, IOException {
    initOnce("Launch authorization client is closed", CLIENT_UNAVAILABLE);
  }

  public Authorization authorize(UUID operatorOperationId) {
    String operation = operatorOperationId.toString();
    var response =
        call(client ->
            client.authorizeFirstWalkLaunch(
                AuthorizeFirstWalkLaunchRequest.newBuilder()
                    .setSchemaVersion(1)
                    .setOperatorOperationId(operation)
                    .build()));
    if (response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || !operation.equals(response.getOperatorOperationId())) throw invalid();
    var request =
        OrdinaryFirstWalkLaunchRequest.decode(response.getCanonicalLaunchRequest().toByteArray());
    var tuple =
        StartSessionPostAuthorizationExecutionTuple.decode(
            response.getOriginalAccountPostAuthorizationTuple().toByteArray());
    if (!operatorOperationId.equals(request.operatorOperationId())
        || !operatorOperationId.equals(tuple.reservationOwnerId())
        || !StartSessionPostAuthorizationExecutionTuple.FIRST_WALK_LAUNCH_WORKLOAD.equals(
            tuple.authenticatedWorkloadIdentity())
        || !request.creatorAccountId().equals(tuple.preAuthorizationTuple().actor().accountId())
        || !request.startSessionAction().equals(tuple.preAuthorizationTuple().action())) {
      throw invalid();
    }
    return new Authorization(request, tuple, response.getOperatorAuthorizationReference());
  }

  /** Returns the receipt digest that Account read back and settled. */
  public String settle(UUID operatorOperationId) {
    String operation = operatorOperationId.toString();
    var response =
        call(client ->
            client.settleFirstWalkLaunch(
                SettleFirstWalkLaunchRequest.newBuilder()
                    .setSchemaVersion(1)
                    .setOperatorOperationId(operation)
                    .build()));
    if (response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || !operation.equals(response.getOperatorOperationId())) throw invalid();
    return response.getReceiptDigest();
  }

  /** Keeps the current TLS generation open until the call ends. */
  private <R> R call(Function<FirstWalkLaunchAuthorizationServiceBlockingStub, R> rpc) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Launch authorization must run outside a transaction");
    }
    return withPublishedInitializedStub(
        CLIENT_UNAVAILABLE,
        client -> rpc.apply(client.withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)));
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
  protected FirstWalkLaunchAuthorizationServiceBlockingStub buildStub(ManagedChannel channel) {
    return FirstWalkLaunchAuthorizationServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(ACCOUNT))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(ACCOUNT))
        .withMaxInboundMessageSize(MAX_RESPONSE_BYTES);
  }

  private static IllegalStateException invalid() {
    return new IllegalStateException("Account returned another first-walk launch operation");
  }
}
