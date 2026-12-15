package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.sql.SQLException;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class WorldRuntimeInstallationRegistryTest {
  @Test
  void registryConnectionLossIsUnavailableWithoutReclassifyingOtherSqlErrors() {
    var lost =
        new org.jooq.exception.DataAccessException(
            "test dependency unavailable", new SQLException("test connection", "08006"));
    assertThatThrownBy(() ->
            WorldRuntimeInstallationRegistry.registryStorage(() -> {
              throw lost;
            }))
        .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
        .hasCause(lost);

    var other =
        new org.jooq.exception.DataAccessException(
            "test dependency other result", new SQLException("test result", "22000"));
    assertThatThrownBy(() ->
            WorldRuntimeInstallationRegistry.registryStorage(() -> {
              throw other;
            }))
        .isSameAs(other);
  }

  @Test
  void unavailableDefaultSourceRefusesPreflightWithoutAnyDatabaseAccess() {
    var dsl = mock(DSLContext.class);
    var transactions = mock(PlatformTransactionManager.class);
    var registry = new WorldRuntimeInstallationRegistry(dsl, transactions, "world", "firemud");

    assertThatThrownBy(() ->
            registry.preflightLaunchOwners(UUID.fromString("88888888-8888-4888-8888-888888888888")))
        .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
        .hasMessage("Protected current-installation source is unavailable");

    verifyNoInteractions(dsl, transactions);
  }
}
