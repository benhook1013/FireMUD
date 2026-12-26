package net.firedevops.firemud.accountservice.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import net.firedevops.firemud.accountservice.config.AccountJwtValidatorInventoryBinding.ValidatorExpectation;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The first-walk install tool's own files, as test-first-walk-install.py keeps them current, must
 * pass Account's real readers.
 */
class AccountFirstWalkSignerTrustFilesTest {
  private static final long WRITTEN_AT = 1_800_000_000L;

  @Test
  void accountReadsEveryTrustFileThatTheInstallToolWrites() throws Exception {
    var files = files();
    var api = AccountJwtJwksApiBinding.parseProtectedBytes(bytes(files, "binding.json"));
    assertThat(api.expectedApiUsername())
        .isEqualTo("system:serviceaccount:playable-dev:account-service");
    assertThat(
            AccountJwtSignerMaterializerTrustBinding.parseProtectedBytes(
                bytes(files, "materializer.properties")))
        .isNotNull();
    assertThat(
            AccountJwtReadinessTrustBinding.parseProtectedBytes(
                bytes(files, "readiness.properties"), WRITTEN_AT))
        .isNotNull();

    var inventory =
        AccountJwtValidatorInventoryBinding.parseProtectedBytes(
            bytes(files, "validator-inventory.json"));
    assertThat(inventory.matchesApiBinding(api)).isTrue();
    assertThat(
            inventory.validators().stream()
                .collect(
                    Collectors.toMap(
                        ValidatorExpectation::validatorId,
                        ValidatorExpectation::canonicalRuntimeConfig)))
        .containsOnlyKeys("account-service", "game-session-service")
        .containsEntry("account-service", files.get("verifier-account-service").stringValue())
        .containsEntry(
            "game-session-service", files.get("verifier-game-session-service").stringValue());
  }

  private static JsonNode files() throws IOException {
    try (var input =
        AccountFirstWalkSignerTrustFilesTest.class.getResourceAsStream(
            "/first-walk-signer-trust.json")) {
      return JsonMapper.builder().build().readTree(input);
    }
  }

  private static byte[] bytes(JsonNode files, String name) {
    return files.get(name).stringValue().getBytes(StandardCharsets.UTF_8);
  }
}
