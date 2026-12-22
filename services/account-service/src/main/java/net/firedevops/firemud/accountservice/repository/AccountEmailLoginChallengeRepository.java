package net.firedevops.firemud.accountservice.repository;

import static net.firedevops.firemud.accountservice.jooq.Tables.ACCOUNT_EMAIL_LOGIN_CHALLENGE;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.LocalDateTime;
import java.util.Optional;
import net.firedevops.firemud.accountservice.entity.AccountEmailLoginChallenge;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

@Repository
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification = "DSLContext is an internal collaborator")
public class AccountEmailLoginChallengeRepository {
  private final DSLContext dsl;

  public AccountEmailLoginChallengeRepository(DSLContext dsl) {
    this.dsl = dsl;
  }

  public Optional<AccountEmailLoginChallenge> findByAccountId(long accountId) {
    return Optional.ofNullable(
        dsl.selectFrom(ACCOUNT_EMAIL_LOGIN_CHALLENGE)
            .where(ACCOUNT_EMAIL_LOGIN_CHALLENGE.ACCOUNT_ID.eq(accountId))
            .fetchOne(this::toEntity));
  }

  /** Serializes all email-login challenge mutations for one account in the current transaction. */
  public void lockAccountChallenge(long accountId) {
    dsl.fetch("select pg_advisory_xact_lock(?)", accountId);
  }

  /** Billing already holds shared producer locks and must release them on OTP contention. */
  public boolean tryLockAccountChallenge(long accountId) {
    return Boolean.TRUE.equals(
        dsl.fetchSingle("select pg_try_advisory_xact_lock(?)", accountId).get(0, Boolean.class));
  }

  public AccountEmailLoginChallenge save(AccountEmailLoginChallenge entity) {
    if (entity.getId() == null) {
      Long id =
          dsl.insertInto(ACCOUNT_EMAIL_LOGIN_CHALLENGE)
              .set(ACCOUNT_EMAIL_LOGIN_CHALLENGE.ACCOUNT_ID, entity.getAccountId())
              .set(ACCOUNT_EMAIL_LOGIN_CHALLENGE.CODE_HASH, entity.getCodeHash())
              .set(ACCOUNT_EMAIL_LOGIN_CHALLENGE.EXPIRES_AT, entity.getExpiresAt())
              .set(ACCOUNT_EMAIL_LOGIN_CHALLENGE.RESEND_AVAILABLE_AT, entity.getResendAvailableAt())
              .set(
                  ACCOUNT_EMAIL_LOGIN_CHALLENGE.INVALID_ATTEMPT_COUNT,
                  entity.getInvalidAttemptCount())
              .set(ACCOUNT_EMAIL_LOGIN_CHALLENGE.CREATED_AT, entity.getCreatedAt())
              .set(ACCOUNT_EMAIL_LOGIN_CHALLENGE.UPDATED_AT, entity.getUpdatedAt())
              .returningResult(ACCOUNT_EMAIL_LOGIN_CHALLENGE.ID)
              .fetchOne(ACCOUNT_EMAIL_LOGIN_CHALLENGE.ID);
      entity.setId(id);
      return entity;
    }
    int updated =
        dsl.update(ACCOUNT_EMAIL_LOGIN_CHALLENGE)
            .set(ACCOUNT_EMAIL_LOGIN_CHALLENGE.CODE_HASH, entity.getCodeHash())
            .set(ACCOUNT_EMAIL_LOGIN_CHALLENGE.EXPIRES_AT, entity.getExpiresAt())
            .set(ACCOUNT_EMAIL_LOGIN_CHALLENGE.RESEND_AVAILABLE_AT, entity.getResendAvailableAt())
            .set(
                ACCOUNT_EMAIL_LOGIN_CHALLENGE.INVALID_ATTEMPT_COUNT,
                entity.getInvalidAttemptCount())
            .set(ACCOUNT_EMAIL_LOGIN_CHALLENGE.UPDATED_AT, entity.getUpdatedAt())
            .where(ACCOUNT_EMAIL_LOGIN_CHALLENGE.ID.eq(entity.getId()))
            .execute();
    if (updated != 1) {
      throw JooqAccountRepositorySupport.staleWrite(
          "account_email_login_challenge", entity.getId());
    }
    return entity;
  }

  public void delete(AccountEmailLoginChallenge entity) {
    if (entity != null && entity.getId() != null) {
      dsl.deleteFrom(ACCOUNT_EMAIL_LOGIN_CHALLENGE)
          .where(ACCOUNT_EMAIL_LOGIN_CHALLENGE.ID.eq(entity.getId()))
          .execute();
    }
  }

  /** Confirms consumption of the exact challenge despite concurrent expired-row cleanup. */
  public boolean consumeCurrent(AccountEmailLoginChallenge entity) {
    return consumeExact(entity, org.jooq.impl.DSL.noCondition());
  }

  /** Consumes only the still-current, unexpired login challenge for issuance. */
  @org.springframework.transaction.annotation.Transactional(
      propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  public boolean consumeUnexpired(AccountEmailLoginChallenge entity) {
    if (entity == null || entity.getId() == null) return false;
    var row =
        dsl.select(ACCOUNT_EMAIL_LOGIN_CHALLENGE.EXPIRES_AT)
            .from(ACCOUNT_EMAIL_LOGIN_CHALLENGE)
            .where(ACCOUNT_EMAIL_LOGIN_CHALLENGE.ID.eq(entity.getId()))
            .and(ACCOUNT_EMAIL_LOGIN_CHALLENGE.ACCOUNT_ID.eq(entity.getAccountId()))
            .forUpdate()
            .fetchOne();
    return row != null
        && consumeExact(entity, ACCOUNT_EMAIL_LOGIN_CHALLENGE.EXPIRES_AT.gt(LocalDateTime.now()));
  }

  private boolean consumeExact(AccountEmailLoginChallenge entity, org.jooq.Condition extra) {
    return entity != null
        && entity.getId() != null
        && dsl.deleteFrom(ACCOUNT_EMAIL_LOGIN_CHALLENGE)
                .where(ACCOUNT_EMAIL_LOGIN_CHALLENGE.ID.eq(entity.getId()))
                .and(ACCOUNT_EMAIL_LOGIN_CHALLENGE.ACCOUNT_ID.eq(entity.getAccountId()))
                .and(ACCOUNT_EMAIL_LOGIN_CHALLENGE.CODE_HASH.eq(entity.getCodeHash()))
                .and(ACCOUNT_EMAIL_LOGIN_CHALLENGE.EXPIRES_AT.eq(entity.getExpiresAt()))
                .and(extra)
                .execute()
            == 1;
  }

  /** Deletes at most {@code batchSize} expired rows in deterministic expiry/id order. */
  public int deleteExpired(LocalDateTime capturedNow, int batchSize) {
    return JooqAccountRepositorySupport.deleteExpired(
        dsl,
        ACCOUNT_EMAIL_LOGIN_CHALLENGE,
        ACCOUNT_EMAIL_LOGIN_CHALLENGE.ID,
        ACCOUNT_EMAIL_LOGIN_CHALLENGE.EXPIRES_AT,
        capturedNow,
        batchSize);
  }

  public Optional<LocalDateTime> findOldestExpiredAt(LocalDateTime capturedNow) {
    return JooqAccountRepositorySupport.findOldestExpiredAt(
        dsl,
        ACCOUNT_EMAIL_LOGIN_CHALLENGE,
        ACCOUNT_EMAIL_LOGIN_CHALLENGE.ID,
        ACCOUNT_EMAIL_LOGIN_CHALLENGE.EXPIRES_AT,
        capturedNow);
  }

  private AccountEmailLoginChallenge toEntity(
      net.firedevops.firemud.accountservice.jooq.tables.records.AccountEmailLoginChallengeRecord
          record) {
    AccountEmailLoginChallenge entity = new AccountEmailLoginChallenge();
    entity.setId(record.getId());
    entity.setAccountId(record.getAccountId());
    entity.setCodeHash(record.getCodeHash());
    entity.setExpiresAt(record.getExpiresAt());
    entity.setResendAvailableAt(record.getResendAvailableAt());
    entity.setInvalidAttemptCount(record.getInvalidAttemptCount());
    entity.setCreatedAt(record.getCreatedAt());
    entity.setUpdatedAt(record.getUpdatedAt());
    return entity;
  }
}
