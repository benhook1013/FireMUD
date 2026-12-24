package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.Server;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.AccountOriginalDraftOrderClient;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityClient;
import net.firedevops.firemud.common.authoring.WorldOriginalDraftGraphApplyClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.gamedesign.draft.DraftCommitCoordinatorRepository;
import net.firedevops.firemud.gamedesign.draft.GameDesignDraftTerminalOutcomeRepository;
import net.firedevops.firemud.gamedesign.draft.GameDesignReviewedBaseRepository;
import net.firedevops.firemud.gamedesign.draft.GameDesignWorldSourceCommitService;
import net.firedevops.firemud.gamedesign.publication.GameDesignSourceRepository;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/** Explicit unstarted listener for the playable-dev reviewed proposal and its commit. */
public final class OrdinaryDevGdsReviewedDraftRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevGdsReviewedDraftRegistration() {}

  /**
   * @param worldEndpoint the mounted World's private authoring listener
   * @param accountDraftOrderEndpoint Account's private original Draft order listener
   */
  public static Components createUnstarted(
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
      String worldEndpoint,
      String accountDraftOrderEndpoint,
      CommonGrpcClientProperties tls)
      throws IOException {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    OrdinaryDevAuthoredSourceDeliveryFactory.requireWorldEndpoint(worldEndpoint);
    OrdinaryDevGdsTenantCreationRegistration.requireAccountEndpoint(accountDraftOrderEndpoint);
    var requiredTls = FileBackedMtls.require(tls, "Ordinary dev reviewed Draft");
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setWorldManagementService(worldEndpoint);
    endpoints.setAccountService(accountDraftOrderEndpoint);
    var channels = OrdinaryDevAuthoredSourceDeliveryFactory.withoutRetries();
    var version =
        new WorldAuthoredVersionIdentityClient(endpoints, requiredTls, channels, NAMESPACE);
    var graph = new WorldOriginalDraftGraphApplyClient(endpoints, requiredTls, channels, NAMESPACE);
    var order = new AccountOriginalDraftOrderClient(endpoints, requiredTls, channels, NAMESPACE);
    var clients = List.<AbstractReloadingBlockingGrpcClient<?>>of(version, graph, order);
    try {
      version.init();
      graph.init();
      order.init();
      var sources = new GameDesignSourceRepository(dsl);
      var coordinator = new DraftCommitCoordinatorRepository(dsl);
      var owner =
          new DevReviewedDraftService(
              true,
              NAMESPACE,
              DevInitialDraftCreationManualFactory.createCommittedReader(
                  true, NAMESPACE, dsl, transactions),
              version,
              sources,
              new GameDesignReviewedBaseRepository(dsl),
              coordinator,
              new GameDesignWorldSourceCommitService(
                  order,
                  graph,
                  coordinator,
                  new GameDesignDraftTerminalOutcomeRepository(dsl),
                  sources,
                  transactions,
                  NAMESPACE),
              transactions);
      return new Components(
          OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
              true,
              NAMESPACE,
              address,
              OrdinaryDevAuthoringPrivateServerFactory.Purpose.GDS_REVIEWED_DRAFT,
              keys,
              trust,
              logging,
              metrics,
              tracing,
              DevReviewedDraftGrpcServices.bind(owner)),
          clients);
    } catch (IOException | RuntimeException failure) {
      try {
        closeAll(clients);
      } catch (IOException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private static void closeAll(List<AbstractReloadingBlockingGrpcClient<?>> clients)
      throws IOException {
    IOException failure = null;
    for (var client : clients) {
      try {
        client.close();
      } catch (IOException closing) {
        if (failure == null) failure = closing;
        else failure.addSuppressed(closing);
      }
    }
    if (failure != null) throw failure;
  }

  /** Owns its listener and outbound clients; the installation decides when to start it. */
  public record Components(Server server, List<AbstractReloadingBlockingGrpcClient<?>> clients)
      implements AutoCloseable {
    public Components {
      Objects.requireNonNull(server);
      clients = List.copyOf(clients);
    }

    @Override
    public void close() throws IOException {
      server.shutdownNow();
      closeAll(clients);
    }
  }
}
