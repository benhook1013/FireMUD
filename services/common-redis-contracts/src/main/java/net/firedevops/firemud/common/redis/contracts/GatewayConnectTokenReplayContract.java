package net.firedevops.firemud.common.redis.contracts;

import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The Coordination Redis keys and shared readiness record of Gateway's single-use connect tokens
 * (ADR 0029). Gateway is the only writer; Account only reads {@link #READINESS_KEY} before it
 * issues. Every key carries one literal hash tag, so the consume script runs in one slot.
 */
public final class GatewayConnectTokenReplayContract {
  /** The only accepted {@code FIREMUD_GATEWAY_REPLAY_DOMAIN}. */
  public static final String REPLAY_DOMAIN = "gateway-connect-token-replay-v1";

  public static final String PRINCIPAL = "gateway_coord_app";
  public static final String PREFIX = "gateway:connect-token:{" + REPLAY_DOMAIN + "}:";
  public static final String READINESS_KEY = PREFIX + "readiness";
  public static final String STATE = "state";
  public static final String FENCE = "replayAdmissionFence";
  public static final String QUARANTINE_STARTED_AT = "quarantineStartedAt";
  public static final String QUARANTINE_CUTOFF_IAT = "quarantineCutoffIat";
  public static final String QUARANTINE_UNTIL = "quarantineUntil";
  public static final String OPENED_AT = "openedAt";

  /** The Redis process that recorded this state; another one cannot prove marker continuity. */
  public static final String REDIS_RUN_ID = "redisRunId";

  private static final Pattern COUNTER = Pattern.compile("[1-9][0-9]{0,18}");
  private static final Pattern RUN_ID = Pattern.compile("[0-9a-f]{40}");

  private GatewayConnectTokenReplayContract() {}

  public static String replayKey(UUID jti) {
    return PREFIX + "jti:" + requireJti(jti);
  }

  public static String denyKey(UUID jti) {
    return PREFIX + "deny:jti:" + requireJti(jti);
  }

  public static String probeKey(UUID operationId, UUID nonce) {
    return PREFIX + "probe:" + requireJti(operationId) + ":" + requireJti(nonce);
  }

  private static String requireJti(UUID value) {
    if (value == null || value.equals(new UUID(0L, 0L))) {
      throw new IllegalArgumentException("Connect-token replay identity is required");
    }
    return value.toString();
  }

  public enum State {
    OPEN,
    QUARANTINED
  }

  /**
   * One complete readiness record.
   *
   * @param quarantineCutoffIatSeconds tokens signed at or before this second are never admitted
   * @param openedAtMillis zero while quarantined
   */
  public record Readiness(
      State state,
      long replayAdmissionFence,
      long quarantineStartedAtMillis,
      long quarantineCutoffIatSeconds,
      long quarantineUntilMillis,
      long openedAtMillis,
      String redisRunId) {
    public Readiness {
      if (state == null
          || replayAdmissionFence <= 0L
          || quarantineStartedAtMillis <= 0L
          || quarantineCutoffIatSeconds <= 0L
          || quarantineUntilMillis <= quarantineStartedAtMillis
          || (state == State.OPEN) != (openedAtMillis >= quarantineUntilMillis)
          || (state == State.QUARANTINED && openedAtMillis != 0L)
          || redisRunId == null
          || !RUN_ID.matcher(redisRunId).matches()) {
        throw new IllegalArgumentException("Malformed connect-token replay readiness");
      }
    }

    /** Parses the hash exactly; anything missing, extra or malformed is not readiness. */
    public static Readiness parse(Map<String, String> hash) {
      if (hash == null) {
        throw new IllegalArgumentException("Malformed connect-token replay readiness");
      }
      boolean open = State.OPEN.name().equals(hash.get(STATE));
      if (hash.size() != (open ? 7 : 6)) {
        throw new IllegalArgumentException("Malformed connect-token replay readiness");
      }
      return new Readiness(
          State.valueOf(String.valueOf(hash.get(STATE))),
          counter(hash, FENCE),
          counter(hash, QUARANTINE_STARTED_AT),
          counter(hash, QUARANTINE_CUTOFF_IAT),
          counter(hash, QUARANTINE_UNTIL),
          open ? counter(hash, OPENED_AT) : 0L,
          hash.get(REDIS_RUN_ID));
    }

    private static long counter(Map<String, String> hash, String field) {
      String value = hash.get(field);
      if (value == null || !COUNTER.matcher(value).matches()) {
        throw new IllegalArgumentException("Malformed connect-token replay readiness");
      }
      return Long.parseLong(value);
    }
  }
}
