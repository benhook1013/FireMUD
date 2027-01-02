package net.firedevops.firemud.worldmanagement.service.impl;

import static net.firedevops.firemud.worldmanagement.WorldPostgresMigrationTestSupport.migration;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.List;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.tenant.RegionMovePostgresProof;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers(disabledWithoutDocker = false)
@SuppressWarnings("resource")
class WorldLookupPlansPostgresIntegrationTest {
  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private static final String SCHEMA = "world_management_service";
  private static final List<String> TABLES =
      List.of(
          "world_instance",
          "region_instance",
          "room_instance",
          "room_instance_exit",
          "character_location",
          "world_move_region");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  void lookAndMoveReadOnlyBoundedRowsWithEmptyAndFreshStatistics() {
    var source =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    migration(source, SCHEMA, null).migrate();
    var sql = DSL.using(source, SQLDialect.POSTGRES);
    // One large world exposes room scans that look cheap across many small worlds.
    sql.transaction(config -> checkWorlds(DSL.using(config), 1, false));
    sql.transaction(config -> checkWorlds(DSL.using(config), 200, false));
    sql.transaction(config -> checkWorlds(DSL.using(config), 20, true));
  }

  private static void checkWorlds(DSLContext sql, int worlds, boolean fresh) {
    // Copy the migrated types and indexes. Autovacuum cannot refresh temporary table statistics.
    sql.execute("SET LOCAL jit = off");
    for (String table : TABLES) {
      sql.execute(
          "CREATE TEMP TABLE "
              + table
              + " (LIKE "
              + SCHEMA
              + "."
              + table
              + " INCLUDING INDEXES) ON COMMIT DROP");
    }
    // Project the lookup columns only. The real placement and constraints run in
    // RegionMovePostgresProof.
    sql.execute(
        """
        DO $$
        DECLARE col record;
        BEGIN
          FOR col IN SELECT c.relname, a.attname FROM pg_attribute a
            JOIN pg_class c ON c.oid=a.attrelid
            WHERE c.relnamespace=pg_my_temp_schema() AND c.relkind='r'
              AND a.attnum>0 AND a.attnotnull AND NOT a.attisdropped
              AND NOT EXISTS (SELECT FROM pg_constraint p WHERE p.conrelid=c.oid
                AND p.contype='p' AND a.attnum=ANY(p.conkey))
          LOOP
            EXECUTE format('ALTER TABLE pg_temp.%I ALTER COLUMN %I DROP NOT NULL',col.relname,col.attname);
          END LOOP;
        END $$
        """);
    if (fresh) populate(sql, worlds);
    for (String table : TABLES) sql.execute("ANALYZE pg_temp." + table);
    if (!fresh) populate(sql, worlds);

    int world = worlds / 2 + 1;
    var player = sql.fetchSingle("SELECT * FROM players WHERE id=? AND player=0", world);
    var tenant = player.get("tenant");
    var instance = player.get("inst");
    var region = player.get("region");
    for (int count : List.of(1, 64)) {
      String readers =
          sql.fetchSingle(
                  """
                  SELECT jsonb_agg(jsonb_build_object('n',player,'ns',ns,'actor',actor,'scope','SHARED',
                    'account',account,'realm',realm) ORDER BY player)::text
                  FROM players WHERE id=? AND player<?
                  """,
                  world,
                  count)
              .get(0, String.class);
      checkPlans(
          sql,
          worlds,
          "LOOK",
          RegionLookRoom.ROOM_QUERY,
          count,
          tenant,
          instance,
          region,
          1L,
          0L,
          readers);
    }
    for (int count : List.of(1, 100)) {
      String picks =
          sql.fetchSingle(
                  """
                  SELECT jsonb_agg(jsonb_build_object('ordinal',player,'actor',actor,'account',account,
                    'namespace',ns,'scope','SHARED','realm',realm,'direction','NORTH') ORDER BY player)::text
                  FROM players WHERE id=? AND player<?
                  """,
                  world,
                  count)
              .get(0, String.class);
      checkPlans(
          sql, worlds, "LOCK", RegionMovePostgresProof.lockQuery(), count, picks, tenant, instance);
      for (String route : RegionMovePostgresProof.routeQueries()) {
        checkPlans(
            sql,
            worlds,
            route.contains("FOR SHARE") ? "APPLY" : "MOVE",
            route,
            count,
            picks,
            tenant,
            instance,
            region);
      }
    }
  }

  private static void checkPlans(
      DSLContext sql, int worlds, String operation, String query, int count, Object... args) {
    // EXPLAIN EXECUTE exercises both the first plan and the one PostgreSQL can reuse.
    String[] parts = query.split("\\?", -1);
    assertThat(parts).hasSize(args.length + 1);
    var prepare = new StringBuilder("PREPARE lookup AS ").append(parts[0]);
    for (int i = 1; i < parts.length; i++) prepare.append('$').append(i).append(parts[i]);
    sql.execute(prepare.toString());
    String placeholders = String.join(",", Collections.nCopies(args.length, "?"));
    String explain =
        sql.renderInlined(
            DSL.sql(
                "EXPLAIN (ANALYZE, TIMING OFF, FORMAT JSON) EXECUTE lookup(" + placeholders + ")",
                args));
    for (String mode : List.of("force_custom_plan", "force_generic_plan")) {
      sql.execute("SET LOCAL plan_cache_mode = " + mode);
      String label = worlds + " worlds " + operation + " " + count + " " + mode;
      var root = JSON.readTree(sql.fetchSingle(explain).get(0, String.class)).get(0).get("Plan");
      assertThat(root.get("Actual Rows").asDouble()).as(label).isEqualTo(count);
      int expansions = checkScans(root, label);
      assertThat(expansions).as(label + " pick expansions").isOne();
    }
    sql.execute("DEALLOCATE lookup");
  }

  private static int checkScans(JsonNode node, String label) {
    double loops = node.get("Actual Loops").asDouble();
    int expansions = 0;
    // The sole table function is jsonb_to_recordset.
    if ("Function Scan".equals(node.get("Node Type").asString())) {
      assertThat(loops).as(label + " pick loops").isEqualTo(1);
      expansions++;
    }
    if (node.has("Relation Name") || "Bitmap Index Scan".equals(node.get("Node Type").asString())) {
      // EXPLAIN averages rows per loop. One scan may visit all 200 world headers or a
      // world's 500 rooms, never other worlds' rooms, characters or exits in bulk.
      double rows =
          node.get("Actual Rows").asDouble()
              + node.path("Rows Removed by Filter").asDouble(0)
              + node.path("Rows Removed by Index Recheck").asDouble(0);
      assertThat(rows * loops)
          .as(
              "%s rows read by %s",
              label, node.path("Alias").asString(node.path("Index Name").asString("")))
          .isLessThanOrEqualTo(500);
      if ("world_instance".equals(node.path("Relation Name").asString(""))) {
        assertThat(loops).as(label + " world loops").isEqualTo(1);
      }
    }
    for (var child : node.path("Plans")) expansions += checkScans(child, label);
    return expansions;
  }

  private static void populate(DSLContext sql, int worlds) {
    // Up to ten tenants. The single-world case has 10,000 rooms, the others 500 per world.
    sql.execute(
        """
        CREATE TEMP TABLE worlds ON COMMIT DROP AS
        SELECT n::bigint id, (n%10+1)::bigint nt, lpad((n%10+1)::text,32,'0')::uuid tenant,
          gen_random_uuid() inst, gen_random_uuid() region, gen_random_uuid() realm,
          gen_random_uuid() ns, gen_random_uuid() ver FROM generate_series(1,?::integer) n
        """,
        worlds);
    sql.execute(
        """
        CREATE TEMP TABLE players ON COMMIT DROP AS
        SELECT worlds.*, k player, gen_random_uuid() account, gen_random_uuid() actor, id*10000+2*k+1 room
        FROM worlds, generate_series(0,99) k
        """);
    // The world under test is busy: 20,000 more characters, all standing in its first room.
    sql.execute(
        """
        INSERT INTO players SELECT worlds.*, 100+k, gen_random_uuid(), gen_random_uuid(), id*10000+1
        FROM worlds, generate_series(0,19999) k WHERE id=?
        """,
        worlds / 2 + 1);
    sql.execute(
        """
        INSERT INTO world_instance(id,tenant_id,game_instance_id,version_id,published_release_bundle_ref,
          status,lifecycle_epoch,canonical_tenant_id,canonical_game_instance_id)
        SELECT id,nt,id,1,'x','ACTIVE',1,tenant,inst FROM worlds
        """);
    sql.execute(
        """
        INSERT INTO region_instance(id,tenant_id,game_instance_id,world_instance_id,
          operational_region_id,canonical_region_instance_id,name)
        SELECT id,nt,id,id,region,gen_random_uuid(),'Region' FROM worlds
        """);
    sql.execute(
        """
        INSERT INTO room_instance(id,tenant_id,game_instance_id,room_instance_row_id,template_room_id,
          region_instance_id,name,description,name_localized_variants_json,description_localized_variants_json,version)
        SELECT k,nt,id,k,k,id,'Room '||k,repeat('A plain room. ',20),'{}','{}',1
        FROM worlds, generate_series(id*10000+1,id*10000+?::integer) k
        """,
        worlds == 1 ? 10000 : 500);
    sql.execute(
        """
        INSERT INTO room_instance_exit(id,tenant_id,game_instance_id,from_room_instance_record_id,
          to_room_instance_record_id,direction,cost,version)
        SELECT id,tenant_id,game_instance_id,id,CASE WHEN id%2=1 THEN id+1 ELSE id-1 END,
          CASE WHEN id%2=1 THEN 'north' ELSE 'south' END,1,1 FROM room_instance
        UNION ALL SELECT id+100000000,tenant_id,game_instance_id,id,id-1,'east',1,1
        FROM room_instance WHERE id%2=0
        """);
    sql.execute(
        """
        INSERT INTO character_location(canonical_tenant_id,realm_id,playable_state_namespace_id,
          playable_state_scope,canonical_game_instance_id,world_instance_id,canonical_account_id,
          character_id,canonical_version_id,active_lifecycle_epoch,runtime_room_instance_id,row_version,
          entity_assignment_operation_id)
        SELECT tenant,realm,ns,'SHARED',inst,id,account,actor,ver,1,room,0,gen_random_uuid() FROM players
        """);
    sql.execute(
        """
        INSERT INTO world_move_region(tenant_id,game_instance_id,region_id,region_epoch,last_batch_tick)
        SELECT tenant,inst,region,1,5 FROM worlds
        """);
  }
}
