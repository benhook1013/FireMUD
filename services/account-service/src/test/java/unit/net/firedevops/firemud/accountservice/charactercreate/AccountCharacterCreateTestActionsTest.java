package net.firedevops.firemud.accountservice.charactercreate;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AccountCharacterCreateTestActionsTest {
  @Test
  void intentUsesAllSuppliedSyntheticVectorValues() {
    var account = UUID.fromString("b4000000-0000-4000-8000-000000000002");
    var tenant = UUID.fromString("b1000000-0000-4000-8000-000000000002");
    var expiry = Instant.parse("2027-04-12T01:02:03.123456789Z");
    var intent =
        AccountCharacterCreateTestActions.intent("fixture-staging", account, tenant, expiry);

    assertThat(intent.targetNamespace()).isEqualTo("fixture-staging");
    assertThat(intent.action().target().accountId()).isEqualTo(account.toString());
    assertThat(intent.tenantId()).isEqualTo(tenant);
    assertThat(new String(intent.actionBytes(), StandardCharsets.UTF_8))
        .contains(expiry.toString());
  }
}
