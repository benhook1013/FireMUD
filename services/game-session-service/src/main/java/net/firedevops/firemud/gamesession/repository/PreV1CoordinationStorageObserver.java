package net.firedevops.firemud.gamesession.repository;

import io.lettuce.core.RedisClient;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureImmutableFileReader;
import org.jooq.DSLContext;
import org.jooq.Record;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pre-v1 gate waiver (ADR 0185): re-observes the live Coordination Redis {@code run_id} and the
 * Game Session PostgreSQL system identity on every call. It stands in for the trusted migration
 * factory's Kubernetes, Pod and volume evidence, which is owed before v1.
 */
final class PreV1CoordinationStorageObserver {
  private static final String PROBE_SCHEMA = "firemud.redis-owner-process-probe/v1";
  private static final int MAX_PROBE_BYTES = 1024;
  private static final Pattern REDIS_DIGEST = Pattern.compile("[0-9a-f]{40}");
  private static final Pattern FIXTURE_RUN_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,127}");
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final DSLContext dsl;
  private final RedisClient redis;

  private final Path probeFile;
  private final String fixtureRunId;

  PreV1CoordinationStorageObserver(
      DSLContext dsl, RedisClient redis, Path probeFile, String fixtureRunId) {
    this.dsl = Objects.requireNonNull(dsl, "dsl");
    this.redis = Objects.requireNonNull(redis, "redis");
    if (probeFile != null
        && (!probeFile.isAbsolute()
            || fixtureRunId == null
            || !FIXTURE_RUN_ID.matcher(fixtureRunId).matches())) {
      throw invalidProbeReceipt();
    }
    this.probeFile = probeFile;
    this.fixtureRunId = fixtureRunId;
  }

  String redisRunId() {
    if (probeFile != null) {
      return observeOwnerProbe();
    }
    return observeServerInfo();
  }

  private String observeOwnerProbe() {
    byte[] receiptBytes =
        RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
            probeFile, MAX_PROBE_BYTES, PreV1CoordinationStorageObserver::invalidProbeReceipt);
    JsonNode receipt;
    try {
      receipt = JSON.readTree(receiptBytes);
    } catch (JacksonException invalid) {
      throw invalidProbeReceipt();
    }
    if (receipt == null
        || !receipt.isObject()
        || receipt.size() != 4
        || !PROBE_SCHEMA.equals(receipt.path("schema").stringValue())
        || !fixtureRunId.equals(receipt.path("runId").stringValue())) {
      throw invalidProbeReceipt();
    }
    String expectedRunId = receipt.path("redisRunId").stringValue();
    String scriptSha1 = receipt.path("scriptSha1").stringValue();
    if (expectedRunId == null
        || !REDIS_DIGEST.matcher(expectedRunId).matches()
        || scriptSha1 == null
        || !REDIS_DIGEST.matcher(scriptSha1).matches()) {
      throw invalidProbeReceipt();
    }

    String observedRunId;
    try (StatefulRedisConnection<String, String> connection = redis.connect()) {
      observedRunId = connection.sync().evalsha(scriptSha1, ScriptOutputType.VALUE);
    } catch (RuntimeException failure) {
      throw new IllegalStateException(
          "Coordination Redis owner process probe is unavailable", failure);
    }
    if (!expectedRunId.equals(observedRunId)) {
      throw new IllegalStateException(
          "Coordination Redis owner process probe returned a different run_id");
    }
    return observedRunId;
  }

  private static IllegalStateException invalidProbeReceipt() {
    return new IllegalStateException(
        "Coordination Redis owner process probe receipt is invalid or unavailable");
  }

  private String observeServerInfo() {
    String info;
    try (StatefulRedisConnection<String, String> connection = redis.connect()) {
      info = connection.sync().info("server");
    } catch (RuntimeException failure) {
      throw new IllegalStateException("Coordination Redis run_id is unavailable", failure);
    }
    if (info != null) {
      for (String line : info.split("\r?\n")) {
        if (line.startsWith("run_id:")) {
          // Validates the exact 40-hex shape before the value is used anywhere.
          return PreV1CoordinationIncarnation.forRedisRunId(line.substring("run_id:".length()))
              .redisRunId();
        }
      }
    }
    throw new IllegalStateException("Coordination Redis run_id is unavailable");
  }

  PostgresIdentity postgresIdentity() {
    Record system =
        dsl.fetchOne("SELECT system_identifier::text AS id FROM pg_catalog.pg_control_system()");
    Record database =
        dsl.fetchOne(
            "SELECT oid::bigint AS oid FROM pg_catalog.pg_database"
                + " WHERE datname = pg_catalog.current_database()");
    String systemIdentifier = system == null ? null : system.get("id", String.class);
    Long databaseOid = database == null ? null : database.get("oid", Long.class);
    if (systemIdentifier == null
        || !systemIdentifier.matches("[1-9][0-9]{0,19}")
        || databaseOid == null
        || databaseOid <= 0L
        || databaseOid > 0xffff_ffffL) {
      throw new IllegalStateException("Game Session PostgreSQL identity is unavailable");
    }
    return new PostgresIdentity(systemIdentifier, databaseOid);
  }

  record PostgresIdentity(String systemIdentifier, long databaseOid) {}
}
