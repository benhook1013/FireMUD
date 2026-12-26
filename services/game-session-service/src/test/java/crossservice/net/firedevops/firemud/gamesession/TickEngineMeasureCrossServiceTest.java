package net.firedevops.firemud.gamesession;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.firedevops.firemud.gamesession.service.*;
import net.firedevops.firemud.gamesession.test.LookTestFixtures;
import net.firedevops.firemud.gamesession.testsupport.*;
import net.firedevops.firemud.test.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.*;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Throwaway measurement. Never commit. */
@Testcontainers
class TickEngineMeasureCrossServiceTest {
  @Container
  static final PostgreSQLContainer<?> PG =
      new PostgreSQLContainer<>(TestContainerImages.postgres())
          .withDatabaseName("firemud").withUsername("firemud").withPassword("firemud")
          .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements",
              "-c", "pg_stat_statements.track=top", "-c", "max_connections=200");

  static final Network NET = Network.newNetwork();

  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379).withNetwork(NET).withNetworkAliases("coord")
          .withCommand("redis-server", "--appendonly", "yes", "--appendfsync", "everysec", "--repl-diskless-sync-delay", "0");

  @Container
  static final GenericContainer<?> REPLICA =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379).withNetwork(NET)
          .withCommand("redis-server", "--replicaof", "coord", "6379");

  static org.springframework.data.redis.core.StringRedisTemplate redisStats;
  static GameplayCrossServiceStack stack;
  static final Map<Long, GameplayAdmissionPointerSnapshot> POINTERS = new HashMap<>();

  static void seed(long id, long instance) {
    var pointer = POINTERS.computeIfAbsent(instance, i -> stack.gameSessionBean(GameplayAdmissionPointerAuthorityService.class)
        .upsertPointer(new GameplayAdmissionPointerMutation("demo-player-" + i, "W" + i, "production", "Live Realm", 1L, i,
            false, false, false, "SHARED", "ALLOW_NEW", "test/gameplay-load", "measure", "load-test:" + i, 0L, 0L, null)));
    stack.seedLiveSession(id, 1L, id, "p" + id, id, "p" + id, instance, LookTestFixtures.ROOM_ID, null,
        "demo-player-" + instance, "production", pointer.pointerVersion(), "SHARED");
  }

  static JdbcTemplate jdbc;
  static void out(String s) { System.err.println("MEASURE " + s); }

  record Counts(long sql, long tx, long redis) {}

  static Counts counts() throws Exception {
    var row = jdbc.queryForMap(
        "select coalesce(sum(calls) filter (where query !~* '^(begin|commit|rollback|set|show|start)' and query !~ 'pg_stat'),0) s,"
            + " coalesce(sum(calls) filter (where query ~* '^(commit)'),0) t from pg_stat_statements");
    long redis = 0;
    var info = redisStats.execute((org.springframework.data.redis.core.RedisCallback<Properties>) c -> c.serverCommands().info("commandstats"));
    for (String k : info.stringPropertyNames())
      if (!k.contains("info") && !k.contains("ping") && !k.contains("replconf")) redis += Long.parseLong(info.getProperty(k).replaceAll("^calls=(\\d+),.*", "$1").trim());
    return new Counts(((Number) row.get("s")).longValue(), ((Number) row.get("t")).longValue(), redis);
  }

  static String pct(List<Long> ns) {
    var a = ns.stream().sorted().toList();
    if (a.isEmpty()) return "none";
    return "p50=%.1fms p95=%.1fms max=%.1fms".formatted(
        a.get(a.size() / 2) / 1e6, a.get((int) (a.size() * .95)) / 1e6, a.get(a.size() - 1) / 1e6);
  }

  @Test
  void measure() throws Exception {
    try (var opened = GameplayCrossServiceStack.defaultDemoBuilder(PG, REDIS, 7000L)
        .withSocialEnabled(true)
        .withGameSessionProps(Map.of(
            "game.tick-duration-ms", "3600000", "GAME_SESSION_MAX_MSGS_PER_SEC", "1000000",
            "logging.level.root", "WARN", "logging.level.net.firedevops", "WARN"))
        .withGameLogicProps(Map.of("logging.level.root", "WARN"))
        .start()) {
      stack = opened;
      redisStats = stack.gameSessionBean(org.springframework.data.redis.core.StringRedisTemplate.class);
      jdbc = stack.jdbc();
      jdbc.execute("create extension if not exists pg_stat_statements");
      stack.freshGameplayBaseline(1L, 1L, 7000L, 7L);
      var commands = stack.gameSessionBean(CommandService.class);
      var ticks = stack.gameSessionBean(TickService.class);
      var sessions = stack.gameSessionBean(SessionContextService.class);
      int worlds = 16;
      long[] instance = new long[worlds];
      for (int w = 0; w < worlds; w++) instance[w] = stack.insertRunningGameInstance(1L, 7100L + w, 7L, false);
      int perWorld = 50;
      long[][] sid = new long[worlds][perWorld];
      for (int w = 0; w < worlds; w++)
        for (int p = 0; p < perWorld; p++) {
          long id = 100_000L + w * 1000L + p;
          sid[w][p] = id;
          seed(id, instance[w]);
        }

      // Empty tick
      for (int i = 0; i < 100; i++) ticks.processTick(1L, instance[0]);
      var b = counts();
      List<Long> t = new ArrayList<>();
      for (int i = 0; i < 200; i++) { long s = System.nanoTime(); ticks.processTick(1L, instance[0]); t.add(System.nanoTime() - s); }
      var a = counts();
      out("empty tick " + pct(t) + " sql/tick=" + (a.sql - b.sql) / 200.0 + " tx=" + (a.tx - b.tx) / 200.0 + " redis=" + (a.redis - b.redis) / 200.0);

      // Batched ticks of 1, 10, 50 moves
      boolean[] north = new boolean[worlds];
      Arrays.fill(north, true);
      for (int n : new int[] {50, 1, 10, 50}) {
        t.clear();
        double sql = 0, tx = 0, red = 0, eSql = 0, eRed = 0; long enq = 0; int rounds = n == 1 ? 30 : 12, moved = 0;
        for (int r = 0; r < rounds; r++) {
          String cmd = r % 2 == 0 ? "north" : "south";
          String dest = r % 2 == 0 ? LookTestFixtures.DESTINATION_ROOM_ID : LookTestFixtures.ROOM_ID;
          ticks.pauseTicks("measure");
          var c0 = counts(); long s0 = System.nanoTime();
          for (int p = 0; p < n; p++) {
            var res = commands.enqueue(Long.toString(sid[0][p]), cmd, false);
            if (!res.accepted()) throw new IllegalStateException(res.toString());
          }
          enq += System.nanoTime() - s0;
          ticks.resumeTicks("measure");
          var c1 = counts(); long s = System.nanoTime();
          ticks.processTick(1L, instance[0]);
          t.add(System.nanoTime() - s);
          var c2 = counts();
          sql += c2.sql - c1.sql; tx += c2.tx - c1.tx; red += c2.redis - c1.redis; eSql += c1.sql - c0.sql; eRed += c1.redis - c0.redis;
          for (int p = 0; p < n; p++)
            if (dest.equals(sessions.findBySessionId(sid[0][p]).orElseThrow().roomInstanceId())) moved++;
        }
        double m = n * rounds;
        out("tick of " + n + " moves " + pct(t) + " moved=" + moved + "/" + (int) m
            + " per-move sql=" + sql / m + " tx=" + tx / m + " redis=" + red / m
            + " | enqueue per command ms=" + enq / 1e6 / m + " sql=" + eSql / m + " redis=" + eRed / m);
      }

      // Real path: closed loop, each player sends the next move once the last one took effect.
      for (int[] shape : new int[][] {{1, 1}, {1, 10}, {1, 50}, {4, 50}, {16, 50}}) {
        int w = shape[0], n = shape[1];
        for (int x = 0; x < w; x++) for (int p = 0; p < n; p++)
          seed(sid[x][p], instance[x]);
        var lat = new ConcurrentLinkedQueue<Long>();
        var refused = new AtomicInteger(); var stuck = new AtomicInteger();
        long end = System.nanoTime() + 10_000_000_000L;
        // The one-second tick, as the scheduler gives it: each world once a second.
        var pool = Executors.newFixedThreadPool(8);
        var sched = Executors.newSingleThreadScheduledExecutor();
        int fw = w;
        sched.scheduleWithFixedDelay(() -> { for (int x = 0; x < fw; x++) { long i = instance[x]; pool.execute(() -> ticks.processTick(1L, i)); } }, 500, 1000, TimeUnit.MILLISECONDS);
        var c0 = counts(); long begin = System.nanoTime();
        try (var ex = Executors.newVirtualThreadPerTaskExecutor()) {
          for (int x = 0; x < w; x++) for (int p = 0; p < n; p++) {
            long id = sid[x][p];
            ex.submit(() -> {
              boolean up = true;
              while (System.nanoTime() < end) {
                long s = System.nanoTime();
                var res = commands.enqueue(Long.toString(id), up ? "north" : "south", false);
                if (!res.accepted()) { refused.incrementAndGet(); Thread.sleep(20); continue; }
                String dest = up ? LookTestFixtures.DESTINATION_ROOM_ID : LookTestFixtures.ROOM_ID;
                boolean ok = false;
                while (System.nanoTime() < end + 5_000_000_000L) {
                  if (dest.equals(sessions.findBySessionId(id).orElseThrow().roomInstanceId())) { ok = true; break; }
                  Thread.sleep(10);
                }
                if (!ok) { stuck.incrementAndGet(); return null; }
                lat.add(System.nanoTime() - s);
                up = !up;
              }
              return null;
            });
          }
        }
        double secs = (System.nanoTime() - begin) / 1e9;
        sched.shutdownNow(); pool.shutdown(); pool.awaitTermination(10, TimeUnit.SECONDS);
        var c1 = counts();
        out("closed loop worlds=" + w + " players=" + w * n + " moves/s=%.1f ".formatted(lat.size() / secs)
            + pct(new ArrayList<>(lat)) + " refused=" + refused + " stuck=" + stuck + " sql/move=" + (c1.sql - c0.sql) / (double) Math.max(1, lat.size()));
      }

      // Full batches of 50 in many worlds at once: do worlds run side by side?
      for (int w : new int[] {1, 2, 4, 8, 16}) {
        ticks.pauseTicks("measure");
        for (int x = 0; x < w; x++) for (int p = 0; p < perWorld; p++) {
          seed(sid[x][p], instance[x]);
          commands.enqueue(Long.toString(sid[x][p]), "north", false);
        }
        ticks.resumeTicks("measure");
        var pool = Executors.newFixedThreadPool(Math.min(8, w));
        long s = System.nanoTime();
        for (int x = 0; x < w; x++) { long i = instance[x]; pool.execute(() -> ticks.processTick(1L, i)); }
        pool.shutdown(); pool.awaitTermination(60, TimeUnit.SECONDS);
        double ms = (System.nanoTime() - s) / 1e6;
        int moved = 0;
        for (int x = 0; x < w; x++) for (int p = 0; p < perWorld; p++)
          if (LookTestFixtures.DESTINATION_ROOM_ID.equals(sessions.findBySessionId(sid[x][p]).orElseThrow().roomInstanceId())) moved++;
        out("side by side worlds=" + w + " moves=" + moved + "/" + w * perWorld + " total=%.0fms moves/s=%.0f".formatted(ms, moved / ms * 1000));
      }
      jdbc.queryForList("select calls, round(mean_exec_time::numeric,3) ms, left(regexp_replace(query,'\\s+',' ','g'),130) q from pg_stat_statements order by calls desc limit 25")
          .forEach(r -> out(r.toString()));
    }
  }
}
