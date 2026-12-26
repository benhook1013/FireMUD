package net.firedevops.firemud.gamesession.region;

import io.grpc.ServerServiceDefinition;
import io.grpc.TlsServerCredentials;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.security.PrivateMethodAccess;
import net.firedevops.firemud.entitymanagement.service.impl.RegionLookEntities;
import net.firedevops.firemud.entitymanagement.service.impl.RegionLookRpc;
import net.firedevops.firemud.entitymanagement.v1.RegionLookServiceGrpc;
import net.firedevops.firemud.gamelogic.client.RegionLookSources;
import net.firedevops.firemud.gamelogic.region.MovePlanner;
import net.firedevops.firemud.gamelogic.region.RegionPlanningRpc;
import net.firedevops.firemud.gamelogic.service.LookAggregationService;
import net.firedevops.firemud.gamelogic.service.LookResultRenderer;
import net.firedevops.firemud.gamelogic.v1.RegionPlanningServiceGrpc;
import net.firedevops.firemud.gamesession.client.RegionLookClient;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import net.firedevops.firemud.worldmanagement.tenant.RegionalSpeedWorld;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

/** Three private loopback services. All reads, planning, settlement and applies use real mTLS. */
public final class RegionalSpeedServices implements AutoCloseable {
  private static final String NS = "playable-dev";
  private static final String PREFIX = "spiffe://firemud/ns/" + NS + "/sa/";
  private static final String SESSION = "game-session-service";
  private static final String LOGIC = "game-logic-service";
  private static final String WORLD = "world-management-service";
  private static final String ENTITY = "entity-management-service";
  private final ArrayDeque<AutoCloseable> cleanup = new ArrayDeque<>();
  private final LoopbackMtlsTestPki.Pki pki;
  private final RegionGrpcCalls calls;
  private final RegionLookClient client;

  public RegionalSpeedServices(
      Path scratch, DataSource world, DSLContext entities, List<UUID> instances) throws Exception {
    pki =
        LoopbackMtlsTestPki.createInProcess(
            "regional-speed",
            new IdentitySpec(WORLD, PREFIX + WORLD, true),
            new IdentitySpec(ENTITY, PREFIX + ENTITY, true),
            new IdentitySpec(LOGIC, PREFIX + LOGIC, true),
            new IdentitySpec("planner", PREFIX + LOGIC, false),
            new IdentitySpec(SESSION, PREFIX + SESSION, false));
    var endpoints = new ServiceEndpointsProperties();
    var factory = new GrpcChannelFactory();
    try {
      var db = DSL.using(new TransactionAwareDataSourceProxy(world), SQLDialect.POSTGRES);
      var service =
          RegionalSpeedWorld.bind(
              db,
              new DataSourceTransactionManager(world),
              Files.readString(
                  Path.of(
                      "../world-management-service/src/test/resources/controlled-first-walk-installation.json")),
              instances);
      endpoints.setWorldManagementService(
          start(WORLD, service, GrpcRequestBytePolicy.worldRegionMoves()));
      var entityAccess =
          new PrivateMethodAccess(
              Map.of(
                  PrivateMethodAccess.workload(NS, LOGIC),
                  Set.of(RegionLookServiceGrpc.getReadLookEntitiesMethod().getFullMethodName())));
      var entity = new RegionLookRpc(entityAccess::requireCaller, new RegionLookEntities(entities));
      endpoints.setEntityManagementService(
          start(ENTITY, entityAccess.bind(entity.bindService()), GrpcRequestBytePolicy.ordinary()));

      var tls = pki.clientProperties(scratch, pki.identity("planner"));
      var routes =
          factory.buildNonRetryingChannel(endpoints.getWorldManagementService(), 6565, tls, false);
      cleanup.push(() -> routes.shutdownNow().awaitTermination(5, TimeUnit.SECONDS));
      var sources = new RegionLookSources(endpoints, tls, factory);
      cleanup.push(sources);
      var reads =
          sources.resolver(new LookAggregationService(null, null, new LookResultRenderer()));
      var access =
          new PrivateMethodAccess(
              Map.of(
                  PrivateMethodAccess.workload(NS, SESSION),
                  Set.of(
                      RegionPlanningServiceGrpc.getPlanMovesMethod().getFullMethodName(),
                      RegionPlanningServiceGrpc.getResolveRegionLookMethod().getFullMethodName())));
      var logic =
          new RegionPlanningRpc(
              NS,
              access::requireCaller,
              new MovePlanner(routes, NS, 80, region -> 1000),
              reads::resolve);
      endpoints.setGameLogicService(
          start(LOGIC, access.bind(logic.bindService()), GrpcRequestBytePolicy.ordinary()));

      var sessionTls = pki.clientProperties(scratch, pki.identity(SESSION));
      calls = new RegionGrpcCalls(endpoints, sessionTls, factory, NS);
      cleanup.push(calls);
      client = new RegionLookClient(endpoints, sessionTls, factory);
      cleanup.push(client);
      client.init();
    } catch (Exception failure) {
      close();
      throw failure;
    }
  }

  private String start(String name, ServerServiceDefinition service, GrpcRequestBytePolicy policy)
      throws Exception {
    var factory =
        new BoundedGrpcServerFactory(
            "127.0.0.1:0",
            List.of(),
            pki.keyManagerFactory(pki.identity(name)),
            pki.trustManagerFactory(),
            TlsServerCredentials.ClientAuth.REQUIRE,
            policy,
            policy.transportMaximumBytes());
    factory.addService(service);
    var listener = factory.createServer().start();
    cleanup.push(() -> listener.shutdownNow().awaitTermination(5, TimeUnit.SECONDS));
    return "127.0.0.1:" + listener.getPort();
  }

  public RegionCalls calls() {
    return calls;
  }

  public RegionPlayerLook look(DSLContext db) {
    return new RegionPlayerLook(db, client);
  }

  @Override
  public void close() throws Exception {
    Exception failed = null;
    while (!cleanup.isEmpty()) {
      try {
        cleanup.pop().close();
      } catch (Exception problem) {
        failed = problem;
      }
    }
    if (failed != null) throw failed;
  }
}
