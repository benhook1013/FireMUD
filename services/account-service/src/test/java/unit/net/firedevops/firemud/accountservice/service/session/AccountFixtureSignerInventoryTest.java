package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.function.Consumer;
import net.firedevops.firemud.accountservice.service.session.AccountJwtValidatorInventorySource.InventoryUnavailableException;
import net.firedevops.firemud.accountservice.service.session.AccountJwtValidatorInventorySource.OwnedSigner;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

class AccountFixtureSignerInventoryTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  void retainsTheExactOwnedAccountFixtureSignerMount() {
    ObjectNode spec = accountPodSpec();

    AccountJwtValidatorInventorySource.rejectSigningMaterialPodSpec(
        spec, OwnedSigner.FIXTURE_CLAIM);

    assertThatThrownBy(() ->
            AccountJwtValidatorInventorySource.rejectSigningMaterialPodSpec(spec, OwnedSigner.NONE))
        .isInstanceOf(InventoryUnavailableException.class);
  }

  @Test
  void requiresTheExactOwnerAndReadOnlyMount() {
    ObjectNode spec = accountPodSpec();
    spec.put("serviceAccountName", "game-session-service");
    assertInvalid(spec);

    spec.put("serviceAccountName", "account-service");
    ObjectNode mount = (ObjectNode) spec.path("containers").path(0).path("volumeMounts").path(0);
    mount.put("readOnly", false);
    assertInvalid(spec);

    mount.put("readOnly", true);
    mount.put("mountPath", "/unrelated");
    assertInvalid(spec);
  }

  @Test
  void requiresReadOnlyOnTheOwnedClaimSource() {
    ObjectNode spec = accountPodSpec();
    ObjectNode claim = (ObjectNode) spec.path("volumes").path(0).path("persistentVolumeClaim");
    claim.remove("readOnly");
    assertInvalid(spec);
    claim.put("readOnly", false);
    assertInvalid(spec);
  }

  @Test
  void theFirstWalkPermitsOnlyAccountsExactSignerSecret() {
    ObjectNode original = secretPodSpec();
    AccountJwtValidatorInventorySource.rejectSigningMaterialPodSpec(
        original, OwnedSigner.SIGNER_SECRET);
    for (var other : new OwnedSigner[] {OwnedSigner.NONE, OwnedSigner.FIXTURE_CLAIM}) {
      assertRefused(original, other);
    }
    assertRefused(accountPodSpec(), OwnedSigner.SIGNER_SECRET);

    List<Consumer<ObjectNode>> changes =
        List.of(
            spec -> spec.put("serviceAccountName", "game-session-service"),
            spec -> volume(spec).put("name", "renamed"),
            spec -> secret(spec).put("secretName", "other"),
            spec -> secret(spec).put("defaultMode", 0444),
            spec -> secret(spec).put("optional", true),
            spec -> mount(spec).put("readOnly", false),
            spec -> mount(spec).put("subPath", "current.key"),
            spec -> mount(spec).put("mountPath", "/elsewhere"),
            spec -> ((ArrayNode) spec.get("volumes")).add(volume(spec).deepCopy()),
            spec ->
                spec.putArray("initContainers")
                    .addObject()
                    .put("name", "protected-files")
                    .putArray("volumeMounts")
                    .add(mount(spec).deepCopy()));
    for (var change : changes) {
      ObjectNode spec = original.deepCopy();
      change.accept(spec);
      assertRefused(spec, OwnedSigner.SIGNER_SECRET);
    }
  }

  private static ObjectNode volume(ObjectNode spec) {
    return (ObjectNode) spec.path("volumes").path(0);
  }

  private static ObjectNode secret(ObjectNode spec) {
    return (ObjectNode) volume(spec).path("secret");
  }

  private static ObjectNode mount(ObjectNode spec) {
    return (ObjectNode) spec.path("containers").path(0).path("volumeMounts").path(0);
  }

  private static void assertRefused(ObjectNode spec, OwnedSigner permitted) {
    assertThatThrownBy(
            () -> AccountJwtValidatorInventorySource.rejectSigningMaterialPodSpec(spec, permitted))
        .isInstanceOf(InventoryUnavailableException.class);
  }

  private static ObjectNode secretPodSpec() {
    return (ObjectNode)
        JSON.readTree(
            """
            {
              "serviceAccountName": "account-service",
              "containers": [{
                "name": "account-service",
                "volumeMounts": [{
                  "name": "jwt-signing-keys",
                  "mountPath": "/var/run/secrets/firemud/jwt",
                  "readOnly": true
                }]
              }],
              "volumes": [{
                "name": "jwt-signing-keys",
                "secret": {"secretName": "jwt-signing-keys", "defaultMode": 288}
              }]
            }
            """);
  }

  private static void assertInvalid(ObjectNode spec) {
    assertThatThrownBy(() ->
            AccountJwtValidatorInventorySource.rejectSigningMaterialPodSpec(
                spec, OwnedSigner.FIXTURE_CLAIM))
        .isInstanceOf(InventoryUnavailableException.class);
  }

  private static ObjectNode accountPodSpec() {
    return (ObjectNode)
        JSON.readTree(
            """
            {
              "serviceAccountName": "account-service",
              "containers": [{
                "name": "account-service",
                "volumeMounts": [{
                  "name": "signer",
                  "mountPath": "/var/run/secrets/firemud/jwt",
                  "readOnly": true
                }]
              }],
              "volumes": [{
                "name": "signer",
                "persistentVolumeClaim": {"claimName": "pre-v1-jwt-secret", "readOnly": true}
              }]
            }
            """);
  }
}
