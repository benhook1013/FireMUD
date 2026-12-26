package net.firedevops.firemud.gamesession.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.security.OrdinaryDevPrivateListener;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayRosterClient;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayRosterRecoveryClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient;
import net.firedevops.firemud.gamesession.client.GameDesignPublishedRealmPolicyClient;
import net.firedevops.firemud.gamesession.client.OrdinaryDevPreseededAssignmentClient;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRosterReferenceOwner;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRosterReferencePolicy;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRosterSelectionService;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.impl.OrdinaryDevGameSessionRosterReadRegistration;
import org.jooq.DSLContext;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Everything Game Session reads to list the launched realm and its assigned character in an
 * ordinary {@code playable-dev} first walk. The assignment listeners and PLAY share one instance,
 * so both see the same published route and the same roster references. Reading is all it does.
 */
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP",
    justification = "It hands its shared read owners to the first-walk composition only.")
public final class OrdinaryFirstWalkPlayerSources implements AutoCloseable {
  private static final String NS = FirstWalkWorkload.NAMESPACE;
  private static final String ENTITY = "entity-management-service";

  /** Kept for a day, which outlasts any playable-dev retry; nothing here schedules a cleanup. */
  private static final CanonicalGameplayRosterReferencePolicy REFERENCES =
      new CanonicalGameplayRosterReferencePolicy(
          Duration.ofDays(1), Duration.ofHours(1), Duration.ofDays(1), Duration.ofHours(1), 100);

  private final GameSessionCanonicalRealmCatalogRepository catalogs;
  private final GameSessionCanonicalAdmissionPointerRepository pointers;
  private final CanonicalGameInstanceLaunchAssociationRepository launches;
  private final CanonicalGameplayBindingInventoryRepository bindings;
  private final CanonicalPlayerRouteReadService routes;
  private final CanonicalPublishedPlayerRouteReadService published;
  private final OrdinaryGameplayHelpTopics helpTopics;
  private final CanonicalGameplayRosterReferenceOwner references;
  private final CanonicalGameplayRosterSelectionService rosters;
  private final CanonicalPreseededActorRuntimeReferenceClient actors;
  private final OrdinaryDevPreseededAssignmentClient assignments;
  private final Deque<AutoCloseable> clients = new ArrayDeque<>();

  OrdinaryFirstWalkPlayerSources(
      FirstWalkWorkload workload,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      GameplayAdmissionPointerEventRepository pointerEvents,
      MeterRegistry meters)
      throws IOException {
    catalogs = new GameSessionCanonicalRealmCatalogRepository(dsl, transactions, NS);
    pointers = new GameSessionCanonicalAdmissionPointerRepository(dsl, catalogs, pointerEvents);
    launches = new CanonicalGameInstanceLaunchAssociationRepository(dsl, NS);
    bindings = new CanonicalGameplayBindingInventoryRepository(dsl);
    var admissions = new CanonicalInitialAdmissionRepository(dsl, catalogs, pointers);
    routes = new CanonicalPlayerRouteReadService(NS, catalogs, admissions, launches);

    var tls = workload.tls();
    var channels = workload.channels();
    var gameDesign = new ServiceEndpointsProperties();
    gameDesign.setGameDesignService(
        FirstWalkWorkload.endpoint("game-design-service", FirstWalkPorts.GAME_DESIGN_LAUNCH_READ));
    var entity = new ServiceEndpointsProperties();
    entity.setEntityManagementService(
        FirstWalkWorkload.endpoint(ENTITY, FirstWalkPorts.ENTITY_ASSIGNMENT));
    try {
      var policies =
          open(
              new GameDesignPublishedRealmPolicyClient(gameDesign, tls, channels, NS),
              GameDesignPublishedRealmPolicyClient::init);
      published =
          new CanonicalPublishedPlayerRouteReadService(NS, routes, catalogs, launches, policies);
      helpTopics =
          new OrdinaryGameplayHelpTopics(
              target -> published.readCurrent(target).policySetEvidence(),
              policies::readPublishedHelpTopics);
      references =
          OrdinaryDevGameSessionRosterReadRegistration.createReferenceOwner(
              true,
              NS,
              dsl,
              new TransactionTemplate(transactions),
              REFERENCES,
              published,
              routes,
              admissions,
              open(
                  new CanonicalGameplayRosterRecoveryClient(entity, tls, channels, NS),
                  CanonicalGameplayRosterRecoveryClient::init),
              meters);
      var referenceProvider = new DefaultListableBeanFactory();
      referenceProvider.registerSingleton("references", references);
      rosters =
          new CanonicalGameplayRosterSelectionService(
              routes,
              published,
              open(
                  new CanonicalGameplayRosterClient(
                      entity,
                      tls,
                      channels,
                      NS,
                      referenceProvider.getBeanProvider(
                          CanonicalGameplayRosterReferenceOwner.class)),
                  CanonicalGameplayRosterClient::init));
      actors =
          open(
              new CanonicalPreseededActorRuntimeReferenceClient(entity, tls, channels, NS),
              CanonicalPreseededActorRuntimeReferenceClient::init);
      assignments =
          open(
              new OrdinaryDevPreseededAssignmentClient(entity, tls, channels),
              OrdinaryDevPreseededAssignmentClient::init);
    } catch (IOException | RuntimeException failure) {
      closeAfter(failure);
      throw failure;
    }
  }

  public CanonicalGameplayBindingInventoryRepository bindings() {
    return bindings;
  }

  public CanonicalGameInstanceLaunchAssociationRepository launches() {
    return launches;
  }

  public CanonicalPlayerRouteReadService routes() {
    return routes;
  }

  public CanonicalPublishedPlayerRouteReadService published() {
    return published;
  }

  OrdinaryGameplayHelpTopics helpTopics() {
    return helpTopics;
  }

  public CanonicalGameplayRosterReferenceOwner references() {
    return references;
  }

  /** Entity's assign and receipt calls for the operator's one assignment. */
  public OrdinaryDevPreseededAssignmentClient assignments() {
    return assignments;
  }

  GameSessionCanonicalRealmCatalogRepository catalogs() {
    return catalogs;
  }

  GameSessionCanonicalAdmissionPointerRepository pointers() {
    return pointers;
  }

  CanonicalGameplayRosterSelectionService rosters() {
    return rosters;
  }

  CanonicalPreseededActorRuntimeReferenceClient actors() {
    return actors;
  }

  private <T extends AutoCloseable> T open(
      T client, OrdinaryDevPrivateListener.Initializer<? super T> initializer) throws IOException {
    clients.push(client);
    initializer.init(client);
    return client;
  }

  private void closeAfter(Exception failure) {
    try {
      close();
    } catch (IOException cleanup) {
      failure.addSuppressed(cleanup);
    }
  }

  @Override
  public void close() throws IOException {
    IOException failure = null;
    while (!clients.isEmpty()) {
      try {
        clients.pop().close();
      } catch (Exception closing) {
        if (failure == null) failure = new IOException("First-walk player sources close failed");
        failure.addSuppressed(closing);
      }
    }
    if (failure != null) throw failure;
  }
}
