package net.firedevops.firemud.accountservice.service.session;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import java.util.UUID;
import net.firedevops.firemud.accountservice.AccountUuidText;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.entity.AccountIdentityProvenance;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.security.JwtClaims;
import net.firedevops.firemud.common.security.JwtUtil;
import org.springframework.dao.DataAccessException;

/**
 * Verifies the existing browser-bootstrap credential and its persisted Account owner. This manually
 * composed verifier supplies identity only; it grants no tenant, membership, or admission
 * authority.
 */
public final class AccountPlayerBootstrapCallerVerifier {
  private static final UUID NIL_ACCOUNT_UUID = new UUID(0L, 0L);

  private final JwtUtil jwtUtil;
  private final AccountRepository accountRepository;
  private final SessionService sessionService;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Retains the owner-managed JWT, persistence, and session collaborators")
  public AccountPlayerBootstrapCallerVerifier(
      JwtUtil jwtUtil, AccountRepository accountRepository, SessionService sessionService) {
    this.jwtUtil = jwtUtil;
    this.accountRepository = accountRepository;
    this.sessionService = sessionService;
  }

  public VerifiedCaller requireCaller(String bootstrapToken) {
    var caller = signedOwner(bootstrapToken);
    if (!sessionService.isAccountSessionActive(caller.accountId(), bootstrapToken)
        || accountRepository.browserLogoutStarted(
            caller.accountUuid(), SessionServiceImpl.tokenHash(bootstrapToken))) {
      throw new AuthenticationException("CONNECT_CONTEXT_INVALID", "Bootstrap token expired");
    }
    return caller;
  }

  /** Identifies the row to lock. Authorization still requires the active-session check. */
  VerifiedCaller signedOwner(String bootstrapToken) {
    return signedOwner(requireSignedBootstrapClaims(bootstrapToken));
  }

  /**
   * An expired signature identifies an owner for read-only logout recovery, never authorization.
   */
  LogoutOwner logoutOwner(String bootstrapToken) {
    if (bootstrapToken == null || bootstrapToken.isBlank()) {
      throw new AuthenticationException("CONNECT_CONTEXT_INVALID", "Missing bootstrap token");
    }
    Claims claims;
    boolean expired = false;
    try {
      claims = jwtUtil.parseToken(bootstrapToken).getPayload();
    } catch (ExpiredJwtException expiration) {
      // JJWT verifies the compact signature before checking exp. No other parse failure
      // can supply identity, and these claims must never pass requireCaller.
      claims = expiration.getClaims();
      expired = true;
    } catch (JwtException | IllegalArgumentException ex) {
      throw new AuthenticationException("CONNECT_CONTEXT_INVALID", "Invalid bootstrap token");
    }
    requireBootstrapAudience(claims);
    return new LogoutOwner(signedOwner(claims), expired);
  }

  record LogoutOwner(VerifiedCaller caller, boolean expired) {}

  private VerifiedCaller signedOwner(Claims claims) {
    UUID subject =
        claims.get("sub") instanceof String text ? AccountUuidText.parseOrNull(text) : null;
    UUID accountUuid =
        claims.get("accountId") instanceof String text ? AccountUuidText.parseOrNull(text) : null;
    if (subject == null || accountUuid == null || !subject.equals(accountUuid)) {
      throw new AuthenticationException("CONNECT_CONTEXT_INVALID", "Invalid bootstrap token");
    }
    final long accountId;
    try {
      Account account =
          accountRepository
              .findByAccountUuid(accountUuid)
              .orElseThrow(() -> new IllegalArgumentException("Account not found"));
      accountId = requireAccountStorageId(account, accountUuid);
    } catch (IllegalArgumentException | IllegalStateException | DataAccessException ex) {
      throw new AuthenticationException("AUTH_UNAVAILABLE", "Account authority is unavailable", ex);
    }
    return new VerifiedCaller(accountId, accountUuid, claims.getId());
  }

  private Claims requireSignedBootstrapClaims(String token) {
    if (token == null || token.isBlank()) {
      throw new AuthenticationException("CONNECT_CONTEXT_INVALID", "Missing bootstrap token");
    }
    Claims claims;
    try {
      claims = jwtUtil.parseToken(token).getPayload();
    } catch (JwtException | IllegalArgumentException ex) {
      throw new AuthenticationException("CONNECT_CONTEXT_INVALID", "Invalid bootstrap token");
    }
    requireBootstrapAudience(claims);
    return claims;
  }

  private static void requireBootstrapAudience(Claims claims) {
    try {
      if (!"player-bootstrap".equals(JwtClaims.requireText(claims.get("aud"), "aud"))) {
        throw new AuthenticationException("CONNECT_CONTEXT_INVALID", "Invalid bootstrap token");
      }
    } catch (IllegalArgumentException ex) {
      throw new AuthenticationException("CONNECT_CONTEXT_INVALID", "Invalid bootstrap token");
    }
  }

  private long requireAccountStorageId(Account account, UUID accountUuid) {
    if (account == null) {
      throw new IllegalStateException(
          "Account UUID readback did not match its exact persisted source row");
    }
    AccountIdentityProvenance provenance = account.getAccountUuidProvenance();
    if (account.getId() == null
        || account.getId() <= 0L
        || account.getAccountUuid() == null
        || NIL_ACCOUNT_UUID.equals(account.getAccountUuid())
        || account.getAccountUuidSourceNumericId() == null
        || !account.getId().equals(account.getAccountUuidSourceNumericId())
        || (provenance != AccountIdentityProvenance.ACCOUNT_REPOSITORY_INSERT
            && provenance != AccountIdentityProvenance.ACCOUNT_V29_MIGRATION
            && provenance != AccountIdentityProvenance.ACCOUNT_DATABASE_INSERT)
        || !accountUuid.equals(account.getAccountUuid())) {
      throw new IllegalStateException(
          "Account UUID readback did not match its exact persisted source row");
    }
    return account.getId();
  }

  /**
   * Identity produced only after signed-token, persisted-owner, and active-session verification.
   */
  public static final class VerifiedCaller {
    private final long accountId;
    private final UUID accountUuid;

    private final String jti;

    private VerifiedCaller(long accountId, UUID accountUuid, String jti) {
      this.jti = jti;
      this.accountId = accountId;
      this.accountUuid = accountUuid;
    }

    public long accountId() {
      return accountId;
    }

    String jti() {
      return jti;
    }

    public UUID accountUuid() {
      return accountUuid;
    }
  }
}
