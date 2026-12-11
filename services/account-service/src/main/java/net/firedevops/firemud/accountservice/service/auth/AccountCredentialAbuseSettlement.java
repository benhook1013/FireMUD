package net.firedevops.firemud.accountservice.service.auth;

import java.time.Duration;
import java.util.List;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.PreparedAdmission;

/** Replay-independent, immutable and opaque facts of one admitted window. */
public record AccountCredentialAbuseSettlement(
    String scope,
    String keyId,
    long windowStartMillis,
    long windowMillis,
    long ttlMillis,
    long maximumSignalSkewMillis,
    long decisionTimeoutMillis,
    long maximumActiveSubjects,
    long maximumMemoryBytes,
    long maximumBucketMemoryBytes,
    long maximumCounter,
    long maximumAdmissionsPerWindow,
    StoredBuckets buckets) {
  private static final long MAX = AccountCredentialAbusePolicy.MAX_EXACT_REDIS_INTEGER;

  public AccountCredentialAbuseSettlement {
    if (!identifier(scope)
        || !identifier(keyId)
        || windowStartMillis < 0
        || windowStartMillis > MAX
        || !positive(windowMillis)
        || !positive(ttlMillis)
        || ttlMillis < windowMillis
        || windowStartMillis % windowMillis != 0
        || !positive(maximumSignalSkewMillis)
        || maximumSignalSkewMillis >= windowMillis
        || !positive(decisionTimeoutMillis)
        || decisionTimeoutMillis > maximumSignalSkewMillis
        || !positive(maximumActiveSubjects)
        || !positive(maximumMemoryBytes)
        || !positive(maximumBucketMemoryBytes)
        || maximumBucketMemoryBytes >= maximumMemoryBytes
        || !positive(maximumCounter)
        || !positive(maximumAdmissionsPerWindow)
        || maximumAdmissionsPerWindow > maximumCounter
        || buckets == null
        || buckets.pressure() == null
        || buckets.expiryEpochMillis() != Math.addExact(windowStartMillis, ttlMillis)) {
      throw invalid();
    }
    Duration.ofMillis(decisionTimeoutMillis).toNanos();
    long window = windowStartMillis / windowMillis;
    if (!buckets
            .pressure()
            .equals(
                AccountCredentialAbuseSubjectKeys.PREFIX
                    + "pressure:"
                    + scope
                    + ":"
                    + keyId
                    + ":"
                    + window)
        || !validSubject(
            buckets.sourceKey(), buckets.sourceWitness(), "source", scope, keyId, window)
        || !validSubject(
            buckets.candidateKey(),
            buckets.candidateWitness(),
            "candidate",
            scope,
            keyId,
            window)) {
      throw invalid();
    }
  }

  public static AccountCredentialAbuseSettlement capture(PreparedAdmission prepared) {
    var policy = prepared.policy();
    return new AccountCredentialAbuseSettlement(
        policy.scope(),
        prepared.keyId(),
        prepared.windowStartMillis(),
        policy.window().toMillis(),
        policy.timeToLive().toMillis(),
        policy.maximumSignalSkew().toMillis(),
        policy.decisionTimeout().toMillis(),
        policy.maximumActiveSubjects(),
        policy.maximumMemoryBytes(),
        policy.maximumBucketMemoryBytes(),
        policy.maximumCounter(),
        policy.maximumAdmissionsPerWindow(),
        new StoredBuckets(
            prepared.buckets().source().redisKey(),
            prepared.buckets().source().collisionWitness(),
            prepared.buckets().candidate().redisKey(),
            prepared.buckets().candidate().collisionWitness(),
            prepared.buckets().pressure(),
            prepared.buckets().expiryEpochMillis()));
  }

  public String encode() {
    return String.join(
        "\n",
        List.of(
            "1",
            scope,
            keyId,
            Long.toString(windowStartMillis),
            Long.toString(windowMillis),
            Long.toString(ttlMillis),
            Long.toString(maximumSignalSkewMillis),
            Long.toString(decisionTimeoutMillis),
            Long.toString(maximumActiveSubjects),
            Long.toString(maximumMemoryBytes),
            Long.toString(maximumBucketMemoryBytes),
            Long.toString(maximumCounter),
            Long.toString(maximumAdmissionsPerWindow),
            buckets.sourceKey(),
            buckets.sourceWitness(),
            buckets.candidateKey(),
            buckets.candidateWitness(),
            buckets.pressure(),
            Long.toString(buckets.expiryEpochMillis())));
  }

  public static AccountCredentialAbuseSettlement decode(String encoded) {
    if (encoded == null || encoded.length() > 4096) throw invalid();
    String[] field = encoded.split("\n", -1);
    if (field.length != 19 || !field[0].equals("1")) throw invalid();
    return new AccountCredentialAbuseSettlement(
        field[1],
        field[2],
        number(field[3]),
        number(field[4]),
        number(field[5]),
        number(field[6]),
        number(field[7]),
        number(field[8]),
        number(field[9]),
        number(field[10]),
        number(field[11]),
        number(field[12]),
        new StoredBuckets(
            field[13], field[14], field[15], field[16], field[17], number(field[18])));
  }

  public String opaqueCandidate() {
    return "rsh-v2-"
        + keyId
        + "-"
        + buckets
            .candidateKey()
            .substring(
                buckets.candidateKey().lastIndexOf(keyId + "-") + keyId.length() + 1,
                buckets.candidateKey().lastIndexOf(':'));
  }

  private static boolean validSubject(
      String key, String witness, String kind, String scope, String keyId, long window) {
    String prefix =
        AccountCredentialAbuseSubjectKeys.PREFIX
            + "subject:"
            + scope
            + ":"
            + kind
            + ":rsh-v2-"
            + keyId
            + "-";
    String suffix = ":" + window;
    return key != null
        && witness != null
        && key.startsWith(prefix)
        && key.endsWith(suffix)
        && key.length() == prefix.length() + 64 + suffix.length()
        && key.substring(prefix.length(), prefix.length() + 64).matches("[0-9a-f]{64}")
        && witness.startsWith("wsh-v2-" + keyId + "-")
        && witness.substring(("wsh-v2-" + keyId + "-").length()).matches("[0-9a-f]{64}");
  }

  public record StoredBuckets(
      String sourceKey,
      String sourceWitness,
      String candidateKey,
      String candidateWitness,
      String pressure,
      long expiryEpochMillis) {
    @Override
    public String toString() {
      return "AccountCredentialAbuseStoredBuckets[redacted]";
    }
  }

  private static long number(String text) {
    if (!text.matches("0|[1-9][0-9]{0,15}")) throw invalid();
    long value = Long.parseLong(text);
    if (value > MAX) throw invalid();
    return value;
  }

  private static boolean identifier(String value) {
    return value != null && value.matches("[a-z0-9][a-z0-9_-]{0,63}");
  }

  private static boolean positive(long value) {
    return value > 0 && value <= MAX;
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Invalid credential settlement facts");
  }

  @Override
  public String toString() {
    return "AccountCredentialAbuseSettlement[redacted]";
  }
}
