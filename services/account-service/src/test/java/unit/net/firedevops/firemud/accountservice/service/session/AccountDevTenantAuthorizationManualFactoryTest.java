package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import net.firedevops.firemud.account.v1.TenantCreationCurrentAuthorizationReadServiceGrpc;
import org.junit.jupiter.api.Test;

class AccountDevTenantAuthorizationManualFactoryTest {
  @Test
  void exactTenantCurrentReadOnlyAdmitsGameDesignPeer() {
    String method =
        TenantCreationCurrentAuthorizationReadServiceGrpc
            .getResolveCurrentTenantCreationAuthorizationMethod()
            .getFullMethodName();
    String gd = "spiffe://firemud/ns/playable-dev/sa/game-design-service";
    assertThat(AccountDevTenantAuthorizationManualFactory.Guard.allows(method, gd)).isTrue();
    for (String peer :
        new String[] {
          null,
          gd.replace("playable-dev", "dev"),
          gd.replace("game-design-service", "world-management-service"),
          gd.replace("game-design-service", "playable-dev-installation-operator")
        }) {
      assertThat(AccountDevTenantAuthorizationManualFactory.Guard.allows(method, peer)).isFalse();
    }
    assertThat(AccountDevTenantAuthorizationManualFactory.Guard.allows("unknown", gd)).isFalse();
  }

  @Test
  void refusesDisabledOrNonprivateAddressBeforeOwnerConstruction() {
    assertThatThrownBy(() ->
            AccountDevTenantAuthorizationManualFactory.openUnstarted(
                false,
                "playable-dev",
                "127.0.0.1:6565",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            AccountDevTenantAuthorizationManualFactory.openUnstarted(
                true,
                "playable-dev",
                "0.0.0.0:6565",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
