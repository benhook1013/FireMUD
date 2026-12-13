package net.firedevops.firemud.accountservice.service.auth;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import net.firedevops.firemud.common.redis.contracts.RedisScriptContribution;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.ArgumentSpec;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.CompatibilityLevel;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.HashTagDeclaration;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.KeySpec;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.LossClass;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.MutationEffect;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.OutcomeCategory;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.OutcomeSpec;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.RedisRole;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.ResetSensitivity;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.ScriptCategory;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.SupportedCoexistence;

/** Passive catalog declaration only; it neither provisions an ACL nor activates a Redis client. */
public final class AccountCredentialAbuseRedisScriptContribution
    implements RedisScriptContribution {
  public static final String PRINCIPAL = "account_cache_app";
  public static final String BUCKET_ID = "account-credential-abuse-bucket.v1";
  public static final String ADMISSION_ID = "account-credential-abuse-admission.v1";

  @Override
  public String ownerId() {
    return "account-service";
  }

  @Override
  public Collection<RedisScriptDescriptor> descriptors() {
    return List.of(
        descriptor(
            BUCKET_ID,
            "redis/account_credential_abuse_bucket_v1.lua",
            "e873e02e90a2c08426865c97b1917f4576c3bf3d0c125a9932613f26f65ce948",
            "subject"),
        descriptor(
            ADMISSION_ID,
            "redis/account_credential_abuse_admission_v1.lua",
            "4b24cdda359bfb072f807603af723a5c07e1b634cf1bc0763676916f3a12cfe9",
            "pressure"));
  }

  private static RedisScriptDescriptor descriptor(
      String id, String resource, String digest, String kind) {
    var outcomes = new ArrayList<OutcomeSpec>();
    if (BUCKET_ID.equals(id)) {
      outcomes.add(
          new OutcomeSpec("OBSERVED", OutcomeCategory.SUCCESS, MutationEffect.NON_MUTATING));
    }
    outcomes.add(new OutcomeSpec("APPLIED", OutcomeCategory.SUCCESS, MutationEffect.MUTATING));
    outcomes.add(
        new OutcomeSpec("UNAVAILABLE", OutcomeCategory.DEFERRAL, MutationEffect.NON_MUTATING));
    outcomes.add(
        new OutcomeSpec("CLEANED_UNAVAILABLE", OutcomeCategory.SUCCESS, MutationEffect.MUTATING));
    outcomes.add(
        new OutcomeSpec("ACCOUNTED_UNAVAILABLE", OutcomeCategory.SUCCESS, MutationEffect.MUTATING));
    return new RedisScriptDescriptor(
        id,
        resource,
        digest,
        "account-service",
        PRINCIPAL,
        RedisRole.CACHE_RATE_LIMIT,
        List.of(
            new KeySpec(
                "bucket",
                AccountCredentialAbuseSubjectKeys.PREFIX + kind + ":",
                HashTagDeclaration.NOT_REQUIRED)),
        List.of(
                "now",
                "expiry",
                "signalSkew",
                "keyLimit",
                "memoryLimit",
                "bucketLimit",
                "counterLimit",
                "admissionLimit",
                "operation",
                "witness",
                "windowMillis",
                "ttlMillis")
            .stream()
            .map(ArgumentSpec::new)
            .toList(),
        ScriptCategory.RATE_LIMIT,
        List.copyOf(outcomes),
        ResetSensitivity.NONE,
        LossClass.LOSSY_TIMER_OR_ADVISORY_HINT,
        "Eviction/reset can weaken credential heuristics only. Real-key admission survives lost"
            + " counters. All unavailable outcomes deny new primary authentication; existing"
            + " sessions are unchanged. Mutating unavailable results never constitute an"
            + " authentication success.",
        CompatibilityLevel.COMPATIBLE,
        List.of(new SupportedCoexistence("v1", "v1")),
        null);
  }
}
