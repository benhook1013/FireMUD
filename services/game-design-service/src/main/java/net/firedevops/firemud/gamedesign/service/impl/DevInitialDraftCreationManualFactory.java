package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.TlsServerCredentials;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationGrpcCodec;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.GrpcDevOperatorCustodyClient;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.gamedesign.publication.GameDesignSourceRepository;
import net.firedevops.firemud.gamedesign.repository.AccountAuthorizedTenantCreationRepository;
import net.firedevops.firemud.gamedesign.repository.DevInitialDraftCreationRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationOriginalOutcomeRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/** Explicit default-off composition only; neither bean registration nor listener startup. */
public final class DevInitialDraftCreationManualFactory {
  private DevInitialDraftCreationManualFactory() {}

  /**
   * Builds the unstarted private TLS server against real local owner storage and the actual Account
   * custody client (every call pins the Account SPIFFE peer). The installation owner retains
   * lifecycle custody of its mutually authenticated Account channel and key managers. A separately
   * registered actual Account source-order receiver is required; no fallback exists.
   */
  public static Server createUnregisteredServer(
      boolean enabled,
      String namespace,
      String address,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      ManagedChannel accountChannel) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    Objects.requireNonNull(keys);
    Objects.requireNonNull(trust);
    Objects.requireNonNull(logging);
    Objects.requireNonNull(metrics);
    Objects.requireNonNull(tracing);
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    var account = new GrpcDevOperatorCustodyClient(Objects.requireNonNull(accountChannel));
    var owner = createOwner(enabled, namespace, dsl, transactions, account);
    var receiver = new DevInitialDraftCreationGrpcService(true, namespace, owner, account::settle);
    var factory =
        new BoundedGrpcServerFactory(
            address,
            List.of(),
            keys,
            trust,
            TlsServerCredentials.ClientAuth.REQUIRE,
            GrpcRequestBytePolicy.ordinary(),
            DevInitialDraftCreationGrpcCodec.MAX_REQUEST_WIRE_BYTES);
    factory.addService(
        ServerInterceptors.interceptForward(
            receiver,
            new GrpcPeerIdentityInterceptor(),
            new DevInitialDraftCreationGrpcService.WorkloadGuard(),
            tracing,
            logging,
            metrics));
    return factory.createServer();
  }

  /** Reads committed initial Drafts only; creation is refused because no order reader exists. */
  static DevInitialDraftCreationService createCommittedReader(
      boolean enabled, String namespace, DSLContext dsl, PlatformTransactionManager transactions) {
    return createOwner(
        enabled,
        namespace,
        dsl,
        transactions,
        action -> {
          throw new IllegalStateException("Committed initial Draft reader cannot create a Draft");
        });
  }

  static DevInitialDraftCreationService createOwner(
      boolean enabled,
      String namespace,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      GrpcDevOperatorCustodyClient account) {
    Objects.requireNonNull(account);
    return createOwner(
        enabled,
        namespace,
        dsl,
        transactions,
        new DevInitialDraftCreationService.ProtectedCurrentOrderReader() {
          @Override
          public DevOperatorGrant readCurrent(DevOperatorAction action) {
            return account.requireCurrent(action);
          }

          @Override
          public DevOperatorCustody readOriginal(DevOperatorAction action) {
            return account.readCustody(
                action.kind(), action.targetOperationId(), action.requestDigest());
          }
        });
  }

  private static DevInitialDraftCreationService createOwner(
      boolean enabled,
      String namespace,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      DevInitialDraftCreationService.ProtectedCurrentOrderReader account) {
    if (!enabled || !"playable-dev".equals(namespace)) {
      throw new IllegalArgumentException("Explicit dedicated dev initial Draft owner required");
    }
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    Objects.requireNonNull(account);
    var games = new GameRepository(dsl);
    var versions = new VersionRepository(dsl);
    var sources = new GameDesignSourceRepository(dsl);
    return new DevInitialDraftCreationService(
        true,
        namespace,
        new GameTenantCreationOriginalOutcomeRepository(dsl),
        new GameTenantCreationRepository(dsl, games),
        new AccountAuthorizedTenantCreationRepository(dsl),
        games,
        versions,
        new DevInitialDraftCreationRepository(dsl, versions, sources),
        account,
        transactions);
  }
}
