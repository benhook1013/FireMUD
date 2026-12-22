package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import net.firedevops.firemud.accountservice.service.session.AccountJwtValidatorInventorySource.InventoryUnavailableException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class AccountFixtureSignerInventoryTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  void retainsTheExactOwnedAccountFixtureSignerMount() {
    ObjectNode spec = accountPodSpec();

    AccountJwtValidatorInventorySource.rejectSigningMaterialPodSpec(spec, true);

    assertThatThrownBy(
            () -> AccountJwtValidatorInventorySource.rejectSigningMaterialPodSpec(spec, false))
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

  private static void assertInvalid(ObjectNode spec) {
    assertThatThrownBy(
            () -> AccountJwtValidatorInventorySource.rejectSigningMaterialPodSpec(spec, true))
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
