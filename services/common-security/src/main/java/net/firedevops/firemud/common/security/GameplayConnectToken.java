package net.firedevops.firemud.common.security;

import java.nio.charset.StandardCharsets;
import java.security.interfaces.RSAPublicKey;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.AuthorityTuple;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.CompactParts;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GameplayConnectSource;

/**
 * The single-use {@code gameplay-connect} JWT of ADR 0029: one exact claim set that Account signs
 * and only Gateway verifies. It is not a registry-backed token, so it carries no {@code nbf},
 * {@code tokenGeneration}, {@code issuanceFence} or roles. A verified token is not yet admission:
 * Gateway still has to consume its {@code jti}.
 */
public final class GameplayConnectToken {
  public static final String ISSUER = "firemud-account-service";
  public static final String AUDIENCE = "gameplay-connect";
  public static final long MAX_LIFETIME_SECONDS = 30L;
  public static final int MAX_CLOCK_SKEW_MILLIS = 5_000;

  /** Browsers may drop a longer cookie pair, so a longer token could never be presented. */
  public static final int MAX_COMPACT_BYTES = 4_000;

  private static final int MAX_HEADER_BYTES = 2 * 1024;
  private static final int MAX_CLAIMS_BYTES = 12 * 1024;
  private static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
  private static final Set<String> REQUIRED =
      Set.of(
          "iss",
          "aud",
          "accountId",
          "tenantId",
          "realmId",
          "worldSlug",
          "realmSlug",
          "playableStateNamespaceId",
          "playableStateScope",
          "gameInstanceId",
          "pointerVersion",
          "catalogRevision",
          "connectScopeId",
          "requestId",
          "authorityTuple",
          "membershipVersion",
          "iat",
          "exp",
          "jti",
          "replayAdmissionFence");
  private static final Set<String> PLAYTEST =
      Set.of("playtestLifecycleId", "playtestStateGeneration");

  private GameplayConnectToken() {}

  /** The exact claims Account signs for one selected target. */
  public static Map<String, Object> claims(GameplayConnectSource source, long issuedAtSeconds) {
    Objects.requireNonNull(source, "gameplay-connect source is required");
    long lifetime = source.sourceExpiresAtEpochSeconds() - issuedAtSeconds;
    if (issuedAtSeconds <= 0L || lifetime <= 0L || lifetime > MAX_LIFETIME_SECONDS) {
      throw new IllegalArgumentException("gameplay-connect lifetime is outside its bound");
    }
    Map<String, Object> tuple = source.authorityTuple().toMap();
    GatewayFirstPartyConnectContextEnvelope.requireAuthorityTupleBound(tuple);
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("iss", ISSUER);
    claims.put("aud", AUDIENCE);
    claims.put("accountId", source.accountId().toString());
    claims.put("tenantId", source.tenantId().toString());
    claims.put("realmId", source.realmId().toString());
    claims.put("worldSlug", source.worldSlug());
    claims.put("realmSlug", source.realmSlug());
    claims.put("playableStateNamespaceId", source.playableStateNamespaceId().toString());
    claims.put("playableStateScope", source.playableStateScope());
    claims.put("gameInstanceId", source.gameInstanceId().toString());
    claims.put("pointerVersion", source.pointerVersion());
    claims.put("catalogRevision", source.catalogRevision());
    claims.put("connectScopeId", source.connectScopeId());
    claims.put("requestId", source.requestId());
    claims.put("authorityTuple", tuple);
    claims.put("membershipVersion", source.membershipVersion());
    claims.put("iat", issuedAtSeconds);
    claims.put("exp", source.sourceExpiresAtEpochSeconds());
    claims.put("jti", source.connectTokenJti());
    claims.put("replayAdmissionFence", source.replayAdmissionFence());
    if (source.playtestLifecycleId() != null) {
      claims.put("playtestLifecycleId", source.playtestLifecycleId());
      claims.put("playtestStateGeneration", source.playtestStateGeneration());
    }
    return Collections.unmodifiableMap(claims);
  }

  /**
   * The {@code header.payload} text to sign with RS256. The caller appends the base64url signature.
   */
  public static String signingInput(String keyId, Map<String, Object> claims) {
    if (keyId == null || !KEY_ID.matcher(keyId).matches()) {
      throw new IllegalArgumentException("Malformed Account signing key id");
    }
    byte[] header =
        GatewayFirstPartyConnectContextEnvelope.canonicalJson(
            Map.of("alg", "RS256", "kid", keyId, "typ", "JWT"));
    byte[] payload = GatewayFirstPartyConnectContextEnvelope.canonicalJson(claims);
    return GatewayFirstPartyConnectContextEnvelope.encode(header)
        + "."
        + GatewayFirstPartyConnectContextEnvelope.encode(payload);
  }

  /** Joins the signing input and its signature, refusing a token that no cookie could carry. */
  public static String compact(String signingInput, byte[] signature) {
    String compact = signingInput + "." + GatewayFirstPartyConnectContextEnvelope.encode(signature);
    if (compact.getBytes(StandardCharsets.US_ASCII).length > MAX_COMPACT_BYTES) {
      throw new IllegalArgumentException("gameplay-connect token exceeds its cookie bound");
    }
    return compact;
  }

  /**
   * Verifies the signature, issuer, audience, lifetime and exact claims.
   *
   * @throws ExpiredException only for an otherwise valid token at or past {@code exp} plus the skew
   * @throws RejectedException for anything else about the token
   * @throws AccountPublicJwksCache.SourceUnavailableException when Account's keys cannot be read;
   *     the cache's other source failures pass through as they are too
   */
  public static Verified verify(
      String compact,
      Function<String, RSAPublicKey> accountKeys,
      long nowMillis,
      int clockSkewMillis) {
    Objects.requireNonNull(accountKeys, "Account key source is required");
    if (nowMillis <= 0L || clockSkewMillis < 0 || clockSkewMillis > MAX_CLOCK_SKEW_MILLIS) {
      throw new IllegalArgumentException("Verification clock is outside its bound");
    }
    Verified verified;
    try {
      if (compact == null || compact.length() > MAX_COMPACT_BYTES) throw new RejectedException();
      CompactParts parts = GatewayFirstPartyConnectContextEnvelope.splitCompact(compact);
      String keyId =
          keyId(
              GatewayFirstPartyConnectContextEnvelope.parseObject(
                  parts.header(), MAX_HEADER_BYTES));
      RSAPublicKey key = accountKeys.apply(keyId);
      if (key == null) throw new RejectedException();
      GatewayFirstPartyConnectContextEnvelope.requireRsaKey(key);
      GatewayFirstPartyConnectContextEnvelope.verifySignature(parts, key);
      verified =
          parse(
              GatewayFirstPartyConnectContextEnvelope.parseObject(
                  parts.payload(), MAX_CLAIMS_BYTES));
    } catch (AccountPublicJwksCache.SourceUnavailableException
        | AccountPublicJwksCache.SourcePreparedDenyException
        | AccountPublicJwksCache.SourceCustodyRejectedException
        | AccountPublicJwksCache.InvalidJwksException unavailable) {
      // These say nothing about the token, so it must not be reported as a bad one.
      throw unavailable;
    } catch (RuntimeException invalid) {
      // No token, key or parser detail crosses this boundary.
      throw new RejectedException();
    }
    long issuedAt = Math.multiplyExact(verified.issuedAtSeconds(), 1_000L);
    long expiresAt = Math.multiplyExact(verified.source().sourceExpiresAtEpochSeconds(), 1_000L);
    if (issuedAt - clockSkewMillis > nowMillis) throw new RejectedException();
    if (nowMillis >= expiresAt + clockSkewMillis) throw new ExpiredException();
    return verified;
  }

  private static String keyId(Map<String, Object> header) {
    if (!header.keySet().equals(Set.of("alg", "kid", "typ"))
        || !"RS256".equals(header.get("alg"))
        || !"JWT".equals(header.get("typ"))
        || !(header.get("kid") instanceof String keyId)
        || !KEY_ID.matcher(keyId).matches()) {
      throw new RejectedException();
    }
    return keyId;
  }

  private static Verified parse(Map<String, Object> claims) {
    GatewayFirstPartyConnectContextEnvelope.exactFields(claims, REQUIRED, PLAYTEST);
    if (!ISSUER.equals(claims.get("iss")) || !AUDIENCE.equals(claims.get("aud"))) {
      throw new RejectedException();
    }
    UUID tenantId = uuid(claims, "tenantId");
    Map<String, Object> rawTuple =
        GatewayFirstPartyConnectContextEnvelope.requireObject(claims, "authorityTuple");
    GatewayFirstPartyConnectContextEnvelope.requireAuthorityTupleBound(rawTuple);
    long issuedAt = seconds(claims, "iat");
    long expiresAt = seconds(claims, "exp");
    if (expiresAt <= issuedAt || expiresAt - issuedAt > MAX_LIFETIME_SECONDS) {
      throw new RejectedException();
    }
    return new Verified(
        new GameplayConnectSource(
            uuid(claims, "accountId"),
            tenantId,
            uuid(claims, "realmId"),
            text(claims, "worldSlug", 120),
            text(claims, "realmSlug", 120),
            uuid(claims, "playableStateNamespaceId"),
            text(claims, "playableStateScope", 16),
            uuid(claims, "gameInstanceId"),
            counter(claims, "pointerVersion"),
            counter(claims, "catalogRevision"),
            text(claims, "connectScopeId", 2_048),
            text(claims, "requestId", 128),
            AuthorityTuple.fromMap(rawTuple, tenantId),
            GatewayFirstPartyConnectContextEnvelope.parseStringCounterMap(
                claims.get("membershipVersion"), "membershipVersion"),
            uuid(claims, "jti").toString(),
            counter(claims, "replayAdmissionFence"),
            GatewayFirstPartyConnectContextEnvelope.optionalString(
                claims, "playtestLifecycleId", 36),
            GatewayFirstPartyConnectContextEnvelope.optionalString(
                claims, "playtestStateGeneration", 19),
            expiresAt),
        issuedAt);
  }

  private static UUID uuid(Map<String, Object> claims, String field) {
    return GatewayFirstPartyConnectContextEnvelope.parseUuid(claims.get(field), field);
  }

  private static String text(Map<String, Object> claims, String field, int maximumBytes) {
    return GatewayFirstPartyConnectContextEnvelope.requiredString(claims, field, maximumBytes);
  }

  private static String counter(Map<String, Object> claims, String field) {
    return GatewayFirstPartyConnectContextEnvelope.parsePositiveLongDecimal(
        claims.get(field), field);
  }

  private static long seconds(Map<String, Object> claims, String field) {
    return GatewayFirstPartyConnectContextEnvelope.requiredPositiveSafeInteger(claims, field);
  }

  /** One verified token: its complete source projection and its issue time. */
  public record Verified(GameplayConnectSource source, long issuedAtSeconds) {
    public Verified {
      Objects.requireNonNull(source, "gameplay-connect source is required");
    }

    /** When neither the token nor its replay marker can matter any more. */
    public long markerExpiresAtMillis(int clockSkewMillis) {
      return Math.addExact(
          Math.multiplyExact(source.sourceExpiresAtEpochSeconds(), 1_000L), clockSkewMillis);
    }
  }

  public static class RejectedException extends RuntimeException {
    public RejectedException() {
      super("gameplay-connect token rejected");
    }
  }

  public static final class ExpiredException extends RuntimeException {
    public ExpiredException() {
      super("gameplay-connect token expired");
    }
  }
}
