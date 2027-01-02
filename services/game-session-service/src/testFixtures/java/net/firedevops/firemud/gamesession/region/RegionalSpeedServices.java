package net.firedevops.firemud.gamesession.region;

import static org.junit.jupiter.api.Assertions.assertEquals;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.ServerServiceDefinition;
import io.grpc.TlsServerCredentials;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.security.PrivateMethodAccess;
import net.firedevops.firemud.entitymanagement.health.RegionHealthRepository;
import net.firedevops.firemud.entitymanagement.items.RegionItemRepository;
import net.firedevops.firemud.entitymanagement.items.RegionItemsRpc;
import net.firedevops.firemud.entitymanagement.items.WorldItemSetup;
import net.firedevops.firemud.entitymanagement.v1.HealthAllocation;
import net.firedevops.firemud.entitymanagement.v1.HealthReceipt;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.SealedHealthPlan;
import net.firedevops.firemud.gamelogic.client.RegionLookSources;
import net.firedevops.firemud.gamelogic.region.MovePlanner;
import net.firedevops.firemud.gamelogic.region.RegionPlanningRpc;
import net.firedevops.firemud.gamelogic.service.LookAggregationService;
import net.firedevops.firemud.gamelogic.service.LookResultRenderer;
import net.firedevops.firemud.gamelogic.service.RegionLookResolver;
import net.firedevops.firemud.gamelogic.v1.RegionPlanningServiceGrpc;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.RegionHealthClient;
import net.firedevops.firemud.gamesession.client.RegionLookClient;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import net.firedevops.firemud.worldmanagement.tenant.RegionalSpeedWorld;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

/** Three private loopback services. All reads, planning, settlement and applies use real mTLS. */
public final class RegionalSpeedServices implements AutoCloseable {
  private static final Path WORLD_MIGRATIONS =
      Path.of("../world-management-service/src/main/resources/db/migration");
  private static final Path ENTITY_MIGRATIONS =
      Path.of("../entity-management-service/src/main/resources/db/migration");

  public record AdmittedPlayer(CanonicalGameplayBindingIdentity identity, UUID realm) {}

  private static String prefix(Path path, String stop, String schema) throws Exception {
    String sql = Files.readString(path);
    return sql.substring(0, sql.indexOf(stop)).replace("${serviceSchema}", schema);
  }

  public static String commandSchema(String schema) throws Exception {
    // These post-PLAY fixtures start with an empty admission inventory. Install the tables
    // needed by open and by V1091's settlement check, which V1094 extends in place.
    var migrations = Path.of("src/main/resources/db/migration");
    String teardown =
        prefix(
            migrations.resolve("V1091__original_new_admitted_teardown.sql"),
            "CREATE FUNCTION guard_gs_original_new_admitted_teardown()",
            schema);
    return prefix(
            migrations.resolve("V29__canonical_gameplay_binding_inventory_foundation.sql"),
            "CREATE TABLE game_session_canonical_binding_account_index_obligation",
            schema)
        + prefix(
            migrations.resolve("V1063__original_new_tenant_capacity_execution.sql"),
            "ALTER TABLE game_session_canonical_binding_transition",
            schema)
        + prefix(
            migrations.resolve("V1066__original_new_admitted_logout_intent.sql"),
            "CREATE FUNCTION guard_gs_original_new_admitted_logout_intent()",
            schema)
        + prefix(
            migrations.resolve("V1075__canonical_movement_root.sql"),
            "CREATE FUNCTION gs_guard_canonical_movement_batch()",
            schema)
        + prefix(
            migrations.resolve("V1077__canonical_spatial_effect_barrier.sql"),
            "CREATE FUNCTION gs_guard_pickup_barrier()",
            schema)
        + teardown.substring(teardown.indexOf("CREATE FUNCTION gs_admitted_effects_unsettled("))
        + regionalTables(schema);
  }

  private static String regionalTables(String schema) throws Exception {
    return prefix(
            Path.of("src/main/resources/db/migration/V1094__region_commands.sql"),
            "INSERT INTO game_session_runtime_family_classification",
            schema)
        + prefix(
            Path.of("src/main/resources/db/migration/V1095__region_actions.sql"),
            "DO $migration$\nDECLARE definition text; original text; replacement text;",
            schema)
        + prefix(
            Path.of("src/main/resources/db/migration/V1097__region_command_actor_index.sql"),
            "DO $migration$",
            schema)
        + prefix(
            Path.of("src/main/resources/db/migration/V1098__sealed_regional_health.sql"),
            "DO $migration$",
            schema);
  }

  public static LettuceConnectionFactory coordination(GenericContainer<?> redis) throws Exception {
    var role = new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379));
    var password = UUID.randomUUID().toString();
    role.setUsername("gamesession_coord_app");
    role.setPassword(password);
    assertEquals(
        "OK",
        redis
            .execInContainer(
                "redis-cli",
                "ACL",
                "SETUSER",
                role.getUsername(),
                "reset",
                "on",
                ">" + password,
                "~tick-executor-lease:*",
                "+hello",
                "+ping",
                "+client|setinfo",
                "+acl|whoami",
                "+script|load",
                "+evalsha",
                "+get",
                "+set",
                "+pttl",
                "+pexpire")
            .getStdout()
            .trim());
    var connection = new LettuceConnectionFactory(role);
    connection.afterPropertiesSet();
    return connection;
  }

  public static void expireOnlyGrant(GenericContainer<?> redis) throws Exception {
    var keys =
        redis
            .execInContainer("redis-cli", "--scan", "--pattern", "tick-executor-lease:*")
            .getStdout()
            .lines()
            .toList();
    assertEquals(1, keys.size());
    assertEquals(
        "1",
        redis.execInContainer("redis-cli", "PEXPIRE", keys.getFirst(), "0").getStdout().trim());
  }

  /** The slow part of {@link #populate}. A caller with a short lease runs it before the lease. */
  public static void migrate(PostgreSQLContainer<?> pg) {
    Flyway.configure()
        .dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
        .schemas("world_management_service")
        .defaultSchema("world_management_service")
        .placeholders(Map.of("serviceSchema", "world_management_service"))
        .locations(
            "filesystem:" + WORLD_MIGRATIONS.toAbsolutePath().normalize(),
            "filesystem:"
                + Path.of("../common-saga/src/main/resources/db/migration/saga")
                    .toAbsolutePath()
                    .normalize())
        .load()
        .migrate();
  }

  public static void populate(
      PostgreSQLContainer<?> pg, int count, int worlds, Optional<AdmittedPlayer> admission)
      throws Exception {
    migrate(pg);
    try (var connection = pg.createConnection("");
        var sql = connection.createStatement()) {
      sql.execute("create schema speed");
      sql.execute("set search_path to speed,world_management_service,public");
      var seed =
          Files.readString(Path.of("src/test/resources/regional-speed.sql"))
              .replace(":players", Integer.toString(count))
              .replace(":worlds", Integer.toString(worlds));
      int projections = seed.indexOf("CREATE TABLE world_instance");
      sql.execute(seed.substring(0, projections));
      if (admission.isPresent()) {
        if (count != 1 || worlds != 1)
          throw new IllegalArgumentException("Expected a single admission");
        var player = admission.orElseThrow();
        var id = player.identity();
        var db = DSL.using(connection, SQLDialect.POSTGRES);
        db.execute(
            "update worlds set tenant=?,instance=?,region=?,realm=?,namespace=?",
            id.tenantId(),
            id.gameInstanceId(),
            id.regionId(),
            player.realm(),
            id.playableStateNamespaceId());
        db.execute(
            "update players p set"
                + " tenant=w.tenant,instance=w.instance,region=w.region,realm=w.realm,namespace=w.namespace,account=?,actor=?,session=?"
                + " from worlds w",
            id.accountId(),
            id.characterId(),
            UUID.fromString(id.sessionId()));
      }
      sql.execute(seed.substring(projections));
      sql.execute(
          prefix(
              WORLD_MIGRATIONS.resolve("V1078__world_player_movement.sql"),
              "DROP TRIGGER trg_world_guard_initial_character_location",
              "speed"));
      sql.execute(
          prefix(
              WORLD_MIGRATIONS.resolve("V1081__region_move_answers.sql"),
              "CREATE OR REPLACE FUNCTION world_guard_character_movement()",
              "speed"));
      // Match the migrated character_location shape. Move both the guard and its search_path
      // into speed so it checks the fixture's own movement receipts.
      sql.execute(
          """
          DO $fixture$
          BEGIN
            EXECUTE replace(
                pg_get_functiondef('world_management_service.world_guard_character_movement()'::regprocedure),
                'world_management_service', 'speed');
          END;
          $fixture$;
          CREATE TRIGGER guard BEFORE UPDATE ON speed.character_location
              FOR EACH ROW EXECUTE FUNCTION speed.world_guard_character_movement();
          """);
      sql.execute(
          prefix(
              ENTITY_MIGRATIONS.resolve("V1031__region_items.sql"),
              "INSERT INTO entity_runtime_family_classification",
              "speed"));
      // LOOK reads the authored population and the EXAMINE description from the same fixture.
      sql.execute(
          prefix(
              ENTITY_MIGRATIONS.resolve("V1032__room_population.sql"),
              "-- [jooq ignore start]",
              "speed"));
      sql.execute(
          prefix(
              ENTITY_MIGRATIONS.resolve("V1033__item_examine_description.sql"),
              "-- [jooq ignore start]",
              "speed"));
      sql.execute(commandSchema("speed"));
      sql.execute(
          prefix(
              Path.of(
                  "../entity-management-service/src/main/resources/db/migration/V1033__item_examine_description.sql"),
              "-- [jooq ignore start]",
              "speed"));
      sql.execute(
          prefix(
              Path.of(
                  "../entity-management-service/src/main/resources/db/migration/V1034__regional_health.sql"),
              "INSERT INTO entity_runtime_family_classification",
              "speed"));
      sql.execute("analyze");
    }
  }

  /** Seed each item actor's own room through Entity's private launch seam. */
  public static void lamps(DataSource pool, int worlds) {
    var db = DSL.using(new TransactionAwareDataSourceProxy(pool), SQLDialect.POSTGRES);
    var setup = new WorldItemSetup(db, new DataSourceTransactionManager(pool), 200);
    for (var row : db.fetch("select tenant,instance,version from worlds")) {
      var kind = UUID.randomUUID();
      var version = row.get("version", UUID.class);
      var lamp =
          ItemKind.newBuilder()
              .setKindId(kind.toString())
              .setGameVersionId(version.toString())
              .setName("a brass lamp")
              .setPlural("brass lamps")
              .addWords("lamp")
              .setCanCarry(true)
              .build();
      var rooms =
          db.fetch(
                  "select room from players where instance=? and (player / ?) % 5=4 order by room",
                  row.get("instance", UUID.class), worlds)
              .map(r -> new WorldItemSetup.Placement(r.get("room", Long.class), kind, 1));
      setup.install(
          row.get("tenant", UUID.class),
          row.get("instance", UUID.class),
          version,
          List.of(lamp),
          rooms);
    }
  }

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
  private final RegionHealthClient health;
  private final RegionHealthRepository healthStorage;

  public RegionalSpeedServices(
      Path scratch, DataSource world, DataSource itemSource, List<UUID> instances)
      throws Exception {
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
      var itemDb = DSL.using(new TransactionAwareDataSourceProxy(itemSource), SQLDialect.POSTGRES);
      healthStorage = new RegionHealthRepository(itemDb);
      var itemTransactions = new DataSourceTransactionManager(itemSource);
      var repository = new RegionItemRepository(itemDb, itemTransactions, 100, 200);
      var setup = new WorldItemSetup(itemDb, itemTransactions, 200);
      endpoints.setEntityManagementService(
          start(
              ENTITY,
              RegionItemsRpc.bind(itemDb, repository, setup),
              GrpcRequestBytePolicy.ordinary()));

      var tls = pki.clientProperties(scratch, pki.identity("planner"));
      var routes =
          factory.buildNonRetryingChannel(endpoints.getWorldManagementService(), 6565, tls, false);
      cleanup.push(() -> routes.shutdownNow().awaitTermination(5, TimeUnit.SECONDS));
      var items =
          factory.buildNonRetryingChannel(endpoints.getEntityManagementService(), 6565, tls, false);
      cleanup.push(() -> items.shutdownNow().awaitTermination(5, TimeUnit.SECONDS));
      var sources = new RegionLookSources(endpoints, tls, factory);
      cleanup.push(sources);
      var reads =
          new RegionLookResolver(
              sources, new LookAggregationService(null, null, new LookResultRenderer()));
      var access =
          new PrivateMethodAccess(
              Map.of(
                  PrivateMethodAccess.workload(NS, SESSION),
                  Set.of(
                      RegionPlanningServiceGrpc.getPlanMovesMethod().getFullMethodName(),
                      RegionPlanningServiceGrpc.getResolveInventoryMethod().getFullMethodName(),
                      RegionPlanningServiceGrpc.getResolveRegionLookMethod().getFullMethodName(),
                      RegionPlanningServiceGrpc.getResolveRegionLooksMethod()
                          .getFullMethodName())));
      var logic =
          new RegionPlanningRpc(
              NS, access::requireCaller, new MovePlanner(routes, items, NS, region -> 1000), reads);
      endpoints.setGameLogicService(
          start(LOGIC, access.bind(logic.bindService()), GrpcRequestBytePolicy.ordinary()));

      var sessionTls = pki.clientProperties(scratch, pki.identity(SESSION));
      calls = new RegionGrpcCalls(endpoints, sessionTls, factory, NS);
      cleanup.push(calls);
      client = new RegionLookClient(endpoints, sessionTls, factory);
      cleanup.push(client);
      client.init();
      health = new RegionHealthClient(endpoints, sessionTls, factory);
      cleanup.push(health);
      health.init();
    } catch (Exception failure) {
      close();
      throw failure;
    }
  }

  private String start(String name, ServerServiceDefinition service, GrpcRequestBytePolicy policy)
      throws Exception {
    return start(name, List.of(service), policy);
  }

  private String start(
      String name, List<ServerServiceDefinition> services, GrpcRequestBytePolicy policy)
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
    services.forEach(factory::addService);
    var listener = factory.createServer().start();
    cleanup.push(() -> listener.shutdownNow().awaitTermination(5, TimeUnit.SECONDS));
    return "127.0.0.1:" + listener.getPort();
  }

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification =
          "Both scheduler runs share one set of RPC channels. Only this fixture closes them.")
  public RegionCalls calls() {
    return calls;
  }

  public RegionPlayerLook look(DSLContext db) {
    return new RegionPlayerLook(db, client);
  }

  public RegionPlayerCommands.Health health() {
    return health::read;
  }

  public HealthAllocation allocateHealth(SealedHealthPlan plan, RegionOwner writer) {
    return healthStorage.allocate(plan, writer);
  }

  public HealthReceipt applyHealth(
      SealedHealthPlan plan, HealthAllocation allocation, RegionOwner writer) {
    return healthStorage.apply(plan, allocation, writer);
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
