package net.firedevops.firemud.common.authoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DevOperatorActionTest {
  private static final UUID OP = UUID.fromString("10000000-0000-4000-8000-000000000001");
  private static final UUID TARGET = UUID.fromString("10000000-0000-4000-8000-000000000002");
  private static final UUID CREATION = UUID.fromString("10000000-0000-4000-8000-000000000003");
  private static final UUID TENANT = UUID.fromString("10000000-0000-4000-8000-000000000004");
  private static final UUID CREATOR = UUID.fromString("10000000-0000-4000-8000-000000000005");
  private static final String RECEIPT = "sha256:" + "a".repeat(64);
  private static final byte[] REQUEST = "actual canonical request".getBytes(StandardCharsets.UTF_8);

  @Test
  void exactActionAndGrantBindDistinctModeIdentityAndCanonicalRequest() {
    var action =
        new DevOperatorAction(
            DevOperatorAction.Kind.CREATE_DRAFT,
            OP,
            TARGET,
            CREATION,
            TENANT,
            CREATOR,
            null,
            null,
            RECEIPT,
            DevOperatorAction.sha256(REQUEST));
    action.requireRequestBytes(REQUEST);
    assertThatThrownBy(() -> action.requireRequestBytes(new byte[] {1}))
        .isInstanceOf(IllegalArgumentException.class);
    var assignment =
        new DevOperatorAction(
            DevOperatorAction.Kind.ASSIGN_PRESEEDED,
            OP,
            TARGET,
            CREATION,
            TENANT,
            CREATOR,
            CREATOR,
            UUID.randomUUID(),
            RECEIPT,
            action.requestDigest());
    assertThat(assignment.digest()).isNotEqualTo(action.digest());
    var token = UUID.randomUUID();
    var grant = new DevOperatorGrant(action, token, RECEIPT, 3000);
    assertThat(grant.digest())
        .isNotEqualTo(new DevOperatorGrant(action, token, RECEIPT, 3001).digest());
    assertThatThrownBy(() ->
            new DevOperatorAction(
                DevOperatorAction.Kind.CREATE_DRAFT,
                OP,
                OP,
                CREATION,
                TENANT,
                CREATOR,
                null,
                null,
                RECEIPT,
                action.requestDigest()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            new DevOperatorAction(
                DevOperatorAction.Kind.ASSIGN_PRESEEDED,
                OP,
                TARGET,
                CREATION,
                TENANT,
                CREATOR,
                null,
                null,
                RECEIPT,
                action.requestDigest()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new DevOperatorGrant(action, token, RECEIPT, 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new DevOperatorCustody(grant, DevOperatorCustody.Outcome.HELD, RECEIPT))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new DevOperatorTerminal(action, DevOperatorCustody.Outcome.HELD, REQUEST))
        .isInstanceOf(IllegalArgumentException.class);
    var terminal = new DevOperatorTerminal(action, DevOperatorCustody.Outcome.COMMITTED, REQUEST);
    byte[] exposed = terminal.receiptBytes();
    exposed[0] ^= 1;
    assertThat(terminal.receiptBytes()).isEqualTo(REQUEST);
    assertThat(terminal.receiptDigest()).isEqualTo(action.requestDigest());
  }
}
