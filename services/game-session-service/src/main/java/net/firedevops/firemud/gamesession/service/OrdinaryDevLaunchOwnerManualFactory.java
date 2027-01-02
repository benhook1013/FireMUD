package net.firedevops.firemud.gamesession.service;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import net.firedevops.firemud.common.account.StartSessionRedeemedOperationProjectionClient;
import net.firedevops.firemud.common.account.startsession.GrpcAccountStartSessionAdmissionProtectionSettlementClient;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorClient;
import net.firedevops.firemud.common.gamedesign.StartSessionLaunchDescriptorReadClient;
import net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadClient;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.common.world.CanonicalWorldInstancePreparationClient;
import net.firedevops.firemud.common.world.GrpcFirstWalkIssuerCohortSourceClient;
import net.firedevops.firemud.common.world.GrpcWorldOriginalStartSessionProtectedActivationClient;
import net.firedevops.firemud.gamesession.client.GameDesignFreshTenantCreationClient;
import net.firedevops.firemud.gamesession.client.GameDesignPublishedRealmPolicyClient;
import net.firedevops.firemud.gamesession.client.GrpcAccountStartSessionAdmissionProtectionClient;
import net.firedevops.firemud.gamesession.client.WorldCanonicalInitialAdmissionHoldClient;
import net.firedevops.firemud.gamesession.client.WorldItemSetupClient;
import net.firedevops.firemud.gamesession.repository.AccountInitialAdmissionProtectionBindingRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalHumanRuntimeCompletionRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionIntentRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionAuthoredWorldSourceRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalAdmissionPointerRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalLaunchPreparationRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalRealmCatalogRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalStartingInstanceRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionFreshTenantAssociationRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionLaunchDescriptorRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionTemplateAssociationRepository;
import net.firedevops.firemud.gamesession.repository.GameplayAdmissionPointerEventRepository;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkCatalogPreparation;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkLaunchRepository;
import net.firedevops.firemud.gamesession.service.impl.AuthenticatedCanonicalInitialAdmissionWorldVerifier;
import net.firedevops.firemud.gamesession.service.impl.ProtectedCanonicalInitialAdmissionCoordinator;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/** Explicit default-off assembly of the ordinary first-walk launch owner; nothing discovers it. */
public final class OrdinaryDevLaunchOwnerManualFactory {
  private OrdinaryDevLaunchOwnerManualFactory() {}

  /**
   * Where each owner's closed private listener for this launch is. World's registration reads and
   * Account's operator authority are separate listeners from the other calls to the same service.
   */
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Bound endpoint settings are shared and only read here.")
  public record Endpoints(
      ServiceEndpointsProperties gameDesign,
      ServiceEndpointsProperties world,
      ServiceEndpointsProperties worldRegistration,
      ServiceEndpointsProperties account,
      ServiceEndpointsProperties accountAuthority,
      ServiceEndpointsProperties entity) {
    public Endpoints {
      Objects.requireNonNull(gameDesign, "gameDesign");
      Objects.requireNonNull(world, "world");
      Objects.requireNonNull(worldRegistration, "worldRegistration");
      Objects.requireNonNull(account, "account");
      Objects.requireNonNull(accountAuthority, "accountAuthority");
      Objects.requireNonNull(entity, "entity");
    }
  }

  /** The assembled owner and the clients it keeps open. */
  public static final class Components implements AutoCloseable {
    private final Deque<AbstractReloadingBlockingGrpcClient<?>> opened = new ArrayDeque<>();
    private OrdinaryDevLaunchOwner owner;

    public OrdinaryDevLaunchOwner owner() {
      return owner;
    }

    @Override
    public void close() throws IOException {
      IOException failure = null;
      while (!opened.isEmpty()) {
        try {
          opened.pop().close();
        } catch (IOException closeFailure) {
          if (failure == null) failure = closeFailure;
          else failure.addSuppressed(closeFailure);
        }
      }
      if (failure != null) throw failure;
    }
  }

  /**
   * Opens the pinned mutual-TLS clients and composes the owner. {@code attempts} is the same
   * repository that reserved the original attempt.
   */
  public static Components create(
      boolean enabled,
      String namespace,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      GameSessionStartSessionOperatorAttemptRepository attempts,
      Endpoints endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels)
      throws IOException {
    if (!enabled || !OrdinaryFirstWalkLaunchRequest.NAMESPACE.equals(namespace)) {
      throw new IllegalArgumentException("Explicit dedicated ordinary dev launch owner required");
    }
    Objects.requireNonNull(dsl, "dsl");
    Objects.requireNonNull(transactions, "transactions");
    Objects.requireNonNull(attempts, "attempts");
    Objects.requireNonNull(endpoints, "endpoints");
    var components = new Components();
    try {
      components.owner =
          compose(components, namespace, dsl, transactions, attempts, endpoints, tls, channels);
      return components;
    } catch (IOException | RuntimeException failure) {
      try {
        components.close();
      } catch (IOException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  private static OrdinaryDevLaunchOwner compose(
      Components components,
      String namespace,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      GameSessionStartSessionOperatorAttemptRepository attempts,
      Endpoints endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels)
      throws IOException {
    var sources = new AuthoredWorldSourceClient(endpoints.gameDesign(), tls, channels, namespace);
    components.opened.push(sources);
    sources.init();
    var tenants =
        new GameDesignFreshTenantCreationClient(endpoints.gameDesign(), tls, channels, namespace);
    components.opened.push(tenants);
    tenants.init();
    var policies =
        new GameDesignPublishedRealmPolicyClient(endpoints.gameDesign(), tls, channels, namespace);
    components.opened.push(policies);
    policies.init();
    var templateReads =
        new StartSessionTemplateAssociationReadClient(
            endpoints.gameDesign(), tls, channels, namespace);
    components.opened.push(templateReads);
    templateReads.init();
    var descriptorReads =
        new StartSessionLaunchDescriptorReadClient(
            endpoints.gameDesign(), tls, channels, namespace);
    components.opened.push(descriptorReads);
    descriptorReads.init();
    var descriptors =
        new AuthoredWorldLaunchDescriptorClient(endpoints.gameDesign(), tls, channels, namespace);
    components.opened.push(descriptors);
    descriptors.init();
    var registration =
        new GrpcFirstWalkIssuerCohortSourceClient(endpoints.worldRegistration(), tls, channels);
    components.opened.push(registration);
    registration.init();
    var worldPreparation =
        new CanonicalWorldInstancePreparationClient(endpoints.world(), tls, channels, namespace);
    components.opened.push(worldPreparation);
    worldPreparation.init();
    var worldActivation =
        new GrpcWorldOriginalStartSessionProtectedActivationClient(
            endpoints.world(), tls, channels, namespace);
    components.opened.push(worldActivation);
    worldActivation.init();
    var worldHold =
        new WorldCanonicalInitialAdmissionHoldClient(endpoints.world(), tls, channels, namespace);
    components.opened.push(worldHold);
    worldHold.init();
    var accountProjection =
        new StartSessionRedeemedOperationProjectionClient(
            endpoints.accountAuthority(), tls, channels, namespace);
    components.opened.push(accountProjection);
    accountProjection.init();
    var accountProtection =
        new GrpcAccountStartSessionAdmissionProtectionClient(
            endpoints.account(), tls, channels, namespace);
    components.opened.push(accountProtection);
    accountProtection.init();
    var accountSettlement =
        new GrpcAccountStartSessionAdmissionProtectionSettlementClient(
            endpoints.account(), tls, channels, namespace);
    components.opened.push(accountSettlement);
    accountSettlement.init();
    var itemSetup = new WorldItemSetupClient(endpoints.entity(), tls, channels, namespace);
    components.opened.push(itemSetup);
    itemSetup.init();

    var authoredSources = new GameSessionAuthoredWorldSourceRepository(dsl);
    var catalogs = new GameSessionCanonicalRealmCatalogRepository(dsl);
    var associations = new CanonicalGameInstanceLaunchAssociationRepository(dsl, namespace);
    var templates = new GameSessionStartSessionTemplateAssociationRepository(dsl, attempts);
    var intents = new CanonicalInitialAdmissionIntentRepository(dsl, catalogs, associations);
    var protections = new AccountInitialAdmissionProtectionBindingRepository(dsl);
    var admissions =
        new CanonicalInitialAdmissionRepository(
            dsl,
            catalogs,
            new GameSessionCanonicalAdmissionPointerRepository(
                dsl, catalogs, new GameplayAdmissionPointerEventRepository(dsl)));
    return new OrdinaryDevLaunchOwner(
        namespace,
        new OrdinaryDevLaunchOwner.Repositories(
            new OrdinaryFirstWalkLaunchRepository(dsl, attempts, transactions),
            attempts,
            templates,
            new GameSessionStartSessionLaunchDescriptorContinuationService(
                attempts,
                templates,
                new GameSessionStartSessionLaunchDescriptorRepository(dsl, templates),
                accountProjection,
                descriptorReads,
                transactions,
                namespace),
            new OrdinaryFirstWalkCatalogPreparation(
                authoredSources,
                new GameSessionFreshTenantAssociationRepository(dsl),
                catalogs,
                transactions),
            new GameSessionCanonicalLaunchPreparationService(
                descriptors,
                catalogs,
                authoredSources,
                new GameSessionCanonicalLaunchPreparationRepository(dsl, catalogs),
                attempts,
                transactions,
                namespace),
            new GameSessionCanonicalStartingInstanceRepository(dsl, namespace),
            associations,
            intents,
            protections,
            new ProtectedCanonicalInitialAdmissionCoordinator(
                admissions,
                new CanonicalHumanRuntimeCompletionRepository(dsl, namespace),
                protections,
                accountProtection,
                new AuthenticatedCanonicalInitialAdmissionWorldVerifier(
                    worldHold, intents, namespace),
                transactions,
                namespace)),
        new OrdinaryDevLaunchOwner.Clients(
            sources,
            tenants,
            policies,
            templateReads,
            registration,
            worldPreparation,
            worldActivation,
            worldHold,
            accountSettlement,
            new WorldStartingItems(policies, worldPreparation, itemSetup)),
        transactions);
  }
}
