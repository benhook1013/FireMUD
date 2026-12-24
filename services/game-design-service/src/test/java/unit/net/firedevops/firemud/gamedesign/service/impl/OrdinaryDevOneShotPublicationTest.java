package net.firedevops.firemud.gamedesign.service.impl;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import org.junit.jupiter.api.Test;

/** The settlement comparison and opt-in only; the owners' order is proved with real databases. */
class OrdinaryDevOneShotPublicationTest {
  private static final byte[] TERMINAL = bytes("terminal");

  @Test
  void existsOnlyInTheEnabledPlayableDevInstallation() {
    assertThatThrownBy(() ->
            new OrdinaryDevOneShotPublication(
                false, "playable-dev", null, null, null, null, null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            new OrdinaryDevOneShotPublication(true, "prod", null, null, null, null, null, null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void bothOwnersMustHaveSettledThisExactTerminalAndOutcome() {
    assertThatCode(() -> check(TERMINAL, "PUBLISHED", TERMINAL, true)).doesNotThrowAnyException();
    assertThatCode(() -> check(TERMINAL, "ABORTED", TERMINAL, false)).doesNotThrowAnyException();

    byte[] other = bytes("other");
    assertThatThrownBy(() -> check(other, "PUBLISHED", TERMINAL, true))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> check(TERMINAL, "PUBLISHED", other, true))
        .isInstanceOf(IllegalStateException.class);
    // Matching each other is not enough.
    assertThatThrownBy(() -> check(other, "PUBLISHED", other, true))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> check(TERMINAL, "ABORTED", TERMINAL, true))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> check(TERMINAL, "PUBLISHED", TERMINAL, false))
        .isInstanceOf(IllegalStateException.class);
  }

  private static void check(
      byte[] gameDesign, String worldOutcome, byte[] world, boolean published) {
    var receipt = new ByteArrayOutputStream();
    DraftAuthorizationFenceBinding.frame(receipt, "account-selected-publication-settlement/v1");
    DraftAuthorizationFenceBinding.frame(receipt, bytes("account"));
    DraftAuthorizationFenceBinding.frame(receipt, bytes("operation"));
    DraftAuthorizationFenceBinding.frame(receipt, gameDesign);
    DraftAuthorizationFenceBinding.frame(receipt, worldOutcome);
    DraftAuthorizationFenceBinding.frame(receipt, world);
    OrdinaryDevOneShotPublication.requireSameTerminal(receipt.toByteArray(), TERMINAL, published);
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }
}
