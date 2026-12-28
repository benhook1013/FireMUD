package net.firedevops.firemud.accountservice.service.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.IntegerOutput;
import io.lettuce.core.protocol.CommandArgs;
import io.lettuce.core.protocol.CommandKeyword;
import io.lettuce.core.protocol.CommandType;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.accountservice.config.AccountCredentialAbuseConfiguration;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Buckets;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.CredentialSourceContext;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Outcome;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Transport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Unrun physical definitions for a run-owned dedicated cache only. Fixture limits/ACLs are
 * explicit, synthetic inputs, never deployed settings. These tests do not qualify public receiving
 * or RSS from used_memory; the isolated container has a separate hard memory limit.
 */
@Testcontainers(disabledWithoutDocker = true)
@org.junit.jupiter.api.Timeout(60)
@SuppressWarnings("resource")
class AccountCredentialAbuseRedisIntegrationTest {
  private static final String PRINCIPAL = "account_cache_app";
  private static final String ADMIN_PASSWORD = UUID.randomUUID().toString();
  private static final String APPLICATION_PASSWORD = UUID.randomUUID().toString();
  private static final long PROCESS_BYTES = 256L * 1024 * 1024;
  private static final long POLICY_BYTES = 64L * 1024 * 1024;
  @Container static final GenericContainer<?> redis = container(false);
  private static RedisClient admin;
  private static RedisClient application;

  @BeforeAll
  static void prepareOwnedFixture() {
    assertAuthenticationRequired(redis);
    admin = client(redis, false);
    try (var connection = admin.connect(ByteArrayCodec.INSTANCE)) {
      assertThat(connection.sync().info("server"))
          .contains(AccountCredentialAbuseCacheFixture.QUALIFIED_REDIS_VERSION_LINE);
      configurePrincipal(connection, true);
    }
    application = client(redis, true);
    assertThat(redis.getContainerInfo().getHostConfig().getMemory()).isEqualTo(PROCESS_BYTES);
  }

  @BeforeEach
  void resetOnlyOwnedDisposableDatabase() {
    try (var connection = admin.connect(ByteArrayCodec.INSTANCE)) {
      connection.sync().flushdb();
      configurePrincipal(connection, true);
    }
  }

  @AfterAll
  static void closeClients() {
    if (application != null) application.shutdown();
    if (admin != null) admin.shutdown();
  }

  @Test
  void sharedPlayerSubjectCeilingReservesNewOperatorAdmissionUntilTotalCapacity()
      throws InterruptedException {
    // Small proportional limits let real scripts exhaust both ceilings in a few operations.
    // Use the same memory and bucket envelopes for all policies, as in playable-dev.
    var player = reservePolicy("players", 8);
    var shared = reservePolicy("shared-entry", 8);
    var operator = reservePolicy("operator", 10);
    try (var key = key();
        var connection = application.connect(ByteArrayCodec.INSTANCE);
        var inspector = admin.connect(ByteArrayCodec.INSTANCE)) {
      Instant sample = freshWindowSample(inspector, player);
      var publicPlayers = atSample(player, key, connection, sample);
      var sharedPlayers = atSample(shared, key, connection, sample);
      var operators = atSample(operator, key, connection, sample);

      assertThat(failOnce(publicPlayers, source("192.0.2.1"), "first@example.test"))
          .isEqualTo(Outcome.FAILURE_RECORDED);
      assertThat(failOnce(sharedPlayers, source("0.0.0.0"), "shared@example.test"))
          .isEqualTo(Outcome.FAILURE_RECORDED);
      assertThat(failOnce(publicPlayers, source("192.0.2.2"), "second@example.test"))
          .isEqualTo(Outcome.FAILURE_RECORDED);
      assertThat(inspector.sync().dbsize()).isEqualTo(8);
      assertEnvelope(inspector, player);

      assertThat(publicPlayers.admit(source("192.0.2.3"), "fresh@example.test").outcome())
          .isEqualTo(Outcome.UNAVAILABLE);
      assertThat(sharedPlayers.admit(source("0.0.0.0"), "fresh@example.test").outcome())
          .isEqualTo(Outcome.UNAVAILABLE);

      // A fresh operator reaches the credential-verification boundary, with no
      // previously retained operator keys. Admission alone is not password proof.
      assertThat(operators.admit(source("198.51.100.1"), "owner@example.test").outcome())
          .isEqualTo(Outcome.ADMITTED);
      assertThat(inspector.sync().dbsize()).isEqualTo(9);

      // The operator itself remains bounded by the original total ceiling.
      assertThat(failOnce(operators, source("198.51.100.2"), "wrong@example.test"))
          .isEqualTo(Outcome.UNAVAILABLE);
      assertThat(inspector.sync().dbsize()).isEqualTo(10);
      assertThat(operators.admit(source("198.51.100.3"), "new-owner@example.test").outcome())
          .isEqualTo(Outcome.UNAVAILABLE);
      assertEnvelope(inspector, operator);
      assertProbeStayedCurrent(sample, inspector, operator);
    }
  }

  private static AccountCredentialAbusePolicy reservePolicy(String scope, long maximumSubjects) {
    var template = policy(4_096);
    return new AccountCredentialAbusePolicy(
        scope,
        template.validFrom(),
        template.validUntil(),
        template.window(),
        template.timeToLive(),
        template.maximumLiveWindows(),
        maximumSubjects,
        template.maximumMemoryBytes(),
        template.maximumBucketMemoryBytes(),
        template.maximumAdmissionsPerWindow(),
        template.maximumCounter(),
        template.decisionTimeout(),
        template.maximumSignalSkew(),
        template.maximumRetry(),
        template.unavailableRetry(),
        template.rules());
  }

  @Test
  void boundsActualKeysAfterPressureCounterLossAndFullReset() throws InterruptedException {
    var policy = policy(4_096);
    try (var key = key();
        var connection = application.connect(ByteArrayCodec.INSTANCE);
        var inspector = admin.connect(ByteArrayCodec.INSTANCE)) {
      boolean completedPressureLoss = false;
      for (int phase = 0; phase < 2 && !completedPressureLoss; phase++) {
        if (phase > 0) inspector.sync().flushdb();
        completedPressureLoss = provePressureLossInOneWindow(policy, key, connection, inspector);
      }
      assertThat(completedPressureLoss)
          .as("pressure-loss proof stayed in its Redis window")
          .isTrue();
      inspector.sync().flushdb();
      assertThat(
              inActiveWindow(policy, key, connection, inspector)
                  .admit(source("192.0.2.1"), "fresh@example.test")
                  .outcome())
          .isEqualTo(Outcome.ADMITTED);
      assertEnvelope(inspector, policy);
    }
  }

  private static boolean provePressureLossInOneWindow(
      AccountCredentialAbusePolicy policy,
      AccountCredentialAbuseSubjectKeys.DigestKey key,
      StatefulRedisConnection<byte[], byte[]> connection,
      StatefulRedisConnection<byte[], byte[]> inspector)
      throws InterruptedException {
    Instant seedSample = freshWindowSample(inspector, policy);
    long windowMillis = policy.window().toMillis();
    long window = Math.floorDiv(seedSample.toEpochMilli(), windowMillis);
    var seedSource = source("192.0.2.1");
    String seedCandidate = "seed@example.test";
    assertThat(failOnce(atSample(policy, key, connection, seedSample), seedSource, seedCandidate))
        .isEqualTo(Outcome.FAILURE_RECORDED);
    var seedSubjects =
        inspector.sync().keys(AccountCredentialAbuseSubjectKeys.PREFIX + "subject:*");
    assertThat(seedSubjects).hasSize(2);
    String pressurePattern = AccountCredentialAbuseSubjectKeys.PREFIX + "pressure:*";
    for (int i = 0; i < 48; i++) {
      Instant sample = redisNow(inspector);
      if (Math.floorDiv(sample.toEpochMilli(), windowMillis) != window) return false;
      if (i == 24) {
        assertThat(inspector.sync().dbsize()).isEqualTo(policy.maximumActiveSubjects());
        var pressure = inspector.sync().keys(pressurePattern);
        assertThat(pressure).hasSize(1);
        assertThat(inspector.sync().del(pressure.toArray(byte[][]::new))).isEqualTo(1);
        assertThat(inspector.sync().keys(pressurePattern)).isEmpty();
        assertThat(inspector.sync().exists(seedSubjects.toArray(byte[][]::new))).isEqualTo(2);
        Instant retrySample = redisNow(inspector);
        if (Math.floorDiv(retrySample.toEpochMilli(), windowMillis) != window) return false;
        var retainedAdmission =
            atSample(policy, key, connection, retrySample).admit(seedSource, seedCandidate);
        if (!replicaProbeIsCurrent(retrySample, inspector, policy)) return false;
        assertThat(retainedAdmission.outcome()).isEqualTo(Outcome.ADMITTED);
        assertThat(inspector.sync().keys(pressurePattern)).hasSize(1);
        assertThat(inspector.sync().dbsize()).isEqualTo(policy.maximumActiveSubjects());
        sample = redisNow(inspector);
        if (Math.floorDiv(sample.toEpochMilli(), windowMillis) != window) return false;
      }
      var service = atSample(policy, key, connection, sample);
      if (i < 24) {
        var outcome =
            failOnce(service, source("192.0.2." + (i + 1)), "candidate" + i + "@example.test");
        if (!replicaProbeIsCurrent(sample, inspector, policy)) return false;
        // First new candidate reuses the seed's source (four keys); the next two each
        // need both source and candidate (six and eight keys).
        assertThat(outcome).isEqualTo(i < 3 ? Outcome.FAILURE_RECORDED : Outcome.UNAVAILABLE);
        assertThat(inspector.sync().dbsize())
            .isEqualTo(i < 3 ? 4L + 2L * i : policy.maximumActiveSubjects());
      } else {
        int n = i - 24;
        var outcome = service.admit(source("198.51.100." + (n + 1)), "new" + n + "@example.test");
        if (!replicaProbeIsCurrent(sample, inspector, policy)) return false;
        assertThat(outcome.outcome()).isEqualTo(Outcome.UNAVAILABLE);
        assertThat(inspector.sync().dbsize()).isEqualTo(policy.maximumActiveSubjects());
      }
      assertEnvelope(inspector, policy);
    }
    return Math.floorDiv(redisNow(inspector).toEpochMilli(), windowMillis) == window;
  }

  @Test
  void retainsFixedExpiryAndMeasuresValuesWhileCleaningAnOversizedProvisionalBucket()
      throws Exception {
    var policy = policy(4_096);
    try (var key = key();
        var connection = application.connect(ByteArrayCodec.INSTANCE);
        var inspector = admin.connect(ByteArrayCodec.INSTANCE)) {
      var service = inActiveWindow(policy, key, connection, inspector);
      var first = service.admit(source("192.0.2.1"), "player@example.test");
      assertThat(first.outcome()).isEqualTo(Outcome.ADMITTED);
      var second = service.admit(source("192.0.2.1"), "player@example.test");
      assertThat(service.recordFailure(first.permit()).outcome())
          .isEqualTo(Outcome.FAILURE_RECORDED);
      byte[] candidate = onlyCandidateKey(inspector);
      Long expiry = inspector.sync().pexpiretime(candidate);
      assertThat(service.recordFailure(second.permit()).outcome())
          .isEqualTo(Outcome.FAILURE_RECORDED);
      assertThat(inspector.sync().pexpiretime(candidate)).isEqualTo(expiry);
      assertEnvelope(inspector, policy);
      inspector.sync().flushdb();
      var tooSmall = service(policy(1), key, connection);
      assertThat(tooSmall.admit(source("192.0.2.1"), "player@example.test").outcome())
          .isEqualTo(Outcome.UNAVAILABLE);
      assertThat(inspector.sync().dbsize()).isZero();

      // The composed refusal does not prove that pressure admission created and cleaned a key.
      var smallPolicy = policy(1);
      var descriptors = new AccountCredentialAbuseRedisScriptContribution().descriptors();
      var pressureScript =
          descriptors.stream()
              .filter(descriptor ->
                  descriptor
                      .scriptId()
                      .equals(AccountCredentialAbuseRedisScriptContribution.ADMISSION_ID))
              .findFirst()
              .orElseThrow();
      Instant pressureSample = freshWindowSample(inspector, smallPolicy);
      long pressureWindow = pressureSample.toEpochMilli() / smallPolicy.window().toMillis();
      String pressureKey =
          new AccountCredentialAbuseSubjectKeys(smallPolicy.scope(), key).pressure(pressureWindow);
      var pressureCleaned =
          invokeOwnedScript(
              connection,
              pressureScript.resourcePath(),
              smallPolicy,
              pressureSample,
              pressureWindow,
              pressureKey,
              "pressure-v1",
              "ADMIT");
      assertProbeStayedCurrent(pressureSample, inspector, smallPolicy);
      assertThat(new String((byte[]) pressureCleaned.getFirst(), StandardCharsets.US_ASCII))
          .isEqualTo("CLEANED_UNAVAILABLE");
      assertThat(pressureCleaned.subList(1, pressureCleaned.size())).containsExactly(0L, 0L);
      assertThat(inspector.sync().exists(bytes(pressureKey))).isZero();
      assertThat(inspector.sync().dbsize()).isZero();

      // Witness subject-script cleanup separately.
      Instant now = freshWindowSample(inspector, smallPolicy);
      long window = now.toEpochMilli() / smallPolicy.window().toMillis();
      var subject =
          new AccountCredentialAbuseSubjectKeys(smallPolicy.scope(), key)
              .source("192.0.2.1", window);
      var bucketScript =
          new AccountCredentialAbuseRedisScriptContribution()
              .descriptors().stream()
                  .filter(descriptor ->
                      descriptor
                          .scriptId()
                          .equals(AccountCredentialAbuseRedisScriptContribution.BUCKET_ID))
                  .findFirst()
                  .orElseThrow();
      var cleaned =
          invokeOwnedScript(
              connection,
              bucketScript.resourcePath(),
              smallPolicy,
              now,
              window,
              subject.redisKey(),
              subject.collisionWitness(),
              "FAIL");
      assertThat(new String((byte[]) cleaned.getFirst(), StandardCharsets.US_ASCII))
          .isEqualTo("CLEANED_UNAVAILABLE");
      assertThat(cleaned.subList(1, cleaned.size())).containsExactly(0L, 0L);
      assertThat(inspector.sync().dbsize()).isZero();
    }
  }

  @Test
  void detectsWitnessCollisionAndDeniedCleanupWithoutAdmitting() throws InterruptedException {
    var policy = policy(4_096);
    try (var key = key();
        var connection = application.connect(ByteArrayCodec.INSTANCE);
        var inspector = admin.connect(ByteArrayCodec.INSTANCE)) {
      Instant sample = freshWindowSample(inspector, policy);
      var collisionService =
          AccountCredentialAbuseConfiguration.controlled(
              AccountCredentialAbusePolicySource.controlled(policy, key),
              connection,
              Clock.fixed(sample, ZoneOffset.UTC));
      assertThat(failOnce(collisionService, source("192.0.2.1"), "player@example.test"))
          .isEqualTo(Outcome.FAILURE_RECORDED);
      byte[] candidate = onlyCandidateKey(inspector);
      Long expiry = inspector.sync().pexpiretime(candidate);
      String original = new String(inspector.sync().get(candidate), StandardCharsets.US_ASCII);
      String collided =
          original.replaceFirst(
              "wsh-v2-test-key-[0-9a-f]{64}", "wsh-v2-test-key-" + "f".repeat(64));
      assertThat(collided).isNotEqualTo(original);
      assertThat(inspector.sync().set(candidate, bytes(collided))).isEqualTo("OK");
      assertThat(inspector.sync().pexpireat(candidate, expiry)).isTrue();
      assertThat(inspector.sync().get(candidate)).isEqualTo(bytes(collided));
      Instant retryAt = redisNow(inspector);
      assertSameWindow(sample, retryAt, policy);
      var sameWindowRetry = atSample(policy, key, connection, retryAt);
      assertThat(sameWindowRetry.admit(source("192.0.2.1"), "player@example.test").outcome())
          .isEqualTo(Outcome.UNAVAILABLE);
      assertProbeStayedCurrent(retryAt, inspector, policy);
      inspector.sync().flushdb();
      configurePrincipal(inspector, false);
      var service = service(policy, key, connection);
      assertThat(service.admit(source("192.0.2.2"), "other@example.test").outcome())
          .isEqualTo(Outcome.UNAVAILABLE);
      assertThat(inspector.sync().dbsize()).isZero();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void deniedCleanupOrExpiryCapabilityRefusesBothScriptsBeforeCreatingAnyKey(boolean denyCleanup)
      throws Exception {
    var policy = policy(4_096);
    try (var key = key();
        var inspector = admin.connect(ByteArrayCodec.INSTANCE)) {
      configurePrincipal(inspector, !denyCleanup, denyCleanup);
      try (var connection = application.connect(ByteArrayCodec.INSTANCE)) {
        var service = service(policy, key, connection);
        assertThat(service.admit(source("192.0.2.1"), "player@example.test").outcome())
            .isEqualTo(Outcome.UNAVAILABLE);
        assertThat(inspector.sync().dbsize()).isZero();
        // Exercise each registered script independently, so a first pressure refusal cannot hide
        // a missing subject-script preflight. These are only this run-owned fixture's keys.
        var keys = new AccountCredentialAbuseSubjectKeys(policy.scope(), key);
        for (var descriptor : new AccountCredentialAbuseRedisScriptContribution().descriptors()) {
          Instant now = freshWindowSample(inspector, policy);
          long window = now.toEpochMilli() / policy.window().toMillis();
          boolean pressure =
              descriptor
                  .scriptId()
                  .equals(AccountCredentialAbuseRedisScriptContribution.ADMISSION_ID);
          var subject = keys.source("192.0.2.1", window);
          String redisKey = pressure ? keys.pressure(window) : subject.redisKey();
          String witness = pressure ? "pressure-v1" : subject.collisionWitness();
          var result =
              invokeOwnedScript(
                  connection,
                  descriptor.resourcePath(),
                  policy,
                  now,
                  window,
                  redisKey,
                  witness,
                  pressure ? "ADMIT" : "READ");
          assertProbeStayedCurrent(now, inspector, policy);
          assertThat(result).hasSize(3);
          assertThat(new String((byte[]) result.getFirst(), StandardCharsets.US_ASCII))
              .isEqualTo("UNAVAILABLE");
          assertThat(result.get(1)).isEqualTo(0L);
          assertThat(result.get(2)).isEqualTo(0L);
          assertThat(inspector.sync().dbsize()).isZero();
        }
        configurePrincipal(inspector, true);
        assertThat(
                inActiveWindow(policy, key, connection, inspector)
                    .admit(source("192.0.2.1"), "player@example.test")
                    .outcome())
            .isEqualTo(Outcome.ADMITTED);
        assertEnvelope(inspector, policy);
      }
    }
  }

  @Test
  void preservesBoundsAfterActualEvictionAndReturnsUnavailableDuringForeignPressure()
      throws InterruptedException {
    var policy = policy(4_096);
    try (var key = key();
        var connection = application.connect(ByteArrayCodec.INSTANCE);
        var inspector = admin.connect(ByteArrayCodec.INSTANCE)) {
      Instant seedSample = freshWindowSample(inspector, policy);
      assertThat(
              failOnce(
                  atSample(policy, key, connection, seedSample),
                  source("192.0.2.1"),
                  "player@example.test"))
          .isEqualTo(Outcome.FAILURE_RECORDED);
      var seededKeys = inspector.sync().keys(AccountCredentialAbuseSubjectKeys.PREFIX + "*");
      assertThat(seededKeys).hasSize(3);
      long earliestExpiry = Long.MAX_VALUE;
      for (byte[] seededKey : seededKeys) {
        long expiry = inspector.sync().pexpiretime(seededKey);
        assertThat(expiry).isGreaterThan(redisNow(inspector).toEpochMilli());
        earliestExpiry = Math.min(earliestExpiry, expiry);
      }
      long before = metric(inspector.sync().info("stats"), "evicted_keys");
      // Redis tracks key age in whole seconds. Let the seeded keys become older than the fillers,
      // otherwise eviction can pick only fillers.
      TimeUnit.MILLISECONDS.sleep(1_200);
      byte[] payload = new byte[64 * 1024];
      List<byte[]> fillers = new ArrayList<>();
      // At most 32 MiB is sent to the 16 MiB evictable run-owned cache, never a shared store.
      for (int i = 0; i < 512; i++) {
        byte[] filler = bytes("fixture:pressure:" + i);
        fillers.add(filler);
        inspector.sync().set(filler, payload);
      }
      assertThat(metric(inspector.sync().info("stats"), "evicted_keys")).isGreaterThan(before);
      assertThat(inspector.sync().exists(seededKeys.toArray(byte[][]::new)))
          .isLessThan(seededKeys.size());
      assertThat(redisNow(inspector).toEpochMilli()).isLessThan(earliestExpiry);
      assertThat(inspector.sync().dbsize()).isGreaterThan(policy.maximumActiveSubjects());
      Instant pressureSample = freshWindowSample(inspector, policy);
      assertThat(inspector.sync().dbsize()).isGreaterThan(policy.maximumActiveSubjects());
      assertThat(
              atSample(policy, key, connection, pressureSample)
                  .admit(source("192.0.2.2"), "other@example.test")
                  .outcome())
          .isEqualTo(Outcome.UNAVAILABLE);
      assertProbeStayedCurrent(pressureSample, inspector, policy);
      inspector.sync().del(fillers.toArray(byte[][]::new));
      assertThat(
              inActiveWindow(policy, key, connection, inspector)
                  .admit(source("192.0.2.2"), "other@example.test")
                  .outcome())
          .isEqualTo(Outcome.ADMITTED);
      assertEnvelope(inspector, policy);
    }
  }

  @Test
  void realPreEvaluationOomRefusesThenSameFixedStoreAdmitsAfterCapacityRecovers() throws Exception {
    // No shared fixture settings are changed. This separately owned Redis container has the same
    // pinned image, hard process limit, authentication and application ACL as the other cases.
    try (var isolated = container(false)) {
      isolated.start();
      RedisClient isolatedAdmin = client(isolated, false);
      RedisClient isolatedApplication = null;
      try (var inspector = isolatedAdmin.connect(ByteArrayCodec.INSTANCE)) {
        assertThat(inspector.sync().info("server"))
            .contains(AccountCredentialAbuseCacheFixture.QUALIFIED_REDIS_VERSION_LINE);
        assertThat(isolated.getContainerInfo().getHostConfig().getMemory())
            .isEqualTo(PROCESS_BYTES);
        configurePrincipal(inspector, true);
        isolatedApplication = client(isolated, true);
        try (var connection = isolatedApplication.connect(ByteArrayCodec.INSTANCE);
            var key = key()) {
          var policy = policy(4_096);
          var keys = new AccountCredentialAbuseSubjectKeys(policy.scope(), key);
          var store = new AccountCredentialAbuseRedisStore(connection);
          var pressure =
              new AccountCredentialAbuseRedisScriptContribution()
                  .descriptors().stream()
                      .filter(item ->
                          item.scriptId()
                              .equals(AccountCredentialAbuseRedisScriptContribution.ADMISSION_ID))
                      .findFirst()
                      .orElseThrow();

          assertThat(inspector.sync().configSet("maxmemory-policy", "noeviction")).isEqualTo("OK");
          assertThat(inspector.sync().configSet("maxmemory", "1")).isEqualTo("OK");
          try {
            assertThat(metric(inspector.sync().info("memory"), "used_memory")).isGreaterThan(1);
            Instant controlNow = freshWindowSample(inspector, policy);
            long controlWindow = controlNow.toEpochMilli() / policy.window().toMillis();
            long beforeControl = evalshaAttempts(inspector);
            long beforeControlOom = oomErrors(inspector);
            assertThatThrownBy(() ->
                    invokeOwnedScript(
                        connection,
                        pressure.resourcePath(),
                        policy,
                        controlNow,
                        controlWindow,
                        keys.pressure(controlWindow),
                        "pressure-v1",
                        "ADMIT"))
                .isInstanceOf(io.lettuce.core.RedisCommandExecutionException.class)
                .satisfies(failure ->
                    assertThat(failure.getMessage())
                        .isIn(
                            "OOM command not allowed when used memory > 'maxmemory'.",
                            "OOM allow-oom flag is not set on the script, can not run it when used memory > 'maxmemory'"));
            // Redis reports an actual EVALSHA attempt, not just a SCRIPT LOAD or local refusal.
            assertThat(evalshaAttempts(inspector)).isEqualTo(beforeControl + 1);
            assertThat(oomErrors(inspector)).isEqualTo(beforeControlOom + 1);
            assertThat(inspector.sync().dbsize()).isZero();

            Instant now = freshWindowSample(inspector, policy);
            long window = now.toEpochMilli() / policy.window().toMillis();
            var refused =
                new Buckets(
                    keys.source("192.0.2.1", window),
                    keys.candidate("refused@example.test", window),
                    keys.pressure(window),
                    policy.expiryEpochMillis(window));
            long beforeAdmission = evalshaAttempts(inspector);
            long beforeAdmissionOom = oomErrors(inspector);
            assertThat(store.admit(policy, refused, now)).isNull();
            assertThat(evalshaAttempts(inspector)).isEqualTo(beforeAdmission + 1);
            assertThat(oomErrors(inspector)).isEqualTo(beforeAdmissionOom + 1);
            assertProbeStayedCurrent(now, inspector, policy);
            assertThat(inspector.sync().dbsize()).isZero();
          } finally {
            assertThat(inspector.sync().configSet("maxmemory", Long.toString(16L * 1024 * 1024)))
                .isEqualTo("OK");
          }

          Instant fresh = freshWindowSample(inspector, policy);
          long freshWindow = fresh.toEpochMilli() / policy.window().toMillis();
          var admitted =
              new Buckets(
                  keys.source("192.0.2.2", freshWindow),
                  keys.candidate("fresh@example.test", freshWindow),
                  keys.pressure(freshWindow),
                  policy.expiryEpochMillis(freshWindow));
          long beforeFresh = evalshaAttempts(inspector);
          long beforeFreshOom = oomErrors(inspector);
          // No store recreation, reconnection, replay or refund: this is an independent decision.
          assertThat(store.admit(policy, admitted, fresh)).isNotNull();
          assertThat(evalshaAttempts(inspector)).isEqualTo(beforeFresh + 3);
          assertThat(oomErrors(inspector)).isEqualTo(beforeFreshOom);
          assertProbeStayedCurrent(fresh, inspector, policy);
          assertEnvelope(inspector, policy);
        }
      } finally {
        if (isolatedApplication != null) isolatedApplication.shutdown();
        isolatedAdmin.shutdown();
      }
    }
  }

  private static long oomErrors(StatefulRedisConnection<byte[], byte[]> inspector) {
    String info = inspector.sync().info("errorstats");
    assertThat(info).doesNotContain("ERRORSTATS_DISABLED");
    String prefix = "errorstat_OOM:count=";
    return info.lines()
        .filter(line -> line.startsWith(prefix))
        .mapToLong(line -> Long.parseLong(line.substring(prefix.length())))
        .reduce(
            0L,
            (a, b) -> {
              assertThat(b).isNotNegative();
              return Math.addExact(a, b);
            });
  }

  private static long evalshaAttempts(StatefulRedisConnection<byte[], byte[]> inspector) {
    return inspector
        .sync()
        .info("commandstats")
        .lines()
        .filter(line -> line.startsWith("cmdstat_evalsha:"))
        .mapToLong(line -> {
          String[] fields = line.substring("cmdstat_evalsha:".length()).split(",");
          long invoked = -1;
          long rejected = -1;
          for (String field : fields) {
            if (field.startsWith("calls=")) {
              invoked = Long.parseLong(field.substring("calls=".length()));
            } else if (field.startsWith("rejected_calls=")) {
              rejected = Long.parseLong(field.substring("rejected_calls=".length()));
            }
          }
          assertThat(invoked).isNotNegative();
          assertThat(rejected).isNotNegative();
          return Math.addExact(invoked, rejected);
        })
        .sum();
  }

  @Test
  void onlyFailuresTakeRoomSoOneAddressCannotUseUpTheStore() throws Exception {
    var policy = candidateBudgetPolicy(4_096);
    try (var key = key();
        var connection = application.connect(ByteArrayCodec.INSTANCE);
        var inspector = admin.connect(ByteArrayCodec.INSTANCE)) {
      for (int phase = 0; phase < 2; phase++) {
        if (phase > 0) inspector.sync().flushdb();
        if (proveSourceBudgetInOneWindow(policy, key, connection, inspector)) return;
      }
      throw new AssertionError("Source-budget proof did not stay in its Redis fixture window");
    }
  }

  private static boolean proveSourceBudgetInOneWindow(
      AccountCredentialAbusePolicy policy,
      AccountCredentialAbuseSubjectKeys.DigestKey key,
      StatefulRedisConnection<byte[], byte[]> connection,
      StatefulRedisConnection<byte[], byte[]> inspector)
      throws InterruptedException {
    long windowMillis = policy.window().toMillis();
    long window = Math.floorDiv(freshWindowSample(inspector, policy).toEpochMilli(), windowMillis);
    for (int i = 0; i < 3; i++) {
      Instant sample = redisNow(inspector);
      if (Math.floorDiv(sample.toEpochMilli(), windowMillis) != window) return false;
      var outcome =
          failOnce(
              atSample(policy, key, connection, sample),
              source("192.0.2.1"),
              "wrong" + i + "@example.test");
      if (!replicaProbeIsCurrent(sample, inspector, policy)) return false;
      assertThat(outcome).isEqualTo(Outcome.FAILURE_RECORDED);
    }
    long keys = inspector.sync().dbsize();
    assertThat(keys).isEqualTo(5).isLessThan(policy.maximumActiveSubjects());
    for (int i = 0; i < 4 * policy.maximumActiveSubjects(); i++) {
      Instant sample = redisNow(inspector);
      if (Math.floorDiv(sample.toEpochMilli(), windowMillis) != window) return false;
      var outcome =
          atSample(policy, key, connection, sample)
              .admit(source("192.0.2.1"), "refused" + i + "@example.test");
      if (!replicaProbeIsCurrent(sample, inspector, policy)) return false;
      assertThat(outcome.outcome()).isEqualTo(Outcome.RETRY_LATER);
    }
    Instant sample = redisNow(inspector);
    if (Math.floorDiv(sample.toEpochMilli(), windowMillis) != window) return false;
    var admitted =
        atSample(policy, key, connection, sample)
            .admit(source("198.51.100.1"), "player@example.test");
    if (!replicaProbeIsCurrent(sample, inspector, policy)) return false;
    assertThat(admitted.outcome()).isEqualTo(Outcome.ADMITTED);
    assertThat(inspector.sync().dbsize()).isEqualTo(keys);
    return true;
  }

  @Test
  void aFailureMayOpenItsOwnEndedWindowButNeverAFutureOne() throws Exception {
    var policy = policy(4_096);
    try (var key = key();
        var connection = application.connect(ByteArrayCodec.INSTANCE);
        var inspector = admin.connect(ByteArrayCodec.INSTANCE)) {
      for (int phase = 0; phase < 2; phase++) {
        if (phase > 0) inspector.sync().flushdb();
        if (proveEndedWindowInOneWindow(policy, key, connection, inspector)) return;
      }
      throw new AssertionError("Ended-window proof did not stay in its Redis fixture window");
    }
  }

  private static boolean proveEndedWindowInOneWindow(
      AccountCredentialAbusePolicy policy,
      AccountCredentialAbuseSubjectKeys.DigestKey key,
      StatefulRedisConnection<byte[], byte[]> connection,
      StatefulRedisConnection<byte[], byte[]> inspector)
      throws Exception {
    long windowMillis = policy.window().toMillis();
    long current = Math.floorDiv(freshWindowSample(inspector, policy).toEpochMilli(), windowMillis);
    var keys = new AccountCredentialAbuseSubjectKeys(policy.scope(), key);
    String script =
        new AccountCredentialAbuseRedisScriptContribution()
            .descriptors().stream()
                .filter(descriptor ->
                    descriptor
                        .scriptId()
                        .equals(AccountCredentialAbuseRedisScriptContribution.BUCKET_ID))
                .findFirst()
                .orElseThrow()
                .resourcePath();
    for (long window : new long[] {current - 1, current + 1}) {
      var subject = keys.source("192.0.2.1", window);
      for (String operation : List.of("READ", "FAIL")) {
        Instant now = redisNow(inspector);
        if (Math.floorDiv(now.toEpochMilli(), windowMillis) != current) return false;
        var result =
            invokeOwnedScript(
                connection,
                script,
                policy,
                now,
                window,
                subject.redisKey(),
                subject.collisionWitness(),
                operation);
        if (!replicaProbeIsCurrent(now, inspector, policy)) return false;
        assertThat(new String((byte[]) result.getFirst(), StandardCharsets.US_ASCII))
            .isEqualTo(window < current && "FAIL".equals(operation) ? "APPLIED" : "UNAVAILABLE");
      }
    }
    assertThat(inspector.sync().dbsize()).isEqualTo(1);
    return true;
  }

  @Test
  void multipleAccountReplicasUseSingleKeyAtomicFailureUpdates() throws Exception {
    var policy = policy(4_096);
    try (var key = key();
        var inspector = admin.connect(ByteArrayCodec.INSTANCE)) {
      var keys = new AccountCredentialAbuseSubjectKeys(policy.scope(), key);
      Buckets buckets;
      try (var seed = application.connect(ByteArrayCodec.INSTANCE)) {
        // ADMIT requires the active window; later FAIL updates can use the retained window.
        Instant now = freshWindowSample(inspector, policy);
        long window = now.toEpochMilli() / policy.window().toMillis();
        buckets =
            new Buckets(
                keys.source("192.0.2.1", window),
                keys.candidate("player@example.test", window),
                keys.pressure(window),
                policy.expiryEpochMillis(window));
        assertThat(new AccountCredentialAbuseRedisStore(seed).admit(policy, buckets, now))
            .isNotNull();
      }
      try (var pool = Executors.newFixedThreadPool(4)) {
        var futures = new ArrayList<java.util.concurrent.Future<Boolean>>();
        for (int i = 0; i < 4; i++)
          futures.add(
              pool.submit(() -> {
                try (var connection = application.connect(ByteArrayCodec.INSTANCE)) {
                  var store = new AccountCredentialAbuseRedisStore(connection);
                  for (int n = 0; n < 3; n++)
                    if (!store.recordFailure(policy, buckets, Instant.now())) return false;
                  return true;
                }
              }));
        for (var future : futures) assertThat(future.get(10, TimeUnit.SECONDS)).isTrue();
      }
      for (var subject : List.of(buckets.source(), buckets.candidate())) {
        String value =
            new String(inspector.sync().get(bytes(subject.redisKey())), StandardCharsets.US_ASCII);
        assertThat(value).endsWith("|0000000000000012|0000000000000000");
      }
      String pressure =
          new String(inspector.sync().get(bytes(buckets.pressure())), StandardCharsets.US_ASCII);
      // Pressure stores admissions first and failures second; the single seed admitted here.
      assertThat(pressure).endsWith("|0000000000000001|0000000000000012");
      assertEnvelope(inspector, policy);
    }
  }

  @Test
  void candidateFailureBudgetIsSharedAcrossSourcesAndClientReplicas() throws InterruptedException {
    var policy = candidateBudgetPolicy(4_096);
    String firstAddress = "198.51.100.41";
    String secondAddress = "::ffff:198.51.100.42";
    String normalizedSecondAddress = "198.51.100.42";
    String candidate = "shared-candidate@example.test";
    String unrelatedCandidate = "other-candidate@example.test";
    RedisClient firstReplica = client(redis, true);
    RedisClient secondReplica = client(redis, true);
    try (var key = key();
        var inspector = admin.connect(ByteArrayCodec.INSTANCE);
        var firstConnection = firstReplica.connect(ByteArrayCodec.INSTANCE);
        var secondConnection = secondReplica.connect(ByteArrayCodec.INSTANCE)) {
      for (int phase = 0; phase < 2; phase++) {
        if (phase > 0) inspector.sync().flushdb();
        Instant sample = freshWindowSample(inspector, policy);
        var firstService = atSample(policy, key, firstConnection, sample);
        var secondService = atSample(policy, key, secondConnection, sample);

        var firstAttempt = firstService.admit(source(firstAddress), candidate);
        if (!replicaProbeIsCurrent(sample, inspector, policy)) continue;
        assertThat(firstAttempt.outcome()).isEqualTo(Outcome.ADMITTED);
        var firstFailure = firstService.recordFailure(firstAttempt.permit());
        if (!replicaProbeIsCurrent(sample, inspector, policy)) continue;
        assertThat(firstFailure.outcome()).isEqualTo(Outcome.FAILURE_RECORDED);

        var secondAttempt = secondService.admit(source(secondAddress), candidate);
        if (!replicaProbeIsCurrent(sample, inspector, policy)) continue;
        assertThat(secondAttempt.outcome()).isEqualTo(Outcome.ADMITTED);
        var secondFailure = secondService.recordFailure(secondAttempt.permit());
        if (!replicaProbeIsCurrent(sample, inspector, policy)) continue;
        assertThat(secondFailure.outcome()).isEqualTo(Outcome.FAILURE_RECORDED);

        var keys = new AccountCredentialAbuseSubjectKeys(policy.scope(), key);
        long window = Math.floorDiv(sample.toEpochMilli(), policy.window().toMillis());
        assertThat(keys.source(firstAddress, window).redisKey())
            .isNotEqualTo(keys.source(secondAddress, window).redisKey());
        assertThat(keys.source(secondAddress, window).redisKey())
            .isEqualTo(keys.source(normalizedSecondAddress, window).redisKey());
        var blocked = firstService.admit(source(firstAddress), candidate);
        if (!replicaProbeIsCurrent(sample, inspector, policy)) continue;
        assertThat(blocked.outcome()).isEqualTo(Outcome.RETRY_LATER);
        var unrelated = firstService.admit(source(firstAddress), unrelatedCandidate);
        if (!replicaProbeIsCurrent(sample, inspector, policy)) continue;
        assertThat(unrelated.outcome()).isEqualTo(Outcome.ADMITTED);

        assertEnvelope(inspector, policy);
        assertStoredStateOmitsRawInputs(
            inspector,
            firstAddress,
            secondAddress,
            normalizedSecondAddress,
            candidate,
            unrelatedCandidate);
        return;
      }
      throw new AssertionError("Replica proof did not stay in its Redis fixture window");
    } finally {
      firstReplica.shutdown();
      secondReplica.shutdown();
    }
  }

  @Test
  void wrongPrincipalAndClusterTopologyRefuseWithoutAStandaloneFallback() throws Exception {
    var policy = policy(4_096);
    try (var key = key();
        var wrong = admin.connect(ByteArrayCodec.INSTANCE)) {
      assertThat(
              service(policy, key, wrong)
                  .admit(source("192.0.2.1"), "player@example.test")
                  .outcome())
          .isEqualTo(Outcome.UNAVAILABLE);
    }
    // A second bounded disposable process exercises refusal, not Cluster qualification.
    try (var cluster = container(true)) {
      cluster.start();
      assertAuthenticationRequired(cluster);
      RedisClient clusterAdmin = client(cluster, false);
      RedisClient clusterApp = null;
      try {
        try (var adminConnection = clusterAdmin.connect(ByteArrayCodec.INSTANCE)) {
          configurePrincipal(adminConnection, true);
          assertThat(
                  adminConnection
                      .sync()
                      .clusterAddSlots(java.util.stream.IntStream.range(0, 16_384).toArray()))
              .isEqualTo("OK");
          long stop = System.nanoTime() + Duration.ofSeconds(5).toNanos();
          while (!adminConnection.sync().clusterInfo().contains("cluster_state:ok")) {
            assertThat(System.nanoTime()).isLessThan(stop);
            Thread.sleep(25);
          }
        }
        clusterApp = client(cluster, true);
        try (var key = key();
            var connection = clusterApp.connect(ByteArrayCodec.INSTANCE)) {
          byte[] controlKey = bytes(AccountCredentialAbuseSubjectKeys.PREFIX + "fixture-control");
          byte[] controlValue = bytes("working-cluster-control");
          assertThat(connection.sync().set(controlKey, controlValue)).isEqualTo("OK");
          assertThat(connection.sync().get(controlKey)).containsExactly(controlValue);
          assertThat(
                  connection
                      .sync()
                      .dispatch(
                          CommandType.DEL,
                          new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                          new CommandArgs<>(ByteArrayCodec.INSTANCE).addKey(controlKey)))
              .isEqualTo(1L);
          assertThat(connection.sync().get(controlKey)).isNull();
          assertThat(
                  service(policy(4_096), key, connection)
                      .admit(source("192.0.2.1"), "player@example.test")
                      .outcome())
              .isEqualTo(Outcome.UNAVAILABLE);
          assertThat(connection.sync().dbsize()).isZero();
        }
      } finally {
        if (clusterApp != null) clusterApp.shutdown();
        clusterAdmin.shutdown();
      }
    }
  }

  private static GenericContainer<?> container(boolean cluster) {
    return new GenericContainer<>(AccountCredentialAbuseCacheFixture.QUALIFIED_REDIS_IMAGE)
        .withLabel("firemud.proof", "account-shared-abuse")
        .withLabel(
            "firemud.proof.run", System.getenv().getOrDefault("GITHUB_RUN_ID", "local-unrun"))
        .withExposedPorts(6379)
        .withStartupTimeout(Duration.ofSeconds(30))
        .withCreateContainerCmdModifier(command ->
            java.util.Objects.requireNonNull(command.getHostConfig())
                .withMemory(PROCESS_BYTES)
                .withMemorySwap(PROCESS_BYTES)
                .withPidsLimit(128L))
        .withCommand(
            "redis-server",
            "--bind",
            "0.0.0.0",
            "--requirepass",
            ADMIN_PASSWORD,
            "--save",
            "",
            "--appendonly",
            "no",
            "--maxmemory",
            "16mb",
            "--maxmemory-policy",
            "allkeys-lru",
            "--cluster-enabled",
            cluster ? "yes" : "no");
  }

  private static void assertAuthenticationRequired(GenericContainer<?> target) {
    var unauthenticated = RedisClient.create(address(target).build());
    try {
      assertThatThrownBy(
              () -> {
                try (var connection = unauthenticated.connect(ByteArrayCodec.INSTANCE)) {
                  connection.sync().ping();
                }
              })
          .isInstanceOf(RedisException.class)
          .hasStackTraceContaining("NOAUTH");
    } finally {
      unauthenticated.shutdown();
    }
  }

  private static RedisURI.Builder address(GenericContainer<?> target) {
    return RedisURI.Builder.redis(target.getHost(), target.getMappedPort(6379))
        .withTimeout(Duration.ofSeconds(2));
  }

  private static RedisClient client(GenericContainer<?> target, boolean applicationPrincipal) {
    var builder = address(target);
    if (applicationPrincipal) {
      builder.withAuthentication(PRINCIPAL, APPLICATION_PASSWORD);
    } else {
      builder.withAuthentication("default", ADMIN_PASSWORD);
    }
    var client = RedisClient.create(builder.build());
    client.setOptions(ClientOptions.builder().autoReconnect(false).build());
    return client;
  }

  private static void configurePrincipal(
      StatefulRedisConnection<byte[], byte[]> connection, boolean cleanup) {
    configurePrincipal(connection, cleanup, true);
  }

  private static void configurePrincipal(
      StatefulRedisConnection<byte[], byte[]> connection, boolean cleanup, boolean expiry) {
    var args =
        new AclSetuserArgs()
            .reset()
            .on()
            .addPassword(APPLICATION_PASSWORD)
            .keyPattern(AccountCredentialAbuseSubjectKeys.PREFIX + "*")
            .addCommand(CommandType.HELLO)
            .addCommand(CommandType.PING)
            .addCommand(CommandType.CLIENT, CommandKeyword.SETINFO)
            .addCommand(CommandType.ACL, CommandKeyword.WHOAMI)
            .addCommand(CommandType.SCRIPT, CommandKeyword.LOAD)
            .addCommand(CommandType.EVALSHA)
            .addCommand(CommandType.INFO)
            .addCommand(CommandType.TIME)
            .addCommand(CommandType.DBSIZE)
            .addCommand(CommandType.STRLEN)
            .addCommand(CommandType.GET)
            .addCommand(CommandType.SET)
            .addCommand(CommandType.MEMORY, CommandKeyword.USAGE);
    if (cleanup) args.addCommand(CommandType.DEL);
    if (expiry) args.addCommand(CommandType.PEXPIRETIME);
    connection.sync().aclSetuser(PRINCIPAL, args);
  }

  private static AccountCredentialAbuseService inActiveWindow(
      AccountCredentialAbusePolicy policy,
      AccountCredentialAbuseSubjectKeys.DigestKey key,
      StatefulRedisConnection<byte[], byte[]> connection,
      StatefulRedisConnection<byte[], byte[]> inspector)
      throws InterruptedException {
    return atSample(policy, key, connection, freshWindowSample(inspector, policy));
  }

  private static AccountCredentialAbuseService atSample(
      AccountCredentialAbusePolicy policy,
      AccountCredentialAbuseSubjectKeys.DigestKey key,
      StatefulRedisConnection<byte[], byte[]> connection,
      Instant sample) {
    return AccountCredentialAbuseConfiguration.controlled(
        AccountCredentialAbusePolicySource.controlled(policy, key),
        connection,
        Clock.fixed(sample, ZoneOffset.UTC));
  }

  /** One attempt with a wrong password; its refusal, or what became of counting it. */
  private static Outcome failOnce(
      AccountCredentialAbuseService service,
      AccountCredentialAbuseService.CredentialSourceContext source,
      String candidate) {
    var admission = service.admit(source, candidate);
    return admission.outcome() == Outcome.ADMITTED
        ? service.recordFailure(admission.permit()).outcome()
        : admission.outcome();
  }

  private static void assertSameWindow(
      Instant sample, Instant observed, AccountCredentialAbusePolicy policy) {
    long millis = policy.window().toMillis();
    assertThat(Math.floorDiv(observed.toEpochMilli(), millis))
        .isEqualTo(Math.floorDiv(sample.toEpochMilli(), millis));
  }

  private static void assertProbeStayedCurrent(
      Instant sample,
      StatefulRedisConnection<byte[], byte[]> inspector,
      AccountCredentialAbusePolicy policy) {
    Instant observed = redisNow(inspector);
    assertSameWindow(sample, observed, policy);
    assertThat(Duration.between(sample, observed).abs()).isLessThan(policy.maximumSignalSkew());
  }

  private static boolean replicaProbeIsCurrent(
      Instant sample,
      StatefulRedisConnection<byte[], byte[]> inspector,
      AccountCredentialAbusePolicy policy) {
    Instant observed = redisNow(inspector);
    long millis = policy.window().toMillis();
    return Math.floorDiv(sample.toEpochMilli(), millis)
            == Math.floorDiv(observed.toEpochMilli(), millis)
        && Duration.between(sample, observed).abs().compareTo(policy.maximumSignalSkew()) < 0;
  }

  private static Instant freshWindowSample(
      StatefulRedisConnection<byte[], byte[]> inspector, AccountCredentialAbusePolicy policy)
      throws InterruptedException {
    long windowMillis = policy.window().toMillis();
    long needed = policy.maximumSignalSkew().plus(policy.decisionTimeout()).toMillis();
    long started = System.nanoTime();
    long budget = Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() - started < budget) {
      Instant now = redisNow(inspector);
      long remaining = windowMillis - Math.floorMod(now.toEpochMilli(), windowMillis);
      if (remaining > needed) return now;
      long available = budget - (System.nanoTime() - started);
      if (available > 0) {
        TimeUnit.NANOSECONDS.sleep(
            Math.min(available, TimeUnit.MILLISECONDS.toNanos(remaining + 1)));
      }
    }
    throw new AssertionError("Could not seed within the active Redis fixture window");
  }

  private static Instant redisNow(StatefulRedisConnection<byte[], byte[]> inspector) {
    var time = inspector.sync().time();
    return Instant.ofEpochSecond(
        Long.parseLong(new String(time.get(0), StandardCharsets.US_ASCII)),
        TimeUnit.MICROSECONDS.toNanos(
            Long.parseLong(new String(time.get(1), StandardCharsets.US_ASCII))));
  }

  private static List<Object> invokeOwnedScript(
      StatefulRedisConnection<byte[], byte[]> connection,
      String path,
      AccountCredentialAbusePolicy policy,
      Instant now,
      long window,
      String key,
      String witness,
      String operation)
      throws java.io.IOException {
    byte[] script;
    try (var input =
        AccountCredentialAbuseRedisIntegrationTest.class
            .getClassLoader()
            .getResourceAsStream(path)) {
      assertThat(input).isNotNull();
      script = input.readNBytes(32 * 1024 + 1);
    }
    assertThat(script.length).isLessThanOrEqualTo(32 * 1024);
    String sha = connection.sync().scriptLoad(script);
    byte[][] argv = {
      bytes(Long.toString(now.toEpochMilli())),
      bytes(Long.toString(policy.expiryEpochMillis(window))),
      bytes(Long.toString(policy.maximumSignalSkew().toMillis())),
      bytes(Long.toString(policy.maximumActiveSubjects())),
      bytes(Long.toString(policy.maximumMemoryBytes())),
      bytes(Long.toString(policy.maximumBucketMemoryBytes())),
      bytes(Long.toString(policy.maximumCounter())),
      bytes(Long.toString(policy.maximumAdmissionsPerWindow())),
      bytes(operation),
      bytes(witness),
      bytes(Long.toString(policy.window().toMillis())),
      bytes(Long.toString(policy.timeToLive().toMillis()))
    };
    return connection.sync().evalsha(sha, ScriptOutputType.MULTI, new byte[][] {bytes(key)}, argv);
  }

  private static AccountCredentialAbuseService service(
      AccountCredentialAbusePolicy p,
      AccountCredentialAbuseSubjectKeys.DigestKey key,
      StatefulRedisConnection<byte[], byte[]> connection) {
    return AccountCredentialAbuseConfiguration.controlled(
        AccountCredentialAbusePolicySource.controlled(p, key), connection, Clock.systemUTC());
  }

  private static AccountCredentialAbusePolicy policy(long bucketBytes) {
    return policy(
        bucketBytes,
        List.of(
            new AccountCredentialAbusePolicy.Rule(3, 2, 0, Duration.ofSeconds(1)),
            new AccountCredentialAbusePolicy.Rule(3, 2, 10, Duration.ofSeconds(5))));
  }

  private static AccountCredentialAbusePolicy candidateBudgetPolicy(long bucketBytes) {
    return policy(
        bucketBytes,
        List.of(
            new AccountCredentialAbusePolicy.Rule(3, 0, 0, Duration.ofSeconds(1)),
            new AccountCredentialAbusePolicy.Rule(0, 2, 0, Duration.ofSeconds(5)),
            new AccountCredentialAbusePolicy.Rule(0, 2, 10, Duration.ofSeconds(10))),
        Duration.ofMinutes(5),
        Duration.ofMinutes(10));
  }

  private static AccountCredentialAbusePolicy policy(
      long bucketBytes, List<AccountCredentialAbusePolicy.Rule> rules) {
    return policy(bucketBytes, rules, Duration.ofSeconds(60), Duration.ofSeconds(120));
  }

  private static AccountCredentialAbusePolicy policy(
      long bucketBytes,
      List<AccountCredentialAbusePolicy.Rule> rules,
      Duration window,
      Duration timeToLive) {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    return new AccountCredentialAbusePolicy(
        "login-v1",
        now.minusSeconds(60),
        now.plusSeconds(3_600),
        window,
        timeToLive,
        2,
        8,
        POLICY_BYTES,
        bucketBytes,
        100,
        1_000,
        Duration.ofSeconds(2),
        Duration.ofSeconds(5),
        Duration.ofSeconds(10),
        Duration.ofSeconds(1),
        rules);
  }

  private static byte[] onlyCandidateKey(StatefulRedisConnection<byte[], byte[]> inspector) {
    // Read the retained key instead of deriving a possibly newer wall-clock window.
    var keys =
        inspector.sync().keys(AccountCredentialAbuseSubjectKeys.PREFIX + "subject:*:candidate:*");
    assertThat(keys).hasSize(1);
    return keys.getFirst();
  }

  private static void assertEnvelope(
      StatefulRedisConnection<byte[], byte[]> inspector, AccountCredentialAbusePolicy policy) {
    assertThat(inspector.sync().dbsize()).isLessThanOrEqualTo(policy.maximumActiveSubjects());
    long sum = 0;
    for (byte[] key : inspector.sync().keys(AccountCredentialAbuseSubjectKeys.PREFIX + "*")) {
      Long size = inspector.sync().memoryUsage(key);
      assertThat(size).isNotNull().isLessThanOrEqualTo(policy.maximumBucketMemoryBytes());
      sum += size;
      assertThat(inspector.sync().pttl(key))
          .isPositive()
          .isLessThanOrEqualTo(policy.timeToLive().toMillis());
    }
    assertThat(sum)
        .isLessThanOrEqualTo(policy.maximumActiveSubjects() * policy.maximumBucketMemoryBytes());
    String memory = inspector.sync().info("memory");
    assertThat(metric(memory, "used_memory")).isLessThanOrEqualTo(policy.maximumMemoryBytes());
    // Observed RSS is separate evidence; the Docker memory cap is the fixture's hard process
    // boundary.
    assertThat(metric(memory, "used_memory_rss")).isLessThanOrEqualTo(PROCESS_BYTES);
  }

  private static void assertStoredStateOmitsRawInputs(
      StatefulRedisConnection<byte[], byte[]> inspector, String... rawInputs) {
    var keys = inspector.sync().keys(AccountCredentialAbuseSubjectKeys.PREFIX + "*");
    assertThat(keys).isNotEmpty();
    for (byte[] key : keys) {
      String keyText = new String(key, StandardCharsets.US_ASCII);
      byte[] value = inspector.sync().get(key);
      assertThat(value).isNotNull();
      String valueText = new String(value, StandardCharsets.US_ASCII);
      for (String rawInput : rawInputs) {
        assertThat(keyText).doesNotContain(rawInput);
        assertThat(valueText).doesNotContain(rawInput);
      }
    }
  }

  private static long metric(String info, String name) {
    return info.lines()
        .filter(line -> line.startsWith(name + ":"))
        .map(line -> line.substring(name.length() + 1))
        .mapToLong(Long::parseLong)
        .findFirst()
        .orElseThrow();
  }

  private static CredentialSourceContext source(String address) {
    return new CredentialSourceContext(address, Transport.HTTP);
  }

  private static AccountCredentialAbuseSubjectKeys.DigestKey key() {
    return new AccountCredentialAbuseSubjectKeys.DigestKey("test-key", new byte[32]);
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }
}
