package net.firedevops.firemud.gamedesign.service.impl;

import java.io.IOException;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.AccountOriginalDraftOrderClient;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityClient;
import net.firedevops.firemud.common.authoring.WorldOriginalDraftGraphApplyClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.security.OrdinaryDevPrivateListener;
import net.firedevops.firemud.gamedesign.draft.DraftCommitCoordinatorRepository;
import net.firedevops.firemud.gamedesign.draft.GameDesignDraftTerminalOutcomeRepository;
import net.firedevops.firemud.gamedesign.draft.GameDesignReviewedBaseRepository;
import net.firedevops.firemud.gamedesign.draft.GameDesignWorldSourceCommitService;
import net.firedevops.firemud.gamedesign.publication.GameDesignSourceRepository;
import net.firedevops.firemud.gamedesign.publication.TemplateReferenceRepository;
import net.firedevops.firemud.gamedesign.service.FrozenAssetExportCandidate;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/** Explicit unstarted listener for the playable-dev reviewed proposal, commit and publish. */
public final class OrdinaryDevGdsReviewedDraftRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevGdsReviewedDraftRegistration() {}

  /**
   * The other owners' private publication listeners, and the public asset origin the release
   * records. This install publishes no assets, so nothing is written there.
   */
  public record PublicationInputs(
      String accountEndpoint,
      String gameLogicEndpoint,
      String entityEndpoint,
      String automationEndpoint,
      String publicBaseUrl) {
    public PublicationInputs {
      OrdinaryDevPrivateListener.requireOwnerEndpoint("account-service", accountEndpoint);
      OrdinaryDevPrivateListener.requireOwnerEndpoint("game-logic-service", gameLogicEndpoint);
      OrdinaryDevPrivateListener.requireOwnerEndpoint("entity-management-service", entityEndpoint);
      OrdinaryDevPrivateListener.requireOwnerEndpoint(
          "automation-scripting-service", automationEndpoint);
      publicBaseUrl = FrozenAssetExportCandidate.normalizePublicBaseUrl(publicBaseUrl);
    }
  }

  /**
   * @param worldEndpoint the mounted World's private authoring listener
   * @param accountDraftOrderEndpoint Account's private original Draft order listener
   */
  public static OrdinaryDevPrivateListener createUnstarted(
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
      PublicationInputs publication,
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
    return OrdinaryDevPrivateListener.open(clients -> {
      var version =
          clients.open(
              new WorldAuthoredVersionIdentityClient(endpoints, requiredTls, channels, NAMESPACE),
              WorldAuthoredVersionIdentityClient::init);
      var graph =
          clients.open(
              new WorldOriginalDraftGraphApplyClient(endpoints, requiredTls, channels, NAMESPACE),
              WorldOriginalDraftGraphApplyClient::init);
      var order =
          clients.open(
              new AccountOriginalDraftOrderClient(endpoints, requiredTls, channels, NAMESPACE),
              AccountOriginalDraftOrderClient::init);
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
              new TemplateReferenceRepository(dsl),
              OrdinaryDevPublicationFactory.create(
                  clients, dsl, transactions, worldEndpoint, publication, requiredTls),
              transactions);
      return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
          true,
          NAMESPACE,
          address,
          OrdinaryDevAuthoringPrivateServerFactory.Purpose.GDS_REVIEWED_DRAFT,
          keys,
          trust,
          logging,
          metrics,
          tracing,
          DevReviewedDraftGrpcServices.bind(owner));
    });
  }
}
