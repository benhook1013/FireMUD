package net.firedevops.firemud.springcloudgateway.connecttoken;

import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.protocol.CommandArgs;
import io.lettuce.core.protocol.ProtocolKeyword;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.Readiness;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.State;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import net.firedevops.firemud.common.security.GameplayConnectToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gateway's single writer of connect-token replay state (ADR 0029). Each operation runs on its own
 * pinned connection, so {@code WAITAOF} acknowledges exactly the write before it. Anything that is
 * not an exact expected answer means the token is not admitted.
 *
 * <p>Every method blocks on Redis; callers run them off the event loop.
 */
public final class ConnectTokenReplayOwner {
  private static final Logger LOG = LoggerFactory.getLogger(ConnectTokenReplayOwner.class);
  private static final long PROBE_TTL_MILLIS = 30_000L;

  private final Connections connections;
  private final Settings settings;
  private final MeterRegistry metrics;

  /**
   * Uncertain writes so far, and how many of them a started quarantine covers. A difference is an
   * owed quarantine; it is lost with this process.
   */
  private final AtomicLong uncertainWrites = new AtomicLong();

  private volatile long quarantinedWrites;
  private final Object quarantineStart = new Object();

  public ConnectTokenReplayOwner(
      Connections connections, Settings settings, MeterRegistry metrics) {
    this.metrics = Objects.requireNonNull(metrics, "Meter registry required");
    this.connections = Objects.requireNonNull(connections, "Coordination connections required");
    this.settings = Objects.requireNonNull(settings, "Replay settings required");
  }

  /** Opens one physical connection that never reconnects behind its caller's back. */
  @FunctionalInterface
  public interface Connections {
    StatefulRedisConnection<String, String> open();
  }

  /**
   * @param requiredReplicaAofCount zero only for one supported Redis node without failover
   */
  public record Settings(
      String replayDomain,
      int clockSkewMillis,
      int requiredReplicaAofCount,
      int acknowledgementTimeoutMillis) {
    public Settings {
      if (!GatewayConnectTokenReplayContract.REPLAY_DOMAIN.equals(replayDomain)
          || clockSkewMillis < 0
          || clockSkewMillis > GameplayConnectToken.MAX_CLOCK_SKEW_MILLIS
          || requiredReplicaAofCount < 0
          || requiredReplicaAofCount > 9
          || acknowledgementTimeoutMillis < 1
          || acknowledgementTimeoutMillis > 5_000) {
        throw new IllegalArgumentException("Connect-token replay settings are outside their bound");
      }
    }

    long quarantineMillis() {
      return GameplayConnectToken.MAX_LIFETIME_SECONDS * 1_000L + 2L * clockSkewMillis;
    }
  }

  public enum Consumption {
    CONSUMED,
    REPLAYED,
    REVOKED
  }

  /** Spends the token once, durably. A thrown failure means it may be spent but is not admitted. */
  public Consumption consume(GameplayConnectToken.Verified token) {
    var jti = UUID.fromString(token.source().connectTokenJti());
    try (var redis = pinned()) {
      return certainOrQuarantined(() -> {
        long result =
            redis.run(
                ConnectTokenReplayScripts.CONSUME,
                List.of(
                    GatewayConnectTokenReplayContract.READINESS_KEY,
                    GatewayConnectTokenReplayContract.replayKey(jti),
                    GatewayConnectTokenReplayContract.denyKey(jti)),
                token.source().replayAdmissionFence(),
                Long.toString(token.issuedAtSeconds()),
                Long.toString(token.markerExpiresAtMillis(settings.clockSkewMillis())),
                redis.runId);
        if (result == 0L) return Consumption.REPLAYED;
        if (result == -1L) return Consumption.REVOKED;
        if (result != 1L) throw new UncertainWriteException("consume_reply");
        redis.acknowledge();
        return Consumption.CONSUMED;
      });
    }
  }

  /** Durably stops one still unspent token, for a browser that logged out before connecting. */
  public void revoke(GameplayConnectToken.Verified token) {
    var jti = UUID.fromString(token.source().connectTokenJti());
    try (var redis = pinned()) {
      certainOrQuarantined(() -> {
        long result =
            redis.run(
                ConnectTokenReplayScripts.REVOKE,
                List.of(GatewayConnectTokenReplayContract.denyKey(jti)),
                Long.toString(token.markerExpiresAtMillis(settings.clockSkewMillis())));
        if (result != 1L && result != 0L) throw new UncertainWriteException("revoke_reply");
        redis.acknowledge();
        return result;
      });
    }
  }

  /**
   * Reads shared readiness. An absent record, or one written by an earlier Redis process, starts a
   * new full quarantine; an unreadable or malformed one changes nothing.
   */
  public Readiness observe() {
    try (var redis = pinned()) {
      var current = redis.readiness();
      if (current.isPresent() && current.get().redisRunId().equals(redis.runId)) {
        return current.get();
      }
      redis.quarantine(
          current.map(Readiness::replayAdmissionFence),
          current.isPresent() ? "redis_process_changed" : "readiness_absent");
      return redis.requireReadiness();
    }
  }

  /**
   * Opens admission for exactly {@code expectedFence}, once its quarantine has ended and a
   * disposable marker has been written and acknowledged. Only the recovery coordinator, or in
   * playable-dev the install operator standing in for it, may ask for this. Asking again after a
   * lost answer is safe.
   */
  public Readiness reopen(long expectedFence, UUID operationId) {
    try (var redis = pinned()) {
      var current = redis.requireReadiness();
      if (current.replayAdmissionFence() != expectedFence) {
        throw new ReopenRefusedException("the fence changed");
      }
      if (current.state() == State.OPEN) return current;
      String fence = Long.toString(expectedFence);
      var keys =
          List.of(
              GatewayConnectTokenReplayContract.READINESS_KEY,
              GatewayConnectTokenReplayContract.probeKey(operationId, UUID.randomUUID()));
      if (redis.run(
              ConnectTokenReplayScripts.PROBE,
              keys,
              fence,
              redis.runId,
              Long.toString(PROBE_TTL_MILLIS),
              "WRITE")
          != 1L) {
        throw new ReopenRefusedException("the quarantine has not ended");
      }
      redis.acknowledge();
      if (!fence.equals(redis.commands.get(keys.get(1)))
          || !current.equals(redis.requireReadiness())
          || redis.run(
                  ConnectTokenReplayScripts.PROBE,
                  keys,
                  fence,
                  redis.runId,
                  Long.toString(PROBE_TTL_MILLIS),
                  "CLEAN")
              != 1L
          || redis.commands.exists(keys.get(1)) != 0L) {
        throw new ReplayUnavailableException("probe_evidence");
      }
      // The probe can take the full acknowledgement timeout. Check this connection again.
      redis.recheckBeforeReopen();
      var opened =
          certainOrQuarantined(() -> {
            if (redis.run(
                    ConnectTokenReplayScripts.REOPEN,
                    List.of(GatewayConnectTokenReplayContract.READINESS_KEY),
                    fence,
                    redis.runId)
                != 1L) {
              throw new ReopenRefusedException("the quarantine changed");
            }
            redis.acknowledge();
            return redis.requireReadiness();
          });
      // A definite new quarantine supersedes this opening. Do not start another over it.
      if (opened.state() != State.OPEN || opened.replayAdmissionFence() != expectedFence) {
        throw new ReopenRefusedException("the quarantine changed");
      }
      metrics
          .counter("gateway.connect_token.replay_quarantine_exits_total", "outcome", "reopened")
          .increment();
      metrics
          .timer("gateway.connect_token.replay_quarantine_duration_seconds")
          .record(
              opened.openedAtMillis() - opened.quarantineStartedAtMillis(), TimeUnit.MILLISECONDS);
      LOG.info(
          "Connect-token replay quarantine ended fence={} startedAt={} until={} openedAt={}",
          opened.replayAdmissionFence(),
          opened.quarantineStartedAtMillis(),
          opened.quarantineUntilMillis(),
          opened.openedAtMillis());
      return opened;
    }
  }

  /** Runs one write and its acknowledgement; losing either answer starts a new quarantine. */
  private <T> T certainOrQuarantined(Supplier<T> write) {
    try {
      return write.get();
    } catch (UncertainWriteException uncertain) {
      // A write that may not survive ends continuity for every token under this fence.
      uncertainWrites.incrementAndGet();
      try {
        // Opening a connection starts the owed quarantine; if this one can't, the next one does.
        pinned().close();
      } catch (RuntimeException unreachable) {
        uncertain.addSuppressed(unreachable);
      }
      throw uncertain;
    }
  }

  /**
   * Nothing here reads, spends or reopens anything before an owed quarantine has started. While one
   * caller starts it, the others wait; if that fails it stays owed and the next one tries.
   */
  private void settleOwedQuarantine(Pinned redis) {
    if (uncertainWrites.get() == quarantinedWrites) return;
    synchronized (quarantineStart) {
      long owed = uncertainWrites.get();
      if (owed == quarantinedWrites) return;
      redis.quarantine(redis.readiness().map(Readiness::replayAdmissionFence), "write_uncertain");
      quarantinedWrites = owed;
    }
  }

  private Pinned pinned() {
    StatefulRedisConnection<String, String> connection = null;
    try {
      connection = connections.open();
      var redis = new Pinned(connection);
      settleOwedQuarantine(redis);
      redis.requireCapacity(redis.overCapacity);
      return redis;
    } catch (RuntimeException failure) {
      if (connection != null) connection.close();
      throw failure instanceof ReplayUnavailableException
          ? failure
          : new ReplayUnavailableException("redis_unavailable");
    }
  }

  private final class Pinned implements AutoCloseable {
    private final StatefulRedisConnection<String, String> connection;
    private final RedisCommands<String, String> commands;
    private final String runId;
    private final boolean overCapacity;

    private Pinned(StatefulRedisConnection<String, String> connection) {
      this.connection = connection;
      if (connection == null
          || connection.getOptions() == null
          || connection.getOptions().isAutoReconnect()) {
        throw new ReplayUnavailableException("connection_not_pinned");
      }
      commands = connection.sync();
      var info = serverInfo();
      runId = requireSupported(info);
      overCapacity = exceedsLimit(info);
    }

    private Map<String, String> serverInfo() {
      try {
        if (!GatewayConnectTokenReplayContract.PRINCIPAL.equals(commands.aclWhoami())) {
          throw new ReplayUnavailableException("redis_principal");
        }
        return parse(commands.info());
      } catch (RedisException unavailable) {
        throw new ReplayUnavailableException("redis_unavailable");
      }
    }

    void recheckBeforeReopen() {
      var info = serverInfo();
      if (!runId.equals(requireSupported(info))) {
        throw new ReplayUnavailableException("redis_process_changed");
      }
      requireCapacity(exceedsLimit(info));
    }

    void requireCapacity(boolean exceeded) {
      if (!exceeded) return;
      // Keep a closed fence unchanged. Close admission if a competing operator opened it.
      var current = readiness();
      if (current.isPresent() && current.get().state() == State.OPEN) {
        quarantine(current.map(Readiness::replayAdmissionFence), "redis_capacity");
      }
      throw new ReplayUnavailableException("redis_capacity");
    }

    long run(RedisScriptDescriptor script, List<String> keys, String... arguments) {
      try {
        Long result =
            commands.eval(
                ConnectTokenReplayScripts.source(script),
                ScriptOutputType.INTEGER,
                keys.toArray(String[]::new),
                arguments);
        if (result != null) return result;
      } catch (RedisCommandExecutionException refused) {
        // Redis answered: every script writes last, so nothing was written.
        LOG.warn("Connect-token replay script={} was refused", script.scriptId());
        throw new ReplayUnavailableException("script_refused");
      } catch (RuntimeException failure) {
        LOG.warn(
            "Connect-token replay script={} failed type={}",
            script.scriptId(),
            failure.getClass().getSimpleName());
      }
      throw new UncertainWriteException("script_failed");
    }

    /** {@code WAITAOF} on this connection, accepted only as exactly two sufficient counts. */
    void acknowledge() {
      List<Object> counts;
      try {
        counts =
            commands.dispatch(
                WaitAof.INSTANCE,
                new ArrayOutput<>(StringCodec.UTF8),
                new CommandArgs<>(StringCodec.UTF8)
                    .add(1)
                    .add(settings.requiredReplicaAofCount())
                    .add(settings.acknowledgementTimeoutMillis()));
      } catch (RuntimeException failure) {
        throw new UncertainWriteException("acknowledgement_failed");
      }
      if (counts == null
          || counts.size() != 2
          || !(counts.get(0) instanceof Long local)
          || !(counts.get(1) instanceof Long replicas)
          || local < 1L
          || replicas < settings.requiredReplicaAofCount()) {
        throw new UncertainWriteException("acknowledgement_below_threshold");
      }
    }

    Optional<Readiness> readiness() {
      Map<String, String> hash;
      try {
        hash = commands.hgetall(GatewayConnectTokenReplayContract.READINESS_KEY);
        return hash.isEmpty() ? Optional.empty() : Optional.of(Readiness.parse(hash));
      } catch (RuntimeException unreadable) {
        throw new ReplayUnavailableException("readiness_unreadable");
      }
    }

    Readiness requireReadiness() {
      return readiness()
          .filter(value -> value.redisRunId().equals(runId))
          .orElseThrow(() -> new ReplayUnavailableException("readiness_changed"));
    }

    void quarantine(Optional<Long> expectedFence, String reason) {
      long changed =
          run(
              ConnectTokenReplayScripts.QUARANTINE,
              List.of(GatewayConnectTokenReplayContract.READINESS_KEY),
              expectedFence.map(String::valueOf).orElse(""),
              runId,
              Long.toString(settings.quarantineMillis()));
      if (changed == 1L) {
        // The quarantine only narrows admission, so it stands even if it is not yet durable.
        metrics
            .counter("gateway.connect_token.replay_quarantine_entries_total", "reason", reason)
            .increment();
        LOG.warn("Connect-token replay quarantine started reason={}", reason);
      }
    }

    @Override
    public void close() {
      connection.close();
    }
  }

  private static Map<String, String> parse(String info) {
    Map<String, String> values = new HashMap<>();
    for (String line : String.valueOf(info).split("\r?\n")) {
      int separator = line.indexOf(':');
      if (separator > 0) values.put(line.substring(0, separator), line.substring(separator + 1));
    }
    return values;
  }

  /** Refuses a Redis that could drop or evict a marker, and returns its process identity. */
  private static String requireSupported(Map<String, String> values) {
    String[] version = values.getOrDefault("redis_version", "0").split("\\.");
    int major = integer(version[0]);
    int minor = version.length > 1 ? integer(version[1]) : 0;
    if (major < 7
        || (major == 7 && minor < 2)
        || !"1".equals(values.get("aof_enabled"))
        || !"ok".equals(values.get("aof_last_write_status"))
        || !"noeviction".equals(values.get("maxmemory_policy"))
        || !"master".equals(values.get("role"))) {
      throw new ReplayUnavailableException("redis_unsupported");
    }
    return values.getOrDefault("run_id", "");
  }

  private static boolean exceedsLimit(Map<String, String> info) {
    String maximum = info.get("maxmemory");
    String used = info.get("used_memory");
    if (maximum == null
        || used == null
        || !maximum.matches("[0-9]{1,18}")
        || !used.matches("[0-9]{1,18}")) {
      throw new ReplayUnavailableException("redis_capacity_unknown");
    }
    long limit = Long.parseLong(maximum);
    return limit > 0L && Long.parseLong(used) > limit / 10L * 9L;
  }

  private static int integer(String value) {
    return (int) Math.min(Integer.MAX_VALUE, number(value));
  }

  private static long number(String value) {
    return value != null && value.matches("[0-9]{1,18}") ? Long.parseLong(value) : 0L;
  }

  private enum WaitAof implements ProtocolKeyword {
    INSTANCE;

    @Override
    public byte[] getBytes() {
      return "WAITAOF".getBytes(StandardCharsets.US_ASCII);
    }
  }

  /** The replay state cannot be proved, so no token is admitted. */
  public static class ReplayUnavailableException extends RuntimeException {
    ReplayUnavailableException(String reason) {
      super("Connect-token replay protection unavailable: " + reason);
    }
  }

  /** A write whose result or durability is unknown. */
  private static final class UncertainWriteException extends ReplayUnavailableException {
    UncertainWriteException(String reason) {
      super(reason);
    }
  }

  /** The caller asked to reopen something that is not a finished quarantine under its fence. */
  public static final class ReopenRefusedException extends RuntimeException {
    ReopenRefusedException(String reason) {
      super("Connect-token admission stays closed: " + reason);
    }
  }
}
