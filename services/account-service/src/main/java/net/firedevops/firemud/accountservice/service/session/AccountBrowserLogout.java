package net.firedevops.firemud.accountservice.service.session;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.AccountUuidText;
import net.firedevops.firemud.accountservice.dto.AccountLogoutRequestDigest;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** One browser sign-in only. The Account lock also orders connect issuance and LOGIN. */
public final class AccountBrowserLogout {
  private static final Logger LOG = LoggerFactory.getLogger(AccountBrowserLogout.class);
  private String cursor = "";
  private final AccountRepository accounts;
  private final AccountPlayerBootstrapCallerVerifier callers;
  private final SessionService sessions;
  private final DSLContext dsl;
  private final TransactionTemplate transaction;

  AccountBrowserLogout(
      AccountRepository accounts,
      AccountPlayerBootstrapCallerVerifier callers,
      SessionService sessions,
      DSLContext dsl,
      PlatformTransactionManager manager) {
    this.accounts = accounts;
    this.callers = callers;
    this.sessions = sessions;
    this.dsl = dsl;
    transaction = new TransactionTemplate(manager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** False while the cookie acceptance window is still open. Retry with the same request ID. */
  public boolean logout(String bearer, UUID requestId) {
    return logoutResult(bearer, requestId).ended();
  }

  public record Result(boolean ended, boolean expiredWithoutIntent) {}

  public Result logoutResult(String bearer, UUID requestId) {
    if (bearer == null || bearer.isBlank() || bearer.length() > 16384 || requestId == null) {
      throw denied();
    }
    String hash = SessionServiceImpl.tokenHash(bearer);
    try {
      var intent =
          Objects.requireNonNull(transaction.execute(status -> begin(bearer, hash, requestId)));
      if (intent.expiredWithoutIntent()) return new Result(intent.committed(), intent.committed());
      if (intent.committed()) return new Result(true, false);
      // Commit the fence first. Even a lost Redis reply cannot permit another issuance or LOGIN.
      return new Result(settle(intent, hash, requestId), false);
    } catch (AuthenticationException refusal) {
      throw refusal;
    } catch (RuntimeException unavailable) {
      throw new AuthenticationException("AUTH_UNAVAILABLE", "Logout is unconfirmed", unavailable);
    }
  }

  private Intent begin(String bearer, String hash, UUID requestId) {
    // Only an exact retry can finish a previous request after the Redis key has disappeared.
    var previous =
        dsl.fetchOne(
            "SELECT account_uuid FROM browser_bootstrap_logout WHERE token_hash=? AND request_id=?",
            hash,
            requestId);
    UUID account =
        previous == null
            ? callers.logoutOwner(bearer).caller().accountUuid()
            : previous.get("account_uuid", UUID.class);
    var locked =
        accounts.findByAccountUuidForUpdate(account).orElseThrow(AccountBrowserLogout::denied);
    String digest = AccountLogoutRequestDigest.tokenLogout(account, "player-bootstrap", hash);
    var prior =
        dsl.fetchOne(
            "SELECT committed_at IS NOT NULL AS committed FROM browser_bootstrap_logout"
                + " WHERE token_hash=? AND request_id=? AND account_uuid=? AND request_digest=?",
            hash,
            requestId,
            account,
            digest);
    if (prior != null) {
      return new Intent(
          account,
          locked.getId(),
          Boolean.TRUE.equals(prior.get("committed", Boolean.class)),
          false);
    }
    // The Account lock orders both retained intents and connect issuance. Never create a
    // new logout intent from an expired credential, even after a missing/lost first request.
    var owner = callers.logoutOwner(bearer);
    if (!account.equals(owner.caller().accountUuid())
        || AccountUuidText.parseOrNull(owner.caller().jti()) == null) throw denied();
    if (owner.expired()) {
      if (dsl.fetchOne(
              "SELECT 1 FROM browser_bootstrap_logout WHERE token_hash=? OR"
                  + " (account_uuid=? AND request_id=?) LIMIT 1",
              hash,
              account,
              requestId)
          != null) throw denied();
      boolean ended =
          dsl.fetchOne(
                  "SELECT 1 FROM connect_token_issuance_operation WHERE account_uuid=? AND"
                      + " bootstrap_token_hash=? AND status='COMMITTED' AND"
                      + " (browser_accept_until IS NULL OR browser_accept_until>clock_timestamp()) LIMIT 1",
                  account,
                  hash)
              == null;
      return new Intent(account, locked.getId(), ended, true);
    }
    var caller = callers.requireCaller(bearer);
    if (!account.equals(caller.accountUuid()) || caller.jti() == null) throw denied();
    int inserted =
        dsl.execute(
            "INSERT INTO browser_bootstrap_logout (token_hash,account_uuid,bootstrap_jti,"
                + "request_id,request_digest,issuance_fence,source_version)"
                + " SELECT ?,account_uuid,?,?,?,issuance_fence,source_version"
                + " FROM account_authority_issuance_fences WHERE account_uuid=?",
            hash,
            UUID.fromString(caller.jti()),
            requestId,
            digest,
            account);
    if (inserted != 1) throw new IllegalStateException("Missing issuance fence");
    return new Intent(account, locked.getId(), false, false);
  }

  /** Finish abandoned pages too. A failed removal must not starve the next page. */
  @Scheduled(fixedDelay = 5000, initialDelay = 5000)
  void reconcile() {
    try {
      var pending =
          dsl.fetch(
              "SELECT token_hash,request_id,account_uuid FROM browser_bootstrap_logout"
                  + " WHERE committed_at IS NULL AND token_hash>? ORDER BY token_hash LIMIT 16",
              cursor);
      for (var row : pending) {
        cursor = row.get("token_hash", String.class);
        UUID account = row.get("account_uuid", UUID.class);
        var owner = accounts.findByAccountUuid(account).orElseThrow(AccountBrowserLogout::denied);
        settle(
            new Intent(account, owner.getId(), false, false),
            cursor,
            row.get("request_id", UUID.class));
      }
      if (pending.size() < 16) cursor = "";
    } catch (RuntimeException unavailable) {
      LOG.warn(
          "Browser logout reconciliation will retry ({})", unavailable.getClass().getSimpleName());
    }
  }

  private boolean settle(Intent intent, String hash, UUID requestId) {
    sessions.removeAccountSessionByHash(intent.accountId(), hash);
    return Boolean.TRUE.equals(
        transaction.execute(status -> {
          accounts
              .findByAccountUuidForUpdate(intent.account())
              .orElseThrow(AccountBrowserLogout::denied);
          // A late Set-Cookie may never reach this page. Prove that none remains usable, including
          // Gateway's maximum clock skew, and retain the current issuance fence with the proof.
          int changed =
              dsl.execute(
                  "UPDATE browser_bootstrap_logout b SET committed_at=clock_timestamp(),"
                      + " confirmed_fence=f.issuance_fence,confirmed_source_version=f.source_version"
                      + " FROM account_authority_issuance_fences f WHERE"
                      + " f.account_uuid=b.account_uuid AND b.token_hash=? AND b.account_uuid=? AND"
                      + " b.request_id=? AND b.committed_at IS NULL AND NOT EXISTS (SELECT 1 FROM"
                      + " connect_token_issuance_operation op WHERE op.account_uuid=b.account_uuid"
                      + " AND op.bootstrap_token_hash=b.token_hash AND op.status='COMMITTED' AND"
                      + " (op.browser_accept_until IS NULL OR"
                      + " op.browser_accept_until>clock_timestamp()))",
                  hash,
                  intent.account(),
                  requestId);
          return changed == 1
              || dsl.fetchOne(
                      "SELECT 1 FROM browser_bootstrap_logout WHERE token_hash=? AND account_uuid=?"
                          + " AND request_id=? AND committed_at IS NOT NULL",
                      hash,
                      intent.account(),
                      requestId)
                  != null;
        }));
  }

  private static AuthenticationException denied() {
    return new AuthenticationException("CONNECT_CONTEXT_INVALID", "Invalid bootstrap token");
  }

  private record Intent(
      UUID account, long accountId, boolean committed, boolean expiredWithoutIntent) {}
}
