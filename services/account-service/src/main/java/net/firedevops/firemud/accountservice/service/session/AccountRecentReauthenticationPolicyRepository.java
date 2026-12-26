package net.firedevops.firemud.accountservice.service.session;

import java.util.List;
import java.util.Objects;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceEvidence;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Reads the exact current, versioned platform and deployment policy source rows. */
public final class AccountRecentReauthenticationPolicyRepository {
  private final DSLContext dsl;

  public AccountRecentReauthenticationPolicyRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl, "Account policy SQL source is required");
  }

  /**
   * Locks both current policy pointers through the caller's owner transaction. Missing or malformed
   * current policy is unavailable; there is no caller-side merge, default, or fallback.
   */
  public AccountRecentReauthenticationPolicy.Effective resolveCurrentForGameCreation() {
    return resolveCurrentSourcesForGameCreation().effectivePolicy();
  }

  /**
   * Records the first policy of a new installation; an existing current policy is never changed.
   */
  public void installInitialForGameCreation() {
    requireTransaction();
    // Two new pods can start together: the second waits here and then finds the first one's policy.
    dsl.fetch(
        "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
        "account_recent_reauthentication_policy_current");
    if (dsl.fetchOne("SELECT 1 FROM account_recent_reauthentication_policy_current LIMIT 1")
        != null) {
      return;
    }
    long age = AccountRecentReauthenticationPolicy.PLATFORM_RECENT_AGE_MAX_SECONDS;
    long skew = AccountRecentReauthenticationPolicy.PLATFORM_CLOCK_SKEW_MAX_SECONDS;
    dsl.execute(
        "INSERT INTO account_recent_reauthentication_policy_values "
            + "(policy_scope, policy_version, recent_age_seconds, max_clock_skew_seconds) "
            + "VALUES ('PLATFORM', 1, ?, ?), ('DEPLOYMENT', 1, ?, ?)",
        age,
        skew,
        age,
        skew);
    dsl.execute(
        "INSERT INTO account_recent_reauthentication_policy_current "
            + "(policy_scope, policy_version) VALUES ('PLATFORM', 1), ('DEPLOYMENT', 1)");
  }

  /** Resolves the exact current policy and its immutable source participation values. */
  public CurrentSourcesForGameCreation resolveCurrentSourcesForGameCreation() {
    requireTransaction();
    Record row =
        dsl.fetchOne(
            "SELECT platform.policy_version AS platform_version, "
                + "platform.recent_age_seconds AS platform_age, "
                + "platform.max_clock_skew_seconds AS platform_skew, "
                + "deployment.policy_version AS deployment_version, "
                + "deployment.recent_age_seconds AS deployment_age, "
                + "deployment.max_clock_skew_seconds AS deployment_skew "
                + "FROM account_recent_reauthentication_policy_current AS platform_current "
                + "JOIN account_recent_reauthentication_policy_values AS platform "
                + "ON platform.policy_scope = platform_current.policy_scope "
                + "AND platform.policy_version = platform_current.policy_version "
                + "CROSS JOIN account_recent_reauthentication_policy_current AS deployment_current "
                + "JOIN account_recent_reauthentication_policy_values AS deployment "
                + "ON deployment.policy_scope = deployment_current.policy_scope "
                + "AND deployment.policy_version = deployment_current.policy_version "
                + "WHERE platform_current.policy_scope = 'PLATFORM' "
                + "AND deployment_current.policy_scope = 'DEPLOYMENT' "
                + "FOR SHARE OF platform_current, deployment_current");
    if (row == null) {
      throw unavailable();
    }
    try {
      var platform =
          new AccountRecentReauthenticationPolicy.PlatformValue(
              requiredPositive(row, "platform_version"),
              requiredPositive(row, "platform_age"),
              requiredNonnegative(row, "platform_skew"));
      var deployment =
          new AccountRecentReauthenticationPolicy.DeploymentValue(
              requiredPositive(row, "deployment_version"),
              requiredPositive(row, "deployment_age"),
              requiredNonnegative(row, "deployment_skew"));
      var effective = AccountRecentReauthenticationPolicy.resolve(platform, deployment);
      return new CurrentSourcesForGameCreation(
          effective, AccountRecentReauthenticationPolicy.sourceEvidence(platform, deployment));
    } catch (IllegalArgumentException | IllegalStateException malformed) {
      throw unavailable();
    }
  }

  /**
   * Billing has distinct retained policy rows; game-creation evidence cannot authorize a charge.
   */
  public AccountRecentReauthenticationPolicy.Effective resolveCurrentForPurpose(String purpose) {
    if (AccountRecentReauthenticationPolicy.PURPOSE.equals(purpose)) {
      return resolveCurrentForGameCreation();
    }
    if (!AccountRecentReauthenticationPolicy.BILLING_PURPOSE.equals(purpose)) {
      throw unavailable();
    }
    requireTransaction();
    Record row =
        dsl.fetchOne(
            "SELECT p.policy_version AS platform_version, p.recent_age_seconds AS platform_age, "
                + "p.max_clock_skew_seconds AS platform_skew, d.policy_version AS deployment_version, "
                + "d.recent_age_seconds AS deployment_age, d.max_clock_skew_seconds AS deployment_skew "
                + "FROM account_billing_reauthentication_policy_current pc "
                + "JOIN account_billing_reauthentication_policy_values p USING (policy_scope, policy_version) "
                + "CROSS JOIN account_billing_reauthentication_policy_current dc "
                + "JOIN account_billing_reauthentication_policy_values d ON d.policy_scope = dc.policy_scope AND d.policy_version = dc.policy_version "
                + "WHERE pc.policy_scope = 'PLATFORM' AND dc.policy_scope = 'DEPLOYMENT' FOR SHARE OF pc, dc");
    if (row == null) throw unavailable();
    return AccountRecentReauthenticationPolicy.resolve(
        purpose,
        new AccountRecentReauthenticationPolicy.PlatformValue(
            requiredPositive(row, "platform_version"),
            requiredPositive(row, "platform_age"),
            requiredNonnegative(row, "platform_skew")),
        new AccountRecentReauthenticationPolicy.DeploymentValue(
            requiredPositive(row, "deployment_version"),
            requiredPositive(row, "deployment_age"),
            requiredNonnegative(row, "deployment_skew")));
  }

  public record CurrentSourcesForGameCreation(
      AccountRecentReauthenticationPolicy.Effective effectivePolicy, List<SourceEvidence> sources) {
    public CurrentSourcesForGameCreation {
      Objects.requireNonNull(
          effectivePolicy, "Current Account reauthentication policy is required");
      sources = List.copyOf(Objects.requireNonNull(sources, "Current policy sources are required"));
      List<String> sourceKeys = sources.stream().map(SourceEvidence::key).toList();
      if (!sourceKeys.equals(
          List.of(
              "RECENT_REAUTH_POLICY:SELF_SERVICE_GAME_CREATION/DEPLOYMENT",
              "RECENT_REAUTH_POLICY:SELF_SERVICE_GAME_CREATION/PLATFORM"))) {
        throw new IllegalArgumentException(
            "Exact current Account reauthentication sources required");
      }
    }

    @Override
    public List<SourceEvidence> sources() {
      return List.copyOf(sources);
    }
  }

  private static long requiredPositive(Record row, String field) {
    Long value = row.get(field, Long.class);
    if (value == null || value <= 0L) {
      throw unavailable();
    }
    return value;
  }

  private static long requiredNonnegative(Record row, String field) {
    Long value = row.get(field, Long.class);
    if (value == null || value < 0L) {
      throw unavailable();
    }
    return value;
  }

  private static void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Current Account policy requires an owner transaction");
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Current Account reauthentication policy is unavailable");
  }
}
