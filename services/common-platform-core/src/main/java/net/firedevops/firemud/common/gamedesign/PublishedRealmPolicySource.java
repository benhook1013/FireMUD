package net.firedevops.firemud.common.gamedesign;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * The realm policies one publication captured. It names their commit only by digest, because a
 * player's entry reads this and the commit itself grows with the world.
 */
public record PublishedRealmPolicySource(
    String bindingDigest, String sourceEpoch, List<RealmPolicySource.Policy> policies) {
  public static final String SCHEMA = "game-design-published-realm-policy-source/v1";

  public PublishedRealmPolicySource {
    if (bindingDigest == null
        || !bindingDigest.matches("sha256:[0-9a-f]{64}")
        || sourceEpoch == null
        || !sourceEpoch.matches("0|[1-9][0-9]*")) {
      throw new IllegalArgumentException("Exact source commit digest and canonical epoch required");
    }
    policies = List.copyOf(RealmPolicySource.draftOrdered(policies));
  }

  public byte[] canonicalBytes() {
    return RealmPolicySource.canonical(
            Map.of(
                "schema",
                SCHEMA,
                "bindingDigest",
                bindingDigest,
                "sourceEpoch",
                sourceEpoch,
                "policies",
                RealmPolicySource.tree(RealmPolicySource.policiesJson(policies))))
        .getBytes(StandardCharsets.UTF_8);
  }

  public static PublishedRealmPolicySource fromStored(String json) {
    var node = RealmPolicySource.tree(json);
    RealmPolicySource.fields(node, "schema", "bindingDigest", "sourceEpoch", "policies");
    if (!SCHEMA.equals(RealmPolicySource.text(node, "schema"))) {
      throw new IllegalArgumentException("Unsupported published policy source schema");
    }
    var result =
        new PublishedRealmPolicySource(
            RealmPolicySource.text(node, "bindingDigest"),
            RealmPolicySource.text(node, "sourceEpoch"),
            RealmPolicySource.policiesFromStored(node.get("policies").toString()));
    if (!java.util.Arrays.equals(result.canonicalBytes(), json.getBytes(StandardCharsets.UTF_8))) {
      throw new IllegalArgumentException("Published policy source bytes changed");
    }
    return result;
  }
}
