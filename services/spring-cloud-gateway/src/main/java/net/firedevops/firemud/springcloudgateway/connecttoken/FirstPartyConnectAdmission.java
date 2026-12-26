package net.firedevops.firemud.springcloudgateway.connecttoken;

import java.net.URI;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.common.security.GameplayConnectToken;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GatewayContextMetadata;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GatewaySigningKey;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOwner.Consumption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns one browser connect token into one signed connect context for Game Session (ADR 0029). The
 * token is spent before the context exists, so a later failure never makes it usable again.
 *
 * <p>Both operations block on Redis and possibly on Account; callers run them off the event loop.
 */
public final class FirstPartyConnectAdmission {
  private static final Logger LOG = LoggerFactory.getLogger(FirstPartyConnectAdmission.class);

  private final Set<String> allowedOrigins;
  private final Function<String, RSAPublicKey> accountKeys;
  private final ConnectTokenReplayOwner replay;
  private final GatewaySigningKey contextKey;
  private final int clockSkewMillis;
  private final Clock clock;

  /**
   * @param allowedOrigins exact browser origins of the first-party page
   * @param accountKeys Account's public key by id, null when unknown
   */
  public FirstPartyConnectAdmission(
      Set<String> allowedOrigins,
      Function<String, RSAPublicKey> accountKeys,
      ConnectTokenReplayOwner replay,
      GatewaySigningKey contextKey,
      int clockSkewMillis,
      Clock clock) {
    this.allowedOrigins = Set.copyOf(allowedOrigins);
    if (this.allowedOrigins.isEmpty()) {
      throw new IllegalArgumentException("At least one first-party origin required");
    }
    this.allowedOrigins.forEach(FirstPartyConnectAdmission::requireOrigin);
    this.accountKeys = Objects.requireNonNull(accountKeys, "Account public keys required");
    this.replay = Objects.requireNonNull(replay, "Replay owner required");
    this.contextKey = Objects.requireNonNull(contextKey, "Gateway context key required");
    if (clockSkewMillis < 0 || clockSkewMillis > GameplayConnectToken.MAX_CLOCK_SKEW_MILLIS) {
      throw new IllegalArgumentException("Connect-token clock skew is outside its bound");
    }
    this.clockSkewMillis = clockSkewMillis;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Why a handshake was refused; {@code RETRY_LATER} says nothing about the token itself. */
  public enum Refusal {
    INVALID_TOKEN,
    OTHER_PAGE,
    EXPIRED,
    REPLAYED,
    RETRY_LATER
  }

  public boolean allowsOrigin(String origin) {
    return origin != null && allowedOrigins.contains(origin);
  }

  /**
   * Spends the token and returns the compact signed connect context.
   *
   * @param pageRequestId the request id the connecting page used to ask for its token. All tabs of
   *     one browser share the cookie, so without it a page could play as whoever signed in last in
   *     another tab.
   * @throws RefusedException when this handshake must not continue
   */
  public String admit(String compactToken, String pageRequestId, String canonicalClientAddress) {
    var token = verified(compactToken);
    if (!token.source().requestId().equals(pageRequestId)) {
      throw new RefusedException(Refusal.OTHER_PAGE);
    }
    final Consumption consumption;
    try {
      consumption = replay.consume(token);
    } catch (RuntimeException uncertain) {
      LOG.warn("Connect token was not admitted reason={}", uncertain.getMessage());
      throw new RefusedException(Refusal.RETRY_LATER);
    }
    if (consumption != Consumption.CONSUMED) throw new RefusedException(Refusal.REPLAYED);
    long now = clock.millis();
    long expiresAt = token.source().sourceExpiresAtEpochSeconds() * 1_000L;
    // The skew only covers clocks disagreeing about a live token; it never extends the context.
    if (now >= expiresAt) throw new RefusedException(Refusal.EXPIRED);
    // With Account's clock ahead, a full-length token still has more than the longest context left.
    long contextExpiresAt =
        Math.min(expiresAt, now + GameplayConnectToken.MAX_LIFETIME_SECONDS * 1_000L);
    return GatewayFirstPartyConnectContextEnvelope.sign(
        token.source(),
        new GatewayContextMetadata(
            canonicalClientAddress, UUID.randomUUID().toString(), now, now, contextExpiresAt),
        contextKey);
  }

  /**
   * Durably denies one still valid token at browser logout. An expired or invalid one needs no
   * marker.
   *
   * @param csrfProof the token's own request id: the page that asked for the token knows it, and no
   *     other site can read it
   * @return false when the proof does not belong to this token
   */
  public boolean revoke(String compactToken, String csrfProof) {
    final GameplayConnectToken.Verified token;
    try {
      token = verified(compactToken);
    } catch (RefusedException refused) {
      if (refused.refusal() == Refusal.RETRY_LATER) throw refused;
      return true;
    }
    if (!token.source().requestId().equals(csrfProof)) return false;
    try {
      replay.revoke(token);
      return true;
    } catch (RuntimeException uncertain) {
      LOG.warn("Connect token revocation is unconfirmed reason={}", uncertain.getMessage());
      throw new RefusedException(Refusal.RETRY_LATER);
    }
  }

  private GameplayConnectToken.Verified verified(String compactToken) {
    try {
      return GameplayConnectToken.verify(
          compactToken, accountKeys, clock.millis(), clockSkewMillis);
    } catch (GameplayConnectToken.ExpiredException expired) {
      throw new RefusedException(Refusal.EXPIRED);
    } catch (GameplayConnectToken.RejectedException rejected) {
      throw new RefusedException(Refusal.INVALID_TOKEN);
    } catch (RuntimeException keysUnavailable) {
      throw new RefusedException(Refusal.RETRY_LATER);
    }
  }

  /** HTTPS, or a loopback page on the developer's own machine, exactly as a browser sends it. */
  private static void requireOrigin(String origin) {
    URI uri = URI.create(origin);
    boolean loopback =
        "http".equals(uri.getScheme())
            && ("localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost()));
    int defaultPort = "https".equals(uri.getScheme()) ? 443 : 80;
    if (uri.getHost() == null
        || !("https".equals(uri.getScheme()) || loopback)
        || uri.getPort() == defaultPort
        || !origin.equals(
            uri.getScheme()
                + "://"
                + uri.getHost().toLowerCase(java.util.Locale.ROOT)
                + (uri.getPort() < 0 ? "" : ":" + uri.getPort()))) {
      throw new IllegalArgumentException("Exact first-party origin required");
    }
  }

  public static final class RefusedException extends RuntimeException {
    private final Refusal refusal;

    RefusedException(Refusal refusal) {
      super("Connect token refused: " + refusal);
      this.refusal = refusal;
    }

    public Refusal refusal() {
      return refusal;
    }
  }
}
