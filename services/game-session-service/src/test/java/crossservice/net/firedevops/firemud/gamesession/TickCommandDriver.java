package net.firedevops.firemud.gamesession;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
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
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpreter;
import net.firedevops.firemud.gamesession.presentation.LookViewOutput;
import net.firedevops.firemud.gamesession.service.CommandService;
import net.firedevops.firemud.gamesession.service.GameplayAdmissionPointerAuthorityService;
import net.firedevops.firemud.gamesession.service.GameplayAdmissionPointerMutation;
import net.firedevops.firemud.gamesession.service.TickService;
import net.firedevops.firemud.gamesession.test.LookTestFixtures;
import net.firedevops.firemud.gamesession.testsupport.GameplayAsyncAssertions;
import net.firedevops.firemud.gamesession.testsupport.GameplayCrossServiceStack;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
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
  private final CommandScenario.Mode mode;
  private final List<Long> instances = new ArrayList<>();
  private int queued;

  // Only the batch fixture interposes on the automatic processTick call inside enqueue.
  // Enqueue still writes through the real engine. The driver calls that engine directly to drain.
  static class ManualTicks {
    private TickService engine;

    @Bean
    @Primary
    TickService queueOnly(@Qualifier("tickServiceImpl") TickService delegate) {
      engine = delegate;
      var proxy = new ProxyFactory(delegate);
      proxy.addAdvice(
          (MethodInterceptor)
              invocation ->
                  invocation.getMethod().getName().equals("processTick")
                      ? null
                      : invocation.proceed());
      return (TickService) proxy.getProxy();
    }
  }

  TickCommandDriver(
      PostgreSQLContainer<?> postgres,
      GenericContainer<?> redis,
      Connection reader,
      CommandScenario.Mode mode)
      throws Exception {
    this.mode = mode;
    reader.setNetworkTimeout(Runnable::run, CommandWork.NETWORK_MS);
    this.reader = reader;
    boolean batch = mode == CommandScenario.Mode.BATCH;
    Class<?>[] configs =
        batch
            ? new Class<?>[] {CommandWork.class, CommandWork.Channels.class, ManualTicks.class}
            : new Class<?>[] {CommandWork.class, CommandWork.Channels.class};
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
            .withGameSessionConfigs(configs)
            .withGameLogicConfigs(CommandWork.Channels.class)
            .start();
    try {
      commands = stack.gameSessionBean(CommandService.class);
      ticks =
          batch
              ? stack.gameSessionBean(ManualTicks.class).engine
              : stack.gameSessionBean(TickService.class);
      work = stack.gameSessionBean(CommandWork.CountingDatabase.class);
      countRedisCommands("coordinationRedisConnectionFactory");
      countRedisCommands("cacheRedisConnectionFactory");
    } catch (RuntimeException | Error failure) {
      stack.close();
      throw failure;
    }
  }

  // The fixture shares an endpoint, but each role has its own Lettuce client.
  // Probe both listeners before the scenario takes its initial counter snapshot.
  private void countRedisCommands(String name) {
    var factory = stack.gameSession().bean(name, LettuceConnectionFactory.class);
    factory.getRequiredNativeClient().addListener(work);
    // Lettuce chooses its command listener writer when it opens a connection.
    factory.resetConnection();
    try (var connection = factory.getConnection()) {
      long before = work.snapshot().get("redis");
      assertEquals("PONG", connection.ping(), name);
      assertTrue(
          work.snapshot().get("redis") > before, () -> "No Redis commands counted for " + name);
    }
  }

  @Override
  public boolean supports(CommandScenario scenario) {
    return true;
  }

  @Override
  public void enter(int players, int worlds) throws Exception {
    var redis =
        stack.gameSession().bean("coordinationStringRedisTemplate", StringRedisTemplate.class);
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
    // Exclude unrelated sweeps. Only the batch fixture suppresses the immediate tick.
    stack
        .gameSessionBean(ScheduledAnnotationBeanPostProcessor.class)
        .getScheduledTasks()
        .forEach(task -> task.cancel(false));
    stack.freshGameplayBaseline(1L, 1L, 7000L, 7L);
    // Like GameplayLoadScenarios, skip target 2 reserved for the built-in sandbox.
    stack.insertRunningGameInstance(1L, 7000L, 7L, false);
    var authority = stack.gameSessionBean(GameplayAdmissionPointerAuthorityService.class);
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
    if (mode == CommandScenario.Mode.BATCH || mode == CommandScenario.Mode.IDLE) {
      return;
    }
    if (mode != CommandScenario.Mode.QUICK) {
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
  public boolean send(int player, Command command) throws Exception {
    String id = Long.toString(session(player));
    if (command == Command.LOOK) {
      // LOOK returns its view synchronously. Its tick ledger entry has no movement effect.
      var result = stack.gameSessionBean(TextCommandInterpreter.class).interpret(id, "look", false);
      if (!result.commandResult().accepted()) {
        return false;
      }
      assertTrue(
          result.outputs().stream().anyMatch(output -> output.payload() instanceof LookViewOutput),
          "Accepted LOOK must return a room view");
      return true;
    }
    var response = commands.enqueue(id, command == Command.NORTH ? "north" : "south", false);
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
  public void queueMove(int player) {
    var response = commands.enqueue(Long.toString(session(player)), "north", false);
    assertTrue(response.accepted(), () -> "Batch move refused: " + response.errorCode());
    queued++;
  }

  @Override
  public void tick(int world) throws SQLException {
    long instance = instances.get(world);
    ticks.processTick(1L, instance);
    // The separate observer also catches a swallowed tick failure or an unintended early drain.
    try (var check =
        reader.prepareStatement(
            """
            SELECT last_committed_tick_id,
                   (SELECT count(*) FROM gameplay_command WHERE game_instance_id = ?
                        AND gameplay_result = 'APPLIED' AND completed_at IS NOT NULL)
            FROM runtime_region_status WHERE tenant_id = 1 AND game_instance_id = ?
            """)) {
      check.setLong(1, instance);
      check.setLong(2, instance);
      try (var result = check.executeQuery()) {
        assertTrue(result.next(), "Missing world");
        assertEquals(1L, result.getLong(1), "Expected exactly one committed tick");
        assertEquals(queued, result.getInt(2), "Expected the whole batch to apply");
      }
    }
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
