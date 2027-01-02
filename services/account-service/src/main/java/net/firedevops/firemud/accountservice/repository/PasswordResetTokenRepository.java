package net.firedevops.firemud.accountservice.repository;

import static net.firedevops.firemud.accountservice.jooq.Tables.ACCOUNTS;
import static net.firedevops.firemud.accountservice.jooq.Tables.PASSWORD_RESET_TOKEN;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.firedevops.firemud.accountservice.entity.PasswordResetToken;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification = "Injected DSLContext is an internal Spring collaborator.")
public class PasswordResetTokenRepository {
  private static final int LOOKUP_TIMEOUT_SECONDS = 1;
  private final DSLContext dsl;
  private final Semaphore preflights = new Semaphore(4);

  public PasswordResetTokenRepository(DSLContext dsl) {
    this.dsl = dsl;
  }

  public enum PasswordWork {
    HASH,
    VERIFY,
    REJECT,
    UNAVAILABLE
  }

  /** Only selects password work. The owner must still resolve and lock the exact operation. */
  public PasswordWork passwordWork(String token, String tokenHash) {
    if (token.length() > 64 || token.indexOf(0) >= 0) return PasswordWork.REJECT;
    var read = new FutureTask<>(() -> readPasswordWork(token, tokenHash));
    if (!preflights.tryAcquire()) return PasswordWork.UNAVAILABLE;
    try {
      Thread.ofVirtual()
          .name("account-reset-preflight")
          .start(() -> {
            try {
              read.run();
            } finally {
              // A cancelled JDBC call can outlive its caller. Keep its place until it really exits.
              preflights.release();
            }
          });
    } catch (RuntimeException | Error failure) {
      preflights.release();
      throw failure;
    }
    try {
      return read.get(LOOKUP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return PasswordWork.UNAVAILABLE;
    } catch (ExecutionException | TimeoutException unavailable) {
      return PasswordWork.UNAVAILABLE;
    } finally {
      read.cancel(true);
    }
  }

  private PasswordWork readPasswordWork(String token, String tokenHash) {
    // A WAITING intent still requires an exact password comparison to settle or abort, even
    // after expiry or cleanup of its original token. A receipt takes precedence over the intent.
    return dsl.connectionResult(connection -> {
      try (var statement =
          connection.prepareStatement(
              """
              SELECT CASE
                WHEN receipt.token_hash IS NOT NULL THEN
                  CASE WHEN receipt.token_expires_at > ?
                        AND receipt.password_verifier_digest = sha256(convert_to(a.password_hash, 'UTF8'))
                       THEN 'VERIFY' ELSE 'REJECT' END
                WHEN intent.status = 'WAITING' THEN 'VERIFY'
                WHEN intent.token_hash IS NOT NULL THEN 'REJECT'
                WHEN EXISTS (SELECT 1 FROM password_reset_token WHERE token = ? AND expires_at > ?)
                  THEN 'HASH'
                ELSE 'REJECT'
              END
              FROM (VALUES (?::bytea)) AS candidate(token_hash)
              LEFT JOIN account_password_reset_operation_receipts receipt ON receipt.token_hash = candidate.token_hash
              LEFT JOIN accounts a ON a.id = receipt.account_id
              LEFT JOIN account_password_reset_draft_source_changes intent ON intent.token_hash = candidate.token_hash
              """)) {
        statement.setQueryTimeout(LOOKUP_TIMEOUT_SECONDS);
        var now = LocalDateTime.now();
        statement.setObject(1, now);
        statement.setString(2, token);
        statement.setObject(3, now);
        statement.setBytes(4, HexFormat.of().parseHex(tokenHash));
        try (var result = statement.executeQuery()) {
          return result.next()
              ? PasswordWork.valueOf(result.getString(1))
              : PasswordWork.UNAVAILABLE;
        }
      }
    });
  }

  public Optional<PasswordResetToken> findByToken(String token) {
    return Optional.ofNullable(
        baseSelect().where(PASSWORD_RESET_TOKEN.TOKEN.eq(token)).fetchOne(this::toEntity));
  }

  public PasswordResetToken save(PasswordResetToken entity) {
    Long accountId = entity.getAccount() == null ? null : entity.getAccount().getId();
    if (entity.getId() == null) {
      Long id =
          dsl.insertInto(PASSWORD_RESET_TOKEN)
              .set(PASSWORD_RESET_TOKEN.ACCOUNT_ID, accountId)
              .set(PASSWORD_RESET_TOKEN.TOKEN, entity.getToken())
              .set(PASSWORD_RESET_TOKEN.EXPIRES_AT, entity.getExpiresAt())
              .returningResult(PASSWORD_RESET_TOKEN.ID)
              .fetchOne(PASSWORD_RESET_TOKEN.ID);
      entity.setId(id);
      return entity;
    }
    int updated =
        dsl.update(PASSWORD_RESET_TOKEN)
            .set(PASSWORD_RESET_TOKEN.ACCOUNT_ID, accountId)
            .set(PASSWORD_RESET_TOKEN.TOKEN, entity.getToken())
            .set(PASSWORD_RESET_TOKEN.EXPIRES_AT, entity.getExpiresAt())
            .where(PASSWORD_RESET_TOKEN.ID.eq(entity.getId()))
            .execute();
    if (updated != 1) {
      throw JooqAccountRepositorySupport.staleWrite("password_reset_token", entity.getId());
    }
    return entity;
  }

  public void delete(PasswordResetToken entity) {
    if (entity != null && entity.getId() != null) {
      dsl.deleteFrom(PASSWORD_RESET_TOKEN)
          .where(PASSWORD_RESET_TOKEN.ID.eq(entity.getId()))
          .execute();
    }
  }

  /** Atomically consumes the exact still-valid token row under the caller's owner transaction. */
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean consumeIfUnexpired(PasswordResetToken token, LocalDateTime capturedNow) {
    if (token == null || token.getId() == null || capturedNow == null) {
      return false;
    }
    return dsl.deleteFrom(PASSWORD_RESET_TOKEN)
            .where(
                PASSWORD_RESET_TOKEN
                    .ID
                    .eq(token.getId())
                    .and(PASSWORD_RESET_TOKEN.TOKEN.eq(token.getToken()))
                    .and(
                        PASSWORD_RESET_TOKEN.ACCOUNT_ID.eq(
                            token.getAccount() == null ? null : token.getAccount().getId()))
                    .and(PASSWORD_RESET_TOKEN.EXPIRES_AT.eq(token.getExpiresAt()))
                    .and(PASSWORD_RESET_TOKEN.EXPIRES_AT.gt(capturedNow)))
            .execute()
        == 1;
  }

  /**
   * Removes only the exact original token row after a terminal password-reset source abort. Unlike
   * ordinary consumption, this also removes an expired token; mismatched or absent rows remain
   * untouched for reconciliation.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean deleteExactAfterSourceAbort(
      long tokenId, long accountId, String rawTokenHash, LocalDateTime originalExpiresAt) {
    if (tokenId <= 0L
        || accountId <= 0L
        || rawTokenHash == null
        || !rawTokenHash.matches("[0-9a-f]{64}")
        || originalExpiresAt == null) {
      return false;
    }
    return dsl.execute(
            "DELETE FROM password_reset_token WHERE id = ? AND account_id = ? "
                + "AND expires_at = ? AND encode(sha256(convert_to(token, 'UTF8')), 'hex') = ?",
            tokenId,
            accountId,
            originalExpiresAt,
            rawTokenHash)
        == 1;
  }

  public void deleteByAccountId(Long accountId) {
    dsl.deleteFrom(PASSWORD_RESET_TOKEN)
        .where(PASSWORD_RESET_TOKEN.ACCOUNT_ID.eq(accountId))
        .execute();
  }

  /** Deletes at most {@code batchSize} expired rows in deterministic expiry/id order. */
  public int deleteExpired(LocalDateTime capturedNow, int batchSize) {
    return JooqAccountRepositorySupport.deleteExpired(
        dsl,
        PASSWORD_RESET_TOKEN,
        PASSWORD_RESET_TOKEN.ID,
        PASSWORD_RESET_TOKEN.EXPIRES_AT,
        capturedNow,
        batchSize);
  }

  public Optional<LocalDateTime> findOldestExpiredAt(LocalDateTime capturedNow) {
    return JooqAccountRepositorySupport.findOldestExpiredAt(
        dsl,
        PASSWORD_RESET_TOKEN,
        PASSWORD_RESET_TOKEN.ID,
        PASSWORD_RESET_TOKEN.EXPIRES_AT,
        capturedNow);
  }

  private org.jooq.SelectOnConditionStep<? extends Record> baseSelect() {
    return dsl.select(
            PASSWORD_RESET_TOKEN.ID,
            PASSWORD_RESET_TOKEN.ACCOUNT_ID,
            PASSWORD_RESET_TOKEN.TOKEN,
            PASSWORD_RESET_TOKEN.EXPIRES_AT,
            ACCOUNTS.ID,
            ACCOUNTS.USERNAME,
            ACCOUNTS.EMAIL,
            ACCOUNTS.PASSWORD_HASH,
            ACCOUNTS.ROLE,
            ACCOUNTS.EMAIL_VERIFIED,
            ACCOUNTS.LOGIN_AUTH_MODES)
        .from(PASSWORD_RESET_TOKEN)
        .join(ACCOUNTS)
        .on(PASSWORD_RESET_TOKEN.ACCOUNT_ID.eq(ACCOUNTS.ID));
  }

  private PasswordResetToken toEntity(Record record) {
    PasswordResetToken token = new PasswordResetToken();
    token.setId(record.get(PASSWORD_RESET_TOKEN.ID));
    token.setAccount(
        JooqAccountRepositorySupport.partialAccount(
            record.get(ACCOUNTS.ID),
            record.get(ACCOUNTS.USERNAME),
            record.get(ACCOUNTS.EMAIL),
            record.get(ACCOUNTS.PASSWORD_HASH),
            record.get(ACCOUNTS.ROLE),
            record.get(ACCOUNTS.EMAIL_VERIFIED),
            record.get(ACCOUNTS.LOGIN_AUTH_MODES)));
    token.setToken(record.get(PASSWORD_RESET_TOKEN.TOKEN));
    token.setExpiresAt(record.get(PASSWORD_RESET_TOKEN.EXPIRES_AT));
    return token;
  }
}
