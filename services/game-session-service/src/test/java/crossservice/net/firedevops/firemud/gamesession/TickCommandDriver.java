package net.firedevops.firemud.gamesession;

import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamesession.service.CommandService;
import net.firedevops.firemud.gamesession.service.GameplayAdmissionPointerAuthorityService;
import net.firedevops.firemud.gamesession.service.GameplayAdmissionPointerMutation;
import net.firedevops.firemud.gamesession.service.TickService;
import net.firedevops.firemud.gamesession.test.LookTestFixtures;
import net.firedevops.firemud.gamesession.testsupport.GameplayAsyncAssertions;
import net.firedevops.firemud.gamesession.testsupport.GameplayCrossServiceStack;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

final class TickCommandDriver implements CommandDriver {
  private final GameplayCrossServiceStack stack;
  private final CommandService commands;
  private final TickService ticks;
  private final CommandWork.CountingDatabase work;
  private final Connection reader;
  private final Map<String, CompletableFuture<Boolean>> pending = new ConcurrentHashMap<>();
  private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(9);
  private final List<ScheduledFuture<?>> tasks = new ArrayList<>();
  private final boolean periodicTicks;
  private long idleWorld;

  TickCommandDriver(
      PostgreSQLContainer<?> postgres,
      GenericContainer<?> redis,
      Connection reader,
      boolean periodicTicks)
      throws Exception {
    this.periodicTicks = periodicTicks;
    this.reader = reader;
    stack =
        GameplayCrossServiceStack.defaultDemoBuilder(postgres, redis, 7000L)
            .withSocialEnabled(true)
            .withGameSessionProps(
                Map.of(
                    "game.tick-duration-ms",
                    "3600000",
                    "GAME_SESSION_MAX_MSGS_PER_SEC",
                    "1000000",
                    "logging.level.root",
                    "WARN",
                    "logging.level.net.firedevops",
                    "WARN"))
            .withGameLogicProps(Map.of("logging.level.root", "WARN"))
            .withGameSessionConfigs(CommandWork.class, CommandWork.Channels.class)
            .withGameLogicConfigs(CommandWork.Channels.class)
            .start();
    try {
      commands = stack.gameSessionBean(CommandService.class);
      ticks = stack.gameSessionBean(TickService.class);
      work = stack.gameSessionBean(CommandWork.CountingDatabase.class);
      stack
          .gameSessionBean(LettuceConnectionFactory.class)
          .getRequiredNativeClient()
          .addListener(work);
    } catch (RuntimeException failure) {
      stack.close();
      throw failure;
    }
  }

  @Override
  public void enter(int players, int worlds) throws Exception {
    var redis = stack.gameSessionBean(StringRedisTemplate.class);
    GameplayAsyncAssertions.assertEventually(
        "Redis replica online",
        Duration.ofSeconds(30),
        () -> {
          Properties info =
              redis.execute(
                  (RedisCallback<Properties>)
                      connection -> connection.serverCommands().info("replication"));
          return info != null && info.getProperty("slave0", "").contains("state=online");
        });
    // Exclude unrelated sweeps. Enqueue still runs its immediate tick on the real command path.
    stack
        .gameSessionBean(ScheduledAnnotationBeanPostProcessor.class)
        .getScheduledTasks()
        .forEach(task -> task.cancel(false));
    stack.freshGameplayBaseline(1L, 1L, 7000L, 7L);
    // Like GameplayLoadScenarios, skip target 2 reserved for the built-in sandbox.
    stack.insertRunningGameInstance(1L, 7000L, 7L, false);
    var authority = stack.gameSessionBean(GameplayAdmissionPointerAuthorityService.class);
    List<Long> instances = new ArrayList<>();
    for (int w = 0; w < worlds; w++) {
      long instance = stack.insertRunningGameInstance(1L, 7100L + w, 7L, false);
      instances.add(instance);
      String slug = "demo-player-" + instance;
      var pointer =
          authority.upsertPointer(
              new GameplayAdmissionPointerMutation(
                  slug,
                  "World " + instance,
                  "production",
                  "Live Realm",
                  1L,
                  instance,
                  false,
                  false,
                  false,
                  "SHARED",
                  "ALLOW_NEW",
                  "test/gameplay-load",
                  "Command speed",
                  "load-test:" + instance,
                  0L,
                  0L,
                  null));
      for (int player = w; player < players; player += worlds) {
        long id = session(player);
        stack.seedLiveSession(
            id,
            1L,
            id,
            "p" + id,
            id,
            "p" + id,
            instance,
            LookTestFixtures.ROOM_ID,
            null,
            slug,
            "production",
            pointer.pointerVersion(),
            "SHARED");
      }
    }
    work.verifyJdbcCounts();
    idleWorld = instances.getFirst();
    if (periodicTicks) {
      for (long world : instances) {
        tasks.add(
            scheduler.scheduleWithFixedDelay(
                () -> ticks.processTick(1L, world), 500, 1000, TimeUnit.MILLISECONDS));
      }
    }
    tasks.add(scheduler.scheduleWithFixedDelay(this::readAnswers, 0, 10, TimeUnit.MILLISECONDS));
  }

  private static long session(int player) {
    return 100_000L + player;
  }

  @Override
  public boolean move(int player, String direction) throws Exception {
    var response = commands.enqueue(Long.toString(session(player)), direction, false);
    if (!response.accepted()) {
      return false;
    }
    var answer = new CompletableFuture<Boolean>();
    pending.put(response.commandId(), answer);
    return answer.get();
  }

  // One observer query for all waiting players, outside the service pool and its counters.
  private void readAnswers() {
    if (pending.isEmpty()) {
      return;
    }
    try (var query =
        reader.prepareStatement(
            """
            SELECT command_id, gameplay_result FROM gameplay_command
            WHERE completed_at IS NOT NULL AND command_id = ANY (?)
            """)) {
      query.setArray(1, reader.createArrayOf("varchar", pending.keySet().toArray()));
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          pending.remove(rows.getString(1)).complete("APPLIED".equals(rows.getString(2)));
        }
      }
    } catch (Exception failure) {
      pending.values().forEach(answer -> answer.completeExceptionally(failure));
      throw new IllegalStateException("Reading command results", failure);
    }
  }

  @Override
  public void idleTick() {
    ticks.processTick(1L, idleWorld);
  }

  @Override
  public Map<String, Long> counts() {
    return work.snapshot();
  }

  @Override
  public void close() throws Exception {
    try (stack;
        scheduler) {
      for (var task : tasks) {
        if (task.isDone()) {
          task.get();
        }
        task.cancel(false);
      }
      scheduler.shutdown();
    }
  }
}
