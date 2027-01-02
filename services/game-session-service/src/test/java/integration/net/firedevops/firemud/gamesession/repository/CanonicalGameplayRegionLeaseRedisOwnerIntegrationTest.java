package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.Empty;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.protocol.CommandKeyword;
import io.lettuce.core.protocol.CommandType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.region.RegionCalls;
import net.firedevops.firemud.gamesession.region.RegionCommands;
import net.firedevops.firemud.gamesession.region.RegionScheduler;
import net.firedevops.firemud.gamesession.region.RegionSessions;
import net.firedevops.firemud.gamesession.region.RegionSettings;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionResponse;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class CanonicalGameplayRegionLeaseRedisOwnerIntegrationTest {
  private static final String PRINCIPAL = "gamesession_coord_app";
  private static final String PASSWORD = UUID.randomUUID().toString();
  private static final int PORT = 6379;

  @Container
  private static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(PORT);

  @Test
  void schedulerTakesTheLiveGrantOnceAndOldRenewalCannotMoveItsExpiry() throws Exception {
    try (var redis = RedisFixture.open()) {
      var config = new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(PORT));
      config.setUsername(PRINCIPAL);
      config.setPassword(PASSWORD);
      var factory = new LettuceConnectionFactory(config);
      factory.afterPropertiesSet();
      var recovery = org.mockito.Mockito.mock(RegionCommands.Recovery.class);
      try (var scheduler = new RegionalLeaseOwner(new StringRedisTemplate(factory), recovery)) {
        var play =
            new CanonicalGameplayRegionLeaseRedisOwner(
                redis.ownerClient(), RedisFixture.redisUri(PRINCIPAL, PASSWORD), redis.catalog());
        var source = source(GAME_INSTANCE_ID_A);
        var region =
            CommandRegion.newBuilder()
                .setTenantId(TENANT_ID.toString())
                .setGameInstanceId(GAME_INSTANCE_ID_A.toString())
                .setRegionId(OPERATIONAL_REGION_ID.toString())
                .build();
        var requests = new java.util.HashMap<CommandRegion, Long>();
        scheduler.onTransferRequest(requests::put);
        scheduler.requestTransfer(source, 7);
        assertThat(requests).containsExactly(java.util.Map.entry(region, 7L));
        assertThat(scheduler.forTransfer(source, 7, identity("play"))).isEmpty();
        assertThat(redis.admin().dbsize()).isZero();
        seedMeta(redis.admin(), source);
        var original = play.acquire(source, 7, Duration.ofSeconds(30), identity("play"));
        var key = ascii(original.key());
        assertThat(scheduler.acquire(region, 7, 30000)).isEmpty();

        // Stop just after the renewal enters the grant's critical section.
        assertThat((boolean) ReflectionTestUtils.invokeMethod(original, "beginRenewal")).isTrue();
        try {
          assertThatThrownBy(() -> original.handoffTo(scheduler))
              .isInstanceOf(IllegalStateException.class);
        } finally {
          ReflectionTestUtils.invokeMethod(original, "endRenewal");
        }
        original.handoffTo(scheduler);
        var taken = scheduler.acquire(region, 7, 30000).orElseThrow();
        assertThat(taken.correlation()).isEqualTo(original.tokenCorrelation());
        assertThat(taken.current()).isTrue();
        var owner =
            RegionOwner.newBuilder()
                .setRegion(region)
                .setRegionEpoch(7)
                .setExecutorFence("first")
                .setOwnerCount(1)
                .build();
        taken.activated(owner);
        assertThat(scheduler.isActive(original)).isFalse();
        org.mockito.Mockito.when(recovery.active(owner, taken.correlation(), "play"))
            .thenReturn(true);
        assertThat(scheduler.isActive(original)).isTrue();
        assertThat(scheduler.forTransfer(source, 7, identity("play"))).isEmpty();
        original.handoffTo(scheduler);
        assertThat(scheduler.acquire(region, 7, 30000)).isEmpty();
        long expiry = redis.admin().pexpiretime(key);
        assertThatThrownBy(() -> play.renew(original, Duration.ofMinutes(1)))
            .isInstanceOf(IllegalStateException.class);
        // Bounded admissions can still revalidate but cannot extend the lease.
        play.forHandoffDeadline(Clock.systemUTC(), System.currentTimeMillis() + 5000)
            .renew(original, Duration.ofMinutes(1));
        assertThat(redis.admin().pexpiretime(key)).isEqualTo(expiry);
        redis.admin().flushdb();
        assertThat(scheduler.isActive(original)).isFalse();
        taken.retire();
        // A restart with only PostgreSQL progress must not require or rebuild old tick metadata.
        var first = CompletableFuture.supplyAsync(() -> scheduler.acquire(region, 7, 30000));
        var second = CompletableFuture.supplyAsync(() -> scheduler.acquire(region, 7, 30000));
        var winners =
            java.util.stream.Stream.of(
                    first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS))
                .flatMap(java.util.Optional::stream)
                .toList();
        assertThat(winners).hasSize(1);
        var next = winners.getFirst();
        assertThat(next.correlation()).isNotEqualTo(taken.correlation());
        assertThat(taken.renew()).isFalse();
        assertThat(next.current()).isTrue();
        assertThat(next.renew()).isTrue();
        var server = identity("successor");
        assertThat(scheduler.forTransfer(source, 7, server)).isEmpty();
        var successor = owner.toBuilder().setExecutorFence("fresh").setOwnerCount(2).build();
        next.activated(successor);
        assertThat(scheduler.forTransfer(source, 7, server)).isEmpty();
        org.mockito.Mockito.when(recovery.active(successor, next.correlation(), "successor"))
            .thenReturn(true);
        assertThat(scheduler.forTransfer(source, 7, identity("other"))).isEmpty();
        assertThat(scheduler.forTransfer(source, 8, server)).isEmpty();
        assertThat(scheduler.forTransfer(source(GAME_INSTANCE_ID_B), 7, server)).isEmpty();
        assertThat(scheduler.isActive(original)).isFalse();
        var loan = scheduler.forTransfer(source, 7, server).orElseThrow();
        assertThat(loan.tokenCorrelation()).isEqualTo(next.correlation());
        assertThat(scheduler.isActive(loan)).isTrue();
        assertThat(redis.admin().dbsize()).isOne();
        assertThatThrownBy(() -> play.requireCurrent(loan))
            .isInstanceOf(IllegalStateException.class);
        seedMeta(redis.admin(), source);
        play.requireCurrent(loan);
        assertThatThrownBy(() -> play.renew(loan, Duration.ofMinutes(1)))
            .isInstanceOf(IllegalStateException.class);
        redis.admin().pexpire(key, 10000);
        long before = redis.admin().pexpiretime(key);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var interruptedProbe = new CompletableFuture<Thread>();
        var release = new java.util.concurrent.CountDownLatch(1);
        when(recovery.active(successor, next.correlation(), "successor"))
            .thenAnswer(call -> {
              entered.countDown();
              try {
                release.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException expired) {
                interruptedProbe.complete(Thread.currentThread());
                Thread.currentThread().interrupt();
              }
              return true;
            })
            .thenReturn(true);
        try {
          assertThatThrownBy(() ->
                  play.forHandoffDeadline(Clock.systemUTC(), System.currentTimeMillis() + 2_000)
                      .renewForTransfer(loan, Duration.ofSeconds(30)))
              .isInstanceOf(IllegalStateException.class);
          assertThat(entered.getCount()).isZero();
          // Cancellation can return before the scheduler read leaves its callback.
          Thread probe = interruptedProbe.get(2, TimeUnit.SECONDS);
          assertThat(probe.join(Duration.ofSeconds(2)))
              .as("the interrupted scheduler read exited before the expiry check")
              .isTrue();
          assertThat(redis.admin().pexpiretime(key)).isEqualTo(before);
        } finally {
          release.countDown();
        }
        play.forHandoffDeadline(Clock.systemUTC(), System.currentTimeMillis() + 5000)
            .renewForTransfer(loan, Duration.ofSeconds(3));
        assertThat(redis.admin().pttl(key)).isGreaterThan(20000L);
        // The transfer needs longer than the scheduler's own 30 seconds. A concurrent scheduler
        // renewal must not take that time away before the installation commits.
        play.forHandoffDeadline(Clock.systemUTC(), System.currentTimeMillis() + 5000)
            .renewForTransfer(loan, Duration.ofSeconds(60));
        long transferExpiry = redis.admin().pexpiretime(key);
        assertThat(next.renew()).isTrue();
        assertThat(next.current()).isTrue();
        assertThat(redis.admin().pexpiretime(key)).isEqualTo(transferExpiry);
        redis.admin().pexpire(key, 10000);
        assertThat(next.renew()).isTrue();
        assertThat(redis.admin().pttl(key)).isBetween(20000L, 30000L);
        next.retire();
        assertThat(scheduler.forTransfer(source, 7, server)).isEmpty();
        assertThat(scheduler.isActive(loan)).isFalse();
        assertThatThrownBy(() ->
                play.forHandoffDeadline(Clock.systemUTC(), System.currentTimeMillis() + 5000)
                    .renewForTransfer(loan, Duration.ofSeconds(30)))
            .isInstanceOf(IllegalStateException.class);
      } finally {
        factory.destroy();
      }
    }
  }

  @Test
  void closingSpringContextReleasesBeforeRedisStopsAndRestartCanImmediatelyAcquire()
      throws Exception {
    try (var redis = RedisFixture.open()) {
      var config = new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(PORT));
      config.setUsername(PRINCIPAL);
      config.setPassword(PASSWORD);
      var region =
          CommandRegion.newBuilder()
              .setTenantId(TENANT_ID.toString())
              .setGameInstanceId(GAME_INSTANCE_ID_A.toString())
              .setRegionId(OPERATIONAL_REGION_ID.toString())
              .build();
      var key =
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  TENANT_ID, GAME_INSTANCE_ID_A, OPERATIONAL_REGION_ID));
      var commands = mock(RegionCommands.class);
      var recovery = mock(RegionCommands.Recovery.class);
      var calls = mock(RegionCalls.class);
      when(recovery.targets())
          .thenReturn(List.of(new RegionCommands.Target(region, 7, Optional.empty(), 250)));
      when(recovery.install(any(), any(), anyString()))
          .thenReturn(new RegionCommands.Installed(-1, Optional.empty()));
      when(calls.settle(any(), any()))
          .thenReturn(
              SettleRegionResponse.newBuilder()
                  .setInstalledWithoutMoves(Empty.getDefaultInstance())
                  .build());
      when(recovery.activate(any(), any())).thenReturn(true);
      var settings = new RegionSettings(250, 80, 60000, 4, 1, 2, 2, 3, 256, 64, 4);
      for (int start = 0; start < 2; start++) {
        var active = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(
                i -> {
                  active.countDown();
                  return java.util.Map.of();
                })
            .when(commands)
            .pickOrAdvance(any(), any());
        var factory = new LettuceConnectionFactory(config);
        try (var context = new GenericApplicationContext()) {
          context.registerBean(LettuceConnectionFactory.class, () -> factory);
          context.registerBean(
              RegionalLeaseOwner.class,
              () -> {
                try {
                  var client =
                      new StringRedisTemplate(context.getBean(LettuceConnectionFactory.class));
                  return new RegionalLeaseOwner(client, recovery);
                } catch (IOException failure) {
                  throw new UncheckedIOException(failure);
                }
              },
              definition -> definition.setDestroyMethodName("close"));
          context.registerBean(
              RegionScheduler.class,
              () ->
                  new RegionScheduler(
                      commands,
                      recovery,
                      context.getBean(RegionalLeaseOwner.class),
                      mock(RegionSessions.class),
                      calls,
                      settings),
              definition -> definition.setDestroyMethodName("close"));
          context.refresh();
          assertThat(active.await(5, TimeUnit.SECONDS)).isTrue();
          assertThat(redis.admin().pttl(key)).isGreaterThan(30000);
        }
        assertThat(factory.isRunning()).isFalse();
        assertThat(redis.admin().get(key)).isNull();
      }
    }
  }

  @Test
  void releaseDrainsOnCloseAndCannotRemoveASuccessor() throws Exception {
    try (var redis = RedisFixture.open()) {
      var config = new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(PORT));
      config.setUsername(PRINCIPAL);
      config.setPassword(PASSWORD);
      var factory = new LettuceConnectionFactory(config);
      factory.afterPropertiesSet();
      var recovery = org.mockito.Mockito.mock(RegionCommands.Recovery.class);
      var key =
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  TENANT_ID, GAME_INSTANCE_ID_A, OPERATIONAL_REGION_ID));
      var region =
          CommandRegion.newBuilder()
              .setTenantId(TENANT_ID.toString())
              .setGameInstanceId(GAME_INSTANCE_ID_A.toString())
              .setRegionId(OPERATIONAL_REGION_ID.toString())
              .build();
      try {
        var template = new StringRedisTemplate(factory);
        try (var scheduler = new RegionalLeaseOwner(template, recovery)) {
          var grant = scheduler.acquire(region, 7, 60000).orElseThrow();
          assertThat(grant.expired()).isFalse();
          assertThat(grant.renew()).isTrue();
          long checked = principalChecks(redis.admin());
          assertThat(checked).isPositive();
          assertThat(grant.current()).isTrue();
          assertThat(grant.renew()).isTrue();
          assertThat(principalChecks(redis.admin())).isEqualTo(checked);
          factory.resetConnection();
          assertThat(grant.current()).isTrue();
          assertThat(principalChecks(redis.admin())).isEqualTo(checked + 1);
          // Simulate a lost socket without deleting the lease. The same grant can resume.
          factory.stop();
          assertThatThrownBy(grant::renew).isInstanceOf(IllegalStateException.class);
          assertThat(grant.expired()).isFalse();
          factory.start();
          assertThat(grant.renew()).isTrue();
          grant.retire();
          assertThat(grant.expired()).isTrue();
        }
        assertThat(redis.admin().get(key)).isNull();
        byte[] successor = ascii(UUID.randomUUID().toString());
        try (var scheduler = new RegionalLeaseOwner(template, recovery)) {
          scheduler.acquire(region, 7, 60000).orElseThrow();
          redis.admin().psetex(key, 60000, successor);
          // Close while the old grant is still settling. Its release must compare the token.
        }
        assertThat(redis.admin().get(key)).isEqualTo(successor);
      } finally {
        factory.destroy();
      }
    }
  }

  private static long principalChecks(RedisCommands<byte[], byte[]> admin) {
    String prefix = "cmdstat_acl|whoami:calls=";
    return admin
        .info("commandstats")
        .lines()
        .filter(line -> line.startsWith(prefix))
        .mapToLong(line -> Long.parseLong(line.substring(prefix.length(), line.indexOf(','))))
        .findFirst()
        .orElse(0);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void interruptedHandoffCanResumeOnlyWithTheSameGrantAndRecipient(boolean expired)
      throws Exception {
    try (var redis = RedisFixture.open()) {
      var play =
          new CanonicalGameplayRegionLeaseRedisOwner(
              redis.ownerClient(), RedisFixture.redisUri(PRINCIPAL, PASSWORD), redis.catalog());
      var source = source(GAME_INSTANCE_ID_A);
      seedMeta(redis.admin(), source);
      var grant = play.acquire(source, 7, Duration.ofSeconds(30), identity("play"));
      long expiry = redis.admin().pexpiretime(ascii(grant.key()));
      // Simulate failure at the receiver before publishing the retained grant.
      var config = new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(PORT));
      config.setUsername(PRINCIPAL);
      config.setPassword(PASSWORD);
      var factory = new LettuceConnectionFactory(config);
      factory.afterPropertiesSet();
      try (var receiver =
          new RegionalLeaseOwner(
              new StringRedisTemplate(factory),
              org.mockito.Mockito.mock(RegionCommands.Recovery.class))) {
        factory.stop();
        assertThatThrownBy(() -> grant.handoffTo(receiver))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> play.renew(grant, Duration.ofMinutes(1)))
            .isInstanceOf(IllegalStateException.class);
        assertThat(redis.admin().pexpiretime(ascii(grant.key()))).isEqualTo(expiry);
        var other = mock(RegionalLeaseOwner.class);
        assertThatThrownBy(() -> grant.handoffTo(other)).isInstanceOf(IllegalStateException.class);
        org.mockito.Mockito.verifyNoInteractions(other);

        factory.start();
        if (expired) {
          redis.admin().pexpire(ascii(grant.key()), 0);
          assertThatThrownBy(() -> grant.handoffTo(receiver))
              .isInstanceOf(IllegalStateException.class);
          assertThat(play.isLost(grant)).isTrue();
        } else {
          grant.handoffTo(receiver);
          grant.handoffTo(receiver);
        }
        var region =
            CommandRegion.newBuilder()
                .setTenantId(TENANT_ID.toString())
                .setGameInstanceId(GAME_INSTANCE_ID_A.toString())
                .setRegionId(OPERATIONAL_REGION_ID.toString())
                .build();
        var retained = receiver.acquire(region, 7, 30000).orElseThrow();
        if (expired) assertThat(retained.correlation()).isNotEqualTo(grant.tokenCorrelation());
        else assertThat(retained.correlation()).isEqualTo(grant.tokenCorrelation());
        assertThat(retained.current()).isTrue();
        assertThat(receiver.acquire(region, 7, 30000)).isEmpty();
        retained.retire();
      } finally {
        factory.destroy();
      }
    }
  }

  @Test
  void physicalImageRetainsAbsoluteExpiryRatherThanOnlyItsPresence() {
    try (var redis = RedisFixture.open()) {
      var admin = redis.admin();
      byte[] key = ascii("physical-image-expiry");
      admin.set(key, ascii("unchanged"));
      byte[] persistent =
          CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, key);
      long expiresAt = (System.currentTimeMillis() / 1_000L + 60L) * 1_000L + 100L;
      admin.pexpireat(key, expiresAt);
      byte[] expiring =
          CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, key);
      String firstDeadline = Long.toString(expiresAt);
      assertThat(expiring)
          .isEqualTo(
              ascii("6:string" + firstDeadline.length() + ":" + firstDeadline + "9:unchanged"))
          .isNotEqualTo(persistent);
      assertThat(CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, key))
          .isEqualTo(expiring);
      long nextExpiry = expiresAt + 1L;
      admin.pexpireat(key, nextExpiry);
      String nextDeadline = Long.toString(nextExpiry);
      assertThat(CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, key))
          .isEqualTo(ascii("6:string" + nextDeadline.length() + ":" + nextDeadline + "9:unchanged"))
          .isNotEqualTo(expiring);
      admin.persist(key);
      assertThat(CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, key))
          .isEqualTo(persistent);
      admin.del(key);
      assertThat(CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(admin, key))
          .isNotEqualTo(persistent);
    }
  }

  @Test
  void expiredTimelineProbeAndInitializeRefuseBeforeAnyWrite() throws Exception {
    try (RedisFixture redis = RedisFixture.open();
        var connection = redis.ownerClient().connect(ByteArrayCodec.INSTANCE);
        var input =
            getClass()
                .getClassLoader()
                .getResourceAsStream("redis/lua/game-session-region-timeline-initialize.lua")) {
      var commands = connection.sync();
      String sha = commands.scriptLoad(input.readAllBytes());
      assertThat(commands.aclWhoami()).isEqualTo(PRINCIPAL);
      String token = UUID.randomUUID().toString();
      String operationId = UUID.randomUUID().toString();
      String sourceDigest = "a".repeat(64);
      for (boolean live : java.util.List.of(false, true)) {
        String region = (live ? "d" : "c").repeat(32);
        String tag = "r1-" + "a".repeat(32) + "-" + "b".repeat(32) + "-" + region;
        byte[][] keys = {
          ascii("tick-executor-lease:{" + tag + "}"), ascii("tick:{" + tag + "}:meta")
        };
        assertThat(redis.admin().type(keys[0])).isEqualTo("none");
        assertThat(redis.admin().type(keys[1])).isEqualTo("none");
        var redisTime = commands.time();
        long nowMillis =
            Long.parseLong(new String(redisTime.get(0), StandardCharsets.US_ASCII)) * 1_000L
                + Long.parseLong(new String(redisTime.get(1), StandardCharsets.US_ASCII)) / 1_000L;
        long frozenExpiry = live ? nowMillis + 30_000L : 1L;
        String deadline = Long.toString(frozenExpiry);
        for (String action : java.util.List.of("PROBE", "INITIALIZE")) {
          byte[][] args = {
            ascii("gs_region_timeline_init/v5"),
            ascii(action),
            ascii(token),
            ascii("1"),
            ascii(operationId),
            ascii(sourceDigest),
            // Request a TTL longer than the remaining deadline so the cap is observable.
            ascii("120000"),
            ascii("-1"),
            ascii(""),
            ascii(""),
            ascii(Long.toString(frozenExpiry)),
            ascii("1"),
            ascii(deadline)
          };
          Long outcome =
              commands.evalsha(sha, io.lettuce.core.ScriptOutputType.INTEGER, keys, args);
          boolean initializing = "INITIALIZE".equals(action);
          long successfulOutcome = initializing ? 1L : 4L;
          assertThat(outcome).isEqualTo(live ? successfulOutcome : -3L);
          if (live && initializing) {
            assertThat(redis.admin().get(keys[0])).containsExactly(ascii(token));
            assertThat(redis.admin().pttl(keys[0])).isPositive();
            assertThat(redis.admin().pexpiretime(keys[0])).isEqualTo(frozenExpiry);
            assertThat(redis.admin().hget(keys[1], ascii("first_timeline_operation_id")))
                .containsExactly(ascii(operationId));
            assertThat(redis.admin().hget(keys[1], ascii("first_timeline_source_digest")))
                .containsExactly(ascii(sourceDigest));
            assertThat(redis.admin().pttl(keys[1])).isEqualTo(-1L);

            args[1] = ascii("VERIFY");
            args[10] = ascii("0");
            args[11] = ascii("0");
            assertThat(
                    commands.<Long>evalsha(
                        sha, io.lettuce.core.ScriptOutputType.INTEGER, keys, args))
                .isEqualTo(3L);
            assertThat(redis.admin().get(keys[0])).containsExactly(ascii(token));
            assertThat(redis.admin().pexpiretime(keys[0])).isEqualTo(frozenExpiry);
            args[7] = ascii("0");
            assertThat(
                    commands.<Long>evalsha(
                        sha, io.lettuce.core.ScriptOutputType.INTEGER, keys, args))
                .isEqualTo(0L);
            redis.admin().hset(keys[1], ascii("current_tick_id"), ascii("9007199254740992"));
            redis.admin().hset(keys[1], ascii("current_tick_state"), ascii("STAGED"));
            args[7] = ascii("9007199254740993");
            assertThat(
                    commands.<Long>evalsha(
                        sha, io.lettuce.core.ScriptOutputType.INTEGER, keys, args))
                .isEqualTo(0L);
            args[7] = ascii("9007199254740992");
            assertThat(
                    commands.<Long>evalsha(
                        sha, io.lettuce.core.ScriptOutputType.INTEGER, keys, args))
                .isEqualTo(3L);
            args[7] = ascii("9007199254740991");
            assertThat(
                    commands.<Long>evalsha(
                        sha, io.lettuce.core.ScriptOutputType.INTEGER, keys, args))
                .isEqualTo(3L);
            // An exact-floor APPLIED tick still requires a terminal timestamp.
            redis.admin().hset(keys[1], ascii("current_tick_state"), ascii("APPLIED"));
            redis.admin().hset(keys[1], ascii("current_tick_terminal_at_ms"), ascii("1"));
            args[7] = ascii("9007199254740993");
            assertThat(
                    commands.<Long>evalsha(
                        sha, io.lettuce.core.ScriptOutputType.INTEGER, keys, args))
                .isEqualTo(0L);
            args[7] = ascii("9007199254740992");
            assertThat(
                    commands.<Long>evalsha(
                        sha, io.lettuce.core.ScriptOutputType.INTEGER, keys, args))
                .isEqualTo(3L);
          } else {
            assertThat(redis.admin().type(keys[0])).isEqualTo("none");
            assertThat(redis.admin().type(keys[1])).isEqualTo("none");
          }
        }
      }
    }
  }

  @Test
  void handoffBudgetClosesAConnectionWhoseRedisHandshakeNeverReplies() throws Exception {
    try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      listener.setSoTimeout(2_000);
      var disconnected = new CompletableFuture<Boolean>();
      Thread.ofVirtual()
          .start(() -> {
            try (var socket = listener.accept()) {
              socket.setSoTimeout(2_000);
              var input = socket.getInputStream();
              boolean handshakeReceived = input.read() != -1;
              while (input.read() != -1) {
                // Read the handshake without answering it.
              }
              disconnected.complete(handshakeReceived);
            } catch (IOException failure) {
              disconnected.completeExceptionally(failure);
            }
          });
      var uri =
          RedisURI.Builder.redis("127.0.0.1", listener.getLocalPort())
              .withTimeout(Duration.ofSeconds(10))
              .build();
      try (var client = RedisClient.create(uri)) {
        var catalog =
            RedisScriptCatalog.fromContributions(
                java.util.List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution()));
        Clock clock = Clock.systemUTC();
        var acquisitionStarted = new CompletableFuture<Void>();
        var elapsedNanos = new java.util.concurrent.atomic.AtomicLong();
        var refusal =
            CompletableFuture.runAsync(() -> {
              var owner =
                  new CanonicalGameplayRegionLeaseRedisOwner(client, uri, catalog)
                      .forHandoffDeadline(clock, clock.millis() + 1_000L);
              acquisitionStarted.complete(null);
              long started = System.nanoTime();
              assertThatThrownBy(() ->
                      owner.acquire(
                          source(GAME_INSTANCE_ID_A),
                          7L,
                          Duration.ofSeconds(30),
                          identity("stalled")))
                  .isInstanceOf(IllegalStateException.class);
              elapsedNanos.set(System.nanoTime() - started);
            });
        acquisitionStarted.get(2, TimeUnit.SECONDS);
        // The future timeout is only a watchdog; the bound is measured around acquire itself.
        refusal.get(5, TimeUnit.SECONDS);
        assertThat(elapsedNanos.get()).isLessThan(TimeUnit.MILLISECONDS.toNanos(1_500));
        assertThat(disconnected.get(2, TimeUnit.SECONDS)).isTrue();
        // Closing the client first can drop Lettuce's last callback, which would keep the
        // background permit from every later test in this JVM.
        var permits =
            (Semaphore)
                Objects.requireNonNull(
                    ReflectionTestUtils.getField(
                        CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                        "BACKGROUND_OPERATIONS"));
        int slots = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
        assertThat(permits.tryAcquire(slots, 5, TimeUnit.SECONDS))
            .as("the refused handshake returned its background permit")
            .isTrue();
        permits.release(slots);
      }
    }
  }

  @Test
  void exactOpaqueLeaseGrantIsScopedRenewableAndFailsClosedAfterExpiry() {
    try (RedisFixture redis = RedisFixture.open()) {
      var owner =
          new CanonicalGameplayRegionLeaseRedisOwner(
              redis.ownerClient(), RedisFixture.redisUri(PRINCIPAL, PASSWORD), redis.catalog());
      RuntimeIdentity firstIdentity = identity("instance-a");
      var firstSource = source(GAME_INSTANCE_ID_A);
      try {
        TransactionSynchronizationManager.initSynchronization();
        assertThatThrownBy(
                () -> owner.acquire(firstSource, 7L, Duration.ofSeconds(10), firstIdentity))
            .isInstanceOf(IllegalStateException.class);
      } finally {
        TransactionSynchronizationManager.clearSynchronization();
      }
      assertThat(
              redis
                  .admin()
                  .type(
                      ascii(
                          CanonicalGameplayRegionRedisKeys.lease(
                              TENANT_ID, GAME_INSTANCE_ID_A, OPERATIONAL_REGION_ID))))
          .isEqualTo("none");
      seedMeta(redis.admin(), firstSource);
      var firstGrant = owner.acquire(firstSource, 7L, Duration.ofSeconds(10), firstIdentity);
      byte[] firstKey = ascii(firstGrant.key());
      byte[] firstValue = redis.admin().get(firstKey);

      assertThat(redis.admin().type(firstKey)).isEqualTo("string");
      assertThat(new String(firstValue, StandardCharsets.US_ASCII))
          .matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
      assertThat(redis.admin().pttl(firstKey)).isPositive();
      owner.requireCurrent(firstGrant);
      owner.renew(firstGrant, Duration.ofSeconds(10));
      assertThat(redis.admin().get(firstKey)).containsExactly(firstValue);

      assertThatThrownBy(
              () -> owner.acquire(firstSource, 7L, Duration.ofSeconds(10), identity("instance-b")))
          .isInstanceOf(IllegalStateException.class);
      assertThat(redis.admin().get(firstKey)).containsExactly(firstValue);

      var secondGameSource = source(GAME_INSTANCE_ID_B);
      seedMeta(redis.admin(), secondGameSource);
      var secondGameGrant =
          owner.acquire(secondGameSource, 7L, Duration.ofSeconds(10), firstIdentity);
      assertThat(secondGameGrant.key()).isNotEqualTo(firstGrant.key());
      owner.requireCurrent(secondGameGrant);

      assertThat(redis.admin().pexpire(firstKey, 0L)).isTrue();
      assertThatThrownBy(() -> owner.requireCurrent(firstGrant))
          .isInstanceOf(IllegalStateException.class);
      var successor =
          owner.acquire(firstSource, 7L, Duration.ofSeconds(10), identity("instance-b"));
      assertThat(redis.admin().get(firstKey)).isNotEqualTo(firstValue);
      owner.requireCurrent(successor);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {-30, 30})
  void boundedAcquireAndRepeatedRenewalUseRedisTime(int applicationOffsetSeconds)
      throws InterruptedException {
    try (RedisFixture redis = RedisFixture.open()) {
      var owner =
          new CanonicalGameplayRegionLeaseRedisOwner(
              redis.ownerClient(), RedisFixture.redisUri(PRINCIPAL, PASSWORD), redis.catalog());
      var source = source(GAME_INSTANCE_ID_A);
      seedMeta(redis.admin(), source);
      byte[] leaseKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  TENANT_ID, GAME_INSTANCE_ID_A, OPERATIONAL_REGION_ID));
      Clock applicationClock =
          Clock.offset(Clock.systemUTC(), Duration.ofSeconds(applicationOffsetSeconds));
      long handoffMillis = 4_000;
      var boundedOwner =
          owner.forHandoffDeadline(applicationClock, applicationClock.millis() + handoffMillis);

      // Record the deadline argument (last ARGV) of each owner EVALSHA.
      var cutoffs = new java.util.concurrent.CopyOnWriteArrayList<Long>();
      var ownerTimes = new java.util.concurrent.CopyOnWriteArrayList<Long>();
      io.lettuce.core.event.command.CommandListener cutoffRecorder =
          new io.lettuce.core.event.command.CommandListener() {
            @Override
            public void commandSucceeded(
                io.lettuce.core.event.command.CommandSucceededEvent event) {
              if (event.getCommand().getType() == CommandType.TIME
                  && event.getCommand().getOutput().get() instanceof List<?> stamp
                  && stamp.size() == 2
                  && stamp.get(0) instanceof byte[] seconds
                  && stamp.get(1) instanceof byte[] micros) {
                ownerTimes.add(
                    Long.parseLong(new String(seconds, StandardCharsets.US_ASCII)) * 1_000L
                        + Long.parseLong(new String(micros, StandardCharsets.US_ASCII)) / 1_000L);
              }
            }

            @Override
            public void commandStarted(io.lettuce.core.event.command.CommandStartedEvent event) {
              if (event.getCommand().getType() != CommandType.EVALSHA) return;
              String arguments = event.getCommand().getArgs().toCommandString();
              String last = arguments.substring(arguments.lastIndexOf(' ') + 1);
              cutoffs.add(
                  last.matches("value<[0-9]+>")
                      ? Long.parseLong(last.substring("value<".length(), last.length() - 1))
                      : -1L);
            }
          };
      redis.ownerClient().addListener(cutoffRecorder);
      try {
        long redisBefore = redisTimeMillis(redis.admin());
        var grant = boundedOwner.acquire(source, 7L, Duration.ofSeconds(30), identity("bounded"));
        long remainingLeaseMillis = redis.admin().pttl(leaseKey);
        assertThat(remainingLeaseMillis).isPositive().isLessThanOrEqualTo(handoffMillis);
        // The requested lease is longer than the handoff, so the frozen expiry equals its cutoff.
        long acquireCutoff = cutoffs.get(cutoffs.size() - 1);
        // Millisecond truncation of TIME and the remaining budget can shift it by a few ms.
        assertThat(acquireCutoff).isBetween(redisBefore + 1, redisBefore + handoffMillis + 5);
        assertThat(redis.admin().pexpiretime(leaseKey)).isEqualTo(acquireCutoff);
        byte[] token = redis.admin().get(leaseKey);
        assertThat(token).isNotNull();

        boundedOwner.requireCurrent(grant);
        int beforeRenewals = cutoffs.size();
        boundedOwner.renew(grant, Duration.ofSeconds(30));
        assertThat(redis.admin().pttl(leaseKey)).isGreaterThan(handoffMillis);
        boundedOwner.renew(grant, Duration.ofSeconds(60));
        assertThat(redis.admin().pttl(leaseKey)).isGreaterThan(30_000);
        assertThat(redis.admin().get(leaseKey)).containsExactly(token);
        // Each projection stays inside the original operation window. Sampling latency
        // can make an individual projection shorter than a later one on the same budget.
        assertThat(cutoffs.subList(beforeRenewals, cutoffs.size()))
            .hasSize(2)
            .allSatisfy(cutoff ->
                assertThat(cutoff).isBetween(redisBefore + 1, redisBefore + handoffMillis + 5));

        // A separate renewal gets a fresh enclosing budget. The captured command cutoff then
        // distinguishes its much shorter freshness limit independently of the previous reads.
        var freshnessClock = Clock.fixed(applicationClock.instant(), applicationClock.getZone());
        long freshnessMillis = 2_000;
        var freshnessElapsedNanos = new java.util.concurrent.atomic.AtomicLong();
        io.grpc.Deadline.Ticker freshnessTicker =
            new io.grpc.Deadline.Ticker() {
              @Override
              public long nanoTime() {
                return freshnessElapsedNanos.get();
              }
            };
        java.util.function.Supplier<OperationDeadline> operation =
            () ->
                java.util.Objects.requireNonNull(
                    org.springframework.test.util.ReflectionTestUtils
                        .<OperationDeadline>invokeMethod(
                            OperationDeadline.class, "testing", freshnessTicker));
        var renewalBudget =
            operation.get().withWallLimit(freshnessClock, freshnessClock.millis() + handoffMillis);
        var freshnessOwner = owner.forHandoffDeadline(freshnessClock, renewalBudget);
        var transferFreshness =
            operation
                .get()
                .withElapsedLimit(Duration.ofMillis(freshnessMillis))
                .withWallLimit(
                    freshnessClock, freshnessClock.instant().plusMillis(freshnessMillis));
        // Spend half of the freshness window without relying on CI scheduling.
        freshnessElapsedNanos.set(TimeUnit.MILLISECONDS.toNanos(freshnessMillis / 2));
        long remainingAtSample = TimeUnit.NANOSECONDS.toMillis(transferFreshness.remainingNanos());
        assertThat(remainingAtSample).isEqualTo(freshnessMillis / 2);
        assertThat(TimeUnit.NANOSECONDS.toMillis(renewalBudget.remainingNanos()))
            .isGreaterThan(remainingAtSample + 1_000);
        int precedingSamples = ownerTimes.size();
        freshnessOwner.renew(grant, Duration.ofSeconds(75), freshnessClock, transferFreshness);
        assertThat(ownerTimes).hasSize(precedingSamples + 1);
        long sampledRedisTime = ownerTimes.getLast();
        assertThat(cutoffs.getLast())
            .isBetween(
                sampledRedisTime + remainingAtSample - 2, sampledRedisTime + remainingAtSample);
        assertThat(redis.admin().pttl(leaseKey)).isGreaterThan(60_000);

        // Freshness now outlives the operation. The Redis projection must use the other bound.
        long shortHandoffMillis = 2_000;
        freshnessElapsedNanos.set(0L);
        var shortHandoff =
            operation
                .get()
                .withWallLimit(
                    freshnessClock, freshnessClock.instant().plusMillis(shortHandoffMillis));
        freshnessElapsedNanos.set(TimeUnit.MILLISECONDS.toNanos(shortHandoffMillis / 4));
        long remainingHandoffMillis = TimeUnit.NANOSECONDS.toMillis(shortHandoff.remainingNanos());
        assertThat(remainingHandoffMillis).isEqualTo(3 * shortHandoffMillis / 4);
        var longerFreshness =
            operation.get().withWallLimit(freshnessClock, freshnessClock.millis() + handoffMillis);
        assertThat(longerFreshness.remainingNanos())
            .isGreaterThan(shortHandoff.remainingNanos() + TimeUnit.SECONDS.toNanos(1));
        precedingSamples = ownerTimes.size();
        owner
            .forHandoffDeadline(freshnessClock, shortHandoff)
            .renew(grant, Duration.ofSeconds(90), freshnessClock, longerFreshness);
        assertThat(ownerTimes).hasSize(precedingSamples + 1);
        sampledRedisTime = ownerTimes.getLast();
        assertThat(cutoffs.getLast())
            .isBetween(
                sampledRedisTime + remainingHandoffMillis - 2,
                sampledRedisTime + remainingHandoffMillis);
        assertThat(redis.admin().pttl(leaseKey)).isGreaterThan(75_000);
      } finally {
        redis.ownerClient().removeListener(cutoffRecorder);
      }
    }
  }

  private static long redisTimeMillis(RedisCommands<byte[], byte[]> admin) {
    var time = admin.time();
    return Long.parseLong(new String(time.get(0), StandardCharsets.US_ASCII)) * 1000L
        + Long.parseLong(new String(time.get(1), StandardCharsets.US_ASCII)) / 1000L;
  }

  @Test
  void redisRefusesLateRenewalWithoutChangingTheLiveLease() throws IOException {
    try (RedisFixture redis = RedisFixture.open();
        var connection = redis.ownerClient().connect(ByteArrayCodec.INSTANCE);
        var input =
            getClass()
                .getClassLoader()
                .getResourceAsStream(
                    CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_PATH)) {
      var source = source(GAME_INSTANCE_ID_A);
      seedMeta(redis.admin(), source);
      var owner =
          new CanonicalGameplayRegionLeaseRedisOwner(
              redis.ownerClient(), RedisFixture.redisUri(PRINCIPAL, PASSWORD), redis.catalog());
      var grant = owner.acquire(source, 7L, Duration.ofSeconds(30), identity("late-renewal"));
      byte[] leaseKey = ascii(grant.key());
      byte[] token = redis.admin().get(leaseKey);
      long expiry = redis.admin().pexpiretime(leaseKey);
      assertThat(token).isNotNull();
      assertThat(redis.admin().pttl(leaseKey)).isPositive();

      var commands = connection.sync();
      String sha = commands.scriptLoad(input.readAllBytes());
      byte[][] keys = {
        leaseKey,
        ascii(
            CanonicalGameplayRegionRedisKeys.meta(
                source.tenantId(), source.gameInstanceId(), source.regionId()))
      };
      // A deadline at the start of the Unix epoch is already elapsed in Redis time.
      byte[][] args = {ascii("gs_region_lease/v2"), token, ascii("7"), ascii("60000"), ascii("1")};
      Long result = commands.evalsha(sha, io.lettuce.core.ScriptOutputType.INTEGER, keys, args);

      assertThat(result).isZero();
      assertThat(redis.admin().get(leaseKey)).containsExactly(token);
      assertThat(redis.admin().pexpiretime(leaseKey)).isEqualTo(expiry);
      assertThat(redis.admin().pttl(leaseKey)).isPositive();
    }
  }

  @ParameterizedTest
  @CsvSource({"1,false", "0,false", "-1,false", "none,true"})
  @SuppressWarnings("unchecked")
  void aRenewalReplyJustBeforeTheDeadlineIsStillAnAnswer(String reply, boolean unconfirmed) {
    try (RedisFixture redis = RedisFixture.open()) {
      var source = source(GAME_INSTANCE_ID_A);
      seedMeta(redis.admin(), source);
      var elapsedNanos = new AtomicLong();
      var client = mock(RedisClient.class, delegatesTo(redis.ownerClient()));
      doAnswer(call ->
              redis
                  .ownerClient()
                  .connectAsync(ByteArrayCodec.INSTANCE, call.<RedisURI>getArgument(1))
                  .thenApply(connection -> {
                    var commands =
                        (RedisAsyncCommands<byte[], byte[]>)
                            mock(RedisAsyncCommands.class, delegatesTo(connection.async()));
                    doAnswer(
                            sent -> {
                              var answer = (RedisFuture<Long>) mock(RedisFuture.class);
                              when(answer.get(anyLong(), any()))
                                  .thenAnswer(wait -> {
                                    // The reply is here, and the deadline passes before it is
                                    // checked.
                                    elapsedNanos.set(Duration.ofMinutes(1).toNanos());
                                    if (unconfirmed)
                                      throw new java.util.concurrent.TimeoutException();
                                    return Long.valueOf(reply);
                                  });
                              return answer;
                            })
                        .when(commands)
                        .<Long>evalsha(any(), any(), any(byte[][].class), any(byte[][].class));
                    var observed =
                        (StatefulRedisConnection<byte[], byte[]>)
                            mock(StatefulRedisConnection.class, delegatesTo(connection));
                    doReturn(commands).when(observed).async();
                    return observed;
                  }))
          .when(client)
          .connectAsync(eq(ByteArrayCodec.INSTANCE), any(RedisURI.class));
      var uri = RedisFixture.redisUri(PRINCIPAL, PASSWORD);
      var grant =
          new CanonicalGameplayRegionLeaseRedisOwner(redis.ownerClient(), uri, redis.catalog())
              .acquire(source, 7L, Duration.ofSeconds(30), identity("late-reply"));
      OperationDeadline deadline =
          Objects.requireNonNull(
              ReflectionTestUtils.invokeMethod(
                  OperationDeadline.class,
                  "testing",
                  new io.grpc.Deadline.Ticker() {
                    @Override
                    public long nanoTime() {
                      return elapsedNanos.get();
                    }
                  }));
      var owner =
          new CanonicalGameplayRegionLeaseRedisOwner(client, uri, redis.catalog())
              .forHandoffDeadline(
                  Clock.systemUTC(), deadline.withElapsedLimit(Duration.ofSeconds(10)));

      assertThatThrownBy(() -> owner.renew(grant, Duration.ofSeconds(30)))
          .isInstanceOf(IllegalStateException.class);

      assertThat(elapsedNanos).hasPositiveValue();
      Awaitility.await()
          .atMost(5, TimeUnit.SECONDS)
          .untilAsserted(
              () -> assertThat(ReflectionTestUtils.getField(grant, "renewing")).isEqualTo(0));
      // Without an answer the lease may have been extended, so it can never be handed on.
      assertThat(ReflectionTestUtils.getField(grant, "renewalUnconfirmed")).isEqualTo(unconfirmed);
    }
  }

  @Test
  void acceptsTickZeroAndRejectsExpiringTimelineMetadata() {
    try (RedisFixture redis = RedisFixture.open()) {
      var owner =
          new CanonicalGameplayRegionLeaseRedisOwner(
              redis.ownerClient(), RedisFixture.redisUri(PRINCIPAL, PASSWORD), redis.catalog());
      var source = source(GAME_INSTANCE_ID_A);
      String metaKey =
          CanonicalGameplayRegionRedisKeys.meta(
              source.tenantId(), source.gameInstanceId(), source.regionId());
      seedMeta(redis.admin(), source);
      redis
          .admin()
          .hset(
              ascii(metaKey),
              java.util.Map.of(
                  ascii("current_tick_id"), ascii("0"),
                  ascii("current_tick_state"), ascii("STAGED")));

      var grant = owner.acquire(source, 7L, Duration.ofSeconds(10), identity("tick-zero"));
      owner.requireCurrent(grant);
      owner.renew(grant, Duration.ofSeconds(10));

      assertThat(redis.admin().pexpire(ascii(metaKey), 60_000L)).isTrue();
      assertThatThrownBy(() -> owner.requireCurrent(grant))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> owner.renew(grant, Duration.ofSeconds(10)))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(
              () -> owner.acquire(source, 7L, Duration.ofSeconds(10), identity("after-meta-ttl")))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void missingCurrentTickIdMakesLeaseAcquireReadAndRenewStaleWithoutChangingLeaseOrMeta() {
    try (RedisFixture redis = RedisFixture.open()) {
      var owner =
          new CanonicalGameplayRegionLeaseRedisOwner(
              redis.ownerClient(), RedisFixture.redisUri(PRINCIPAL, PASSWORD), redis.catalog());
      var source = source(GAME_INSTANCE_ID_A);
      seedMeta(redis.admin(), source);
      var grant = owner.acquire(source, 7L, Duration.ofSeconds(30), identity("missing-tick-id"));
      byte[] leaseKey = ascii(grant.key());
      byte[] metaKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.meta(
                  source.tenantId(), source.gameInstanceId(), source.regionId()));
      byte[] leaseValue = redis.admin().get(leaseKey);
      assertThat(redis.admin().hdel(metaKey, ascii("current_tick_id"))).isEqualTo(1L);
      long ttlBeforeRejectedRenewal = redis.admin().pttl(leaseKey);

      assertThatThrownBy(() ->
              owner.acquire(source, 7L, Duration.ofMinutes(2), identity("after-missing-tick-id")))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Canonical Game Session region lease is unavailable")
          .satisfies(failure -> assertThat(failure.getCause()).isNull());
      assertThatThrownBy(() -> owner.requireCurrent(grant))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Canonical Game Session region lease is unavailable")
          .satisfies(failure -> assertThat(failure.getCause()).isNull());
      assertThatThrownBy(() -> owner.renew(grant, Duration.ofMinutes(2)))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Canonical Game Session region lease is unavailable")
          .satisfies(failure -> assertThat(failure.getCause()).isNull());

      assertThat(redis.admin().hget(metaKey, ascii("current_tick_id"))).isNull();
      assertThat(redis.admin().hget(metaKey, ascii("region_epoch"))).containsExactly(ascii("7"));
      assertThat(redis.admin().hget(metaKey, ascii("current_tick_state")))
          .containsExactly(ascii("APPLIED"));
      assertThat(redis.admin().get(leaseKey)).containsExactly(leaseValue);
      assertThat(redis.admin().pttl(leaseKey))
          .isPositive()
          .isLessThanOrEqualTo(ttlBeforeRejectedRenewal);
    }
  }

  private static final UUID TENANT_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final UUID GAME_INSTANCE_ID_A =
      UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID GAME_INSTANCE_ID_B =
      UUID.fromString("33333333-3333-4333-8333-333333333333");
  private static final UUID CANONICAL_REGION_ID =
      UUID.fromString("44444444-4444-4444-8444-444444444444");
  private static final UUID OPERATIONAL_REGION_ID =
      UUID.fromString("55555555-5555-4555-8555-555555555555");

  private static RuntimeIdentity identity(String instanceId) {
    return new RuntimeIdentity(
        "game-session-service",
        instanceId,
        "localhost",
        Instant.parse("2026-10-26T00:00:00Z"),
        "test",
        "test-sha",
        "test-image");
  }

  private static CanonicalGameplayRegionRuntimeStatusRepository.Source source(UUID gameInstanceId) {
    var request =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
            UUID.fromString("66666666-6666-4666-8666-666666666666"),
            "firemud",
            TENANT_ID,
            "test-world",
            gameInstanceId,
            UUID.fromString("77777777-7777-4777-8777-777777777777"),
            "SHARED",
            true,
            "control-plane-request",
            UUID.fromString("88888888-8888-4888-8888-888888888888"),
            "sha256:" + "1".repeat(64),
            "sha256:" + "2".repeat(64),
            "sha256:" + "3".repeat(64));
    return new CanonicalGameplayRegionRuntimeStatusRepository.Source(
        TENANT_ID,
        gameInstanceId,
        CANONICAL_REGION_ID,
        OPERATIONAL_REGION_ID,
        9L,
        12L,
        request,
        UUID.fromString("99999999-9999-4999-8999-999999999999"),
        "a".repeat(64),
        "sha256:" + "b".repeat(64));
  }

  @Test
  void exactMovementMarkerSurvivesCommitAndOnlyLiveSuccessorCanClear() {
    try (RedisFixture redis = RedisFixture.open()) {
      var owner =
          new CanonicalGameplayRegionLeaseRedisOwner(
              redis.ownerClient(), RedisFixture.redisUri(PRINCIPAL, PASSWORD), redis.catalog());
      var source = source(GAME_INSTANCE_ID_A);
      seedMeta(redis.admin(), source);
      UUID initialization = UUID.randomUUID();
      String preparationDigest = "c".repeat(64);
      byte[] meta =
          ascii(
              CanonicalGameplayRegionRedisKeys.meta(
                  source.tenantId(), source.gameInstanceId(), source.regionId()));
      byte[] pending =
          ascii(
              CanonicalGameplayRegionRedisKeys.pendingMovement(
                  source.tenantId(), source.gameInstanceId(), source.regionId()));
      redis
          .admin()
          .hset(meta, ascii("first_timeline_operation_id"), ascii(initialization.toString()));
      redis.admin().hset(meta, ascii("first_timeline_source_digest"), ascii(preparationDigest));
      var first = owner.acquire(source, 7L, Duration.ofMinutes(1), identity("movement-first"));
      Clock clock = Clock.systemUTC();
      var bounded = owner.forHandoffDeadline(clock, clock.millis() + 30_000L);
      var status = movementStatus(source, first, 11L, -1L, null);
      var empty =
          new CanonicalMovementBatchRepository.Snapshot(
              movementOwner(status), -1L, null, null, null);
      assertThat(
              bounded.readMovementPending(first, status, initialization, preparationDigest, empty))
          .isEqualTo(CanonicalGameplayRegionLeaseRedisOwner.PendingObservation.ABSENT);
      var batch =
          new CanonicalMovementBatchRepository.Batch(
              UUID.randomUUID(),
              0L,
              11L,
              first.tokenCorrelation(),
              UUID.randomUUID(),
              "sha256:" + "d".repeat(64),
              new CanonicalMovementBatchRepository.CommandRef(
                  1L, UUID.randomUUID(), "e".repeat(64)),
              CanonicalMovementBatchRepository.State.PREPARED,
              false);
      var prepared =
          new CanonicalMovementBatchRepository.Snapshot(
              movementOwner(status), -1L, null, batch, null);
      assertThat(
              bounded.stageMovementPending(
                  first, status, initialization, preparationDigest, prepared))
          .isEqualTo(CanonicalGameplayRegionLeaseRedisOwner.PendingObservation.STAGED);
      assertThat(redis.admin().hlen(pending)).isEqualTo(9L);
      assertThat(redis.admin().pttl(pending)).isEqualTo(-1L);
      assertThat(redis.admin().hget(pending, ascii("effect_id")))
          .containsExactly(ascii(batch.effectId().toString()));
      assertThat(
              bounded.stageMovementPending(
                  first, status, initialization, preparationDigest, prepared))
          .isEqualTo(CanonicalGameplayRegionLeaseRedisOwner.PendingObservation.STAGED);
      assertThatThrownBy(() ->
              bounded.readMovementPending(first, status, initialization, preparationDigest, empty))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() ->
              bounded.cleanupCommittedMovement(
                  first, status, initialization, preparationDigest, prepared))
          .isInstanceOf(IllegalStateException.class);

      // Replacing the private lease forbids all old-grant operations; pending identity stays
      // original.
      redis.admin().pexpire(ascii(first.key()), 0L);
      var successor = owner.acquire(source, 7L, Duration.ofMinutes(1), identity("movement-next"));
      var nextStatus = movementStatus(source, successor, 12L, 0L, batch.batchId());
      var committed =
          new CanonicalMovementBatchRepository.Batch(
              batch.batchId(),
              batch.tickId(),
              batch.originalFence(),
              batch.originalTokenCorrelation(),
              batch.effectId(),
              batch.requestDigest(),
              batch.command(),
              CanonicalMovementBatchRepository.State.COMMITTED,
              false);
      var committedSnapshot =
          new CanonicalMovementBatchRepository.Snapshot(
              movementOwner(nextStatus), 0L, batch.batchId(), committed, committed);
      assertThatThrownBy(() ->
              bounded.cleanupCommittedMovement(
                  first,
                  movementStatus(source, first, 11L, 0L, batch.batchId()),
                  initialization,
                  preparationDigest,
                  new CanonicalMovementBatchRepository.Snapshot(
                      movementOwner(movementStatus(source, first, 11L, 0L, batch.batchId())),
                      0L,
                      batch.batchId(),
                      committed,
                      committed)))
          .isInstanceOf(IllegalStateException.class);
      assertThat(
              bounded.readMovementPending(
                  successor, nextStatus, initialization, preparationDigest, committedSnapshot))
          .isEqualTo(CanonicalGameplayRegionLeaseRedisOwner.PendingObservation.STAGED);
      redis.admin().hset(pending, ascii("request_digest"), ascii("sha256:" + "f".repeat(64)));
      assertThatThrownBy(() ->
              bounded.cleanupCommittedMovement(
                  successor, nextStatus, initialization, preparationDigest, committedSnapshot))
          .isInstanceOf(IllegalStateException.class);
      redis.admin().hset(pending, ascii("request_digest"), ascii(batch.requestDigest()));
      assertThat(
              bounded.cleanupCommittedMovement(
                  successor, nextStatus, initialization, preparationDigest, committedSnapshot))
          .isEqualTo(CanonicalGameplayRegionLeaseRedisOwner.PendingObservation.APPLIED);
      assertThat(redis.admin().type(pending)).isEqualTo("none");
      assertThat(redis.admin().hget(meta, ascii("current_tick_state")))
          .containsExactly(ascii("APPLIED"));
      byte[] terminal = redis.admin().hget(meta, ascii("current_tick_terminal_at_ms"));
      assertThat(terminal).isNotEmpty();
      assertThat(
              bounded.cleanupCommittedMovement(
                  successor, nextStatus, initialization, preparationDigest, committedSnapshot))
          .isEqualTo(CanonicalGameplayRegionLeaseRedisOwner.PendingObservation.APPLIED);
      assertThat(redis.admin().hget(meta, ascii("current_tick_terminal_at_ms")))
          .containsExactly(terminal);
      var cleared =
          new CanonicalMovementBatchRepository.Batch(
              committed.batchId(),
              committed.tickId(),
              committed.originalFence(),
              committed.originalTokenCorrelation(),
              committed.effectId(),
              committed.requestDigest(),
              committed.command(),
              committed.state(),
              true);
      assertThat(
              bounded.readMovementPending(
                  successor,
                  nextStatus,
                  initialization,
                  preparationDigest,
                  new CanonicalMovementBatchRepository.Snapshot(
                      movementOwner(nextStatus), 0L, batch.batchId(), null, cleared)))
          .isEqualTo(CanonicalGameplayRegionLeaseRedisOwner.PendingObservation.ABSENT);
      redis
          .admin()
          .hset(meta, ascii("current_tick_request_digest"), ascii("sha256:" + "f".repeat(64)));
      assertThatThrownBy(() ->
              bounded.readMovementPending(
                  successor,
                  nextStatus,
                  initialization,
                  preparationDigest,
                  new CanonicalMovementBatchRepository.Snapshot(
                      movementOwner(nextStatus), 0L, batch.batchId(), null, cleared)))
          .isInstanceOf(IllegalStateException.class);
      redis.admin().hset(meta, ascii("current_tick_request_digest"), ascii(batch.requestDigest()));
      redis.admin().hdel(meta, ascii("current_tick_effect_id"));
      assertThatThrownBy(() ->
              bounded.readMovementPending(
                  successor, nextStatus, initialization, preparationDigest, committedSnapshot))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  private static CanonicalMovementBatchRepository.Owner movementOwner(
      CanonicalGameplayRegionRuntimeStatus status) {
    return new CanonicalMovementBatchRepository.Owner(
        status.tenantId(),
        status.gameInstanceId(),
        status.regionId(),
        status.regionEpoch(),
        status.executorFence().longValueExact(),
        status.leaseTokenCorrelation(),
        status.ownerService(),
        status.ownerInstanceId());
  }

  private static CanonicalGameplayRegionRuntimeStatus movementStatus(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant,
      long fence,
      long tick,
      UUID batch) {
    return new CanonicalGameplayRegionRuntimeStatus(
        source.tenantId(),
        source.gameInstanceId(),
        source.canonicalRegionId(),
        source.regionId(),
        CanonicalGameplayRegionRedisKeys.tenantRegionTag(
            source.tenantId(), source.gameInstanceId(), source.regionId()),
        source.lifecycleEpoch(),
        source.lifecycleRowVersion(),
        source.lifecycleRequest(),
        source.captureId(),
        source.graphSha256(),
        source.preparationInputDigest(),
        7L,
        BigInteger.valueOf(fence),
        grant.tokenCorrelation(),
        grant.ownerService(),
        grant.ownerInstanceId(),
        false,
        batch == null ? null : batch.toString(),
        tick,
        Instant.now());
  }

  private static byte[] ascii(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }

  private static void seedMeta(
      RedisCommands<byte[], byte[]> admin,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source) {
    admin.hset(
        ascii(
            CanonicalGameplayRegionRedisKeys.meta(
                source.tenantId(), source.gameInstanceId(), source.regionId())),
        java.util.Map.of(
            ascii("region_epoch"), ascii("7"),
            ascii("current_tick_id"), ascii("-1"),
            ascii("current_tick_state"), ascii("APPLIED")));
  }

  private static final class RedisFixture implements AutoCloseable {
    private final RedisClient administrator;
    private final RedisClient ownerClient;
    private final StatefulRedisConnection<byte[], byte[]> adminConnection;
    private final RedisCommands<byte[], byte[]> admin;
    private final RedisScriptCatalog catalog;

    private RedisFixture(
        RedisClient administrator,
        RedisClient ownerClient,
        StatefulRedisConnection<byte[], byte[]> adminConnection,
        RedisCommands<byte[], byte[]> admin,
        RedisScriptCatalog catalog) {
      this.administrator = administrator;
      this.ownerClient = ownerClient;
      this.adminConnection = adminConnection;
      this.admin = admin;
      this.catalog = catalog;
    }

    static RedisFixture open() {
      RedisClient administrator = createClient(null, null);
      StatefulRedisConnection<byte[], byte[]> adminConnection =
          administrator.connect(ByteArrayCodec.INSTANCE);
      RedisCommands<byte[], byte[]> admin = adminConnection.sync();
      admin.flushdb();
      admin.aclSetuser(
          PRINCIPAL,
          new AclSetuserArgs()
              .reset()
              .on()
              .addPassword(PASSWORD)
              .keyPattern("tick-executor-lease:*")
              .keyPattern("tick:*")
              .addCommand(CommandType.HELLO)
              .addCommand(CommandType.PING)
              .addCommand(CommandType.CLIENT, CommandKeyword.SETINFO)
              .addCommand(CommandType.ACL, CommandKeyword.WHOAMI)
              .addCommand(CommandType.SCRIPT, CommandKeyword.LOAD)
              .addCommand(CommandType.EVALSHA)
              .addCommand(CommandType.TYPE)
              .addCommand(CommandType.HGET)
              .addCommand(CommandType.HSET)
              .addCommand(CommandType.HLEN)
              .addCommand(CommandType.HDEL)
              .addCommand(CommandType.DEL)
              .addCommand(CommandType.PTTL)
              .addCommand(CommandType.GET)
              .addCommand(CommandType.SET)
              .addCommand(CommandType.TIME)
              .addCommand(CommandType.PEXPIRE));
      RedisClient ownerClient = createClient(PRINCIPAL, PASSWORD);
      RedisScriptCatalog catalog =
          RedisScriptCatalog.fromContributions(
              java.util.List.of(new CanonicalGameplayRegionLeaseRedisScriptContribution()));
      return new RedisFixture(administrator, ownerClient, adminConnection, admin, catalog);
    }

    private static RedisClient createClient(String username, String password) {
      RedisClient client = PinnedRedisClient.create(redisUri(username, password));
      client.setOptions(ClientOptions.builder().autoReconnect(false).build());
      return client;
    }

    private static RedisURI redisUri(String username, String password) {
      RedisURI.Builder builder =
          RedisURI.Builder.redis(REDIS.getHost(), REDIS.getMappedPort(PORT))
              .withTimeout(Duration.ofSeconds(3));
      if (username != null) builder.withAuthentication(username, password);
      return builder.build();
    }

    private RedisClient ownerClient() {
      return ownerClient;
    }

    private RedisCommands<byte[], byte[]> admin() {
      return admin;
    }

    private RedisScriptCatalog catalog() {
      return catalog;
    }

    @Override
    public void close() {
      adminConnection.close();
      ownerClient.shutdown(Duration.ZERO, Duration.ofSeconds(2));
      administrator.shutdown(Duration.ZERO, Duration.ofSeconds(2));
    }
  }
}
