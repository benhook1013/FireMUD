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
  void registryCommitConnectionFailureUsesOnlyTheExistingConnectionClassifier() {
    for (String sqlState : new String[] {"08006", "22000"}) {
      var failure =
          new org.springframework.transaction.TransactionSystemException(
              "test commit", new SQLException("test SQL result", sqlState));
      var thrown =
          assertThatThrownBy(() ->
              WorldRuntimeInstallationRegistry.registryStorage(() -> {
                throw failure;
              }));
      if ("08006".equals(sqlState)) {
        thrown
            .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
            .hasCause(failure);
      } else {
        thrown.isSameAs(failure);
      }
    }
  }

  @Test
  void registryTransactionStartAndExplicitShutdownStatesAreUnavailable() {
    var notConnected =
        new org.springframework.transaction.CannotCreateTransactionException("test unavailable");
    assertThatThrownBy(() ->
            WorldRuntimeInstallationRegistry.registryStorage(() -> {
              throw notConnected;
            }))
        .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
        .hasCause(notConnected);

    for (String state : java.util.List.of("57P01", "57P02", "57P03")) {
      var unavailable =
          new org.jooq.exception.DataAccessException("test", new SQLException("test", state));
      assertThatThrownBy(() ->
              WorldRuntimeInstallationRegistry.registryStorage(() -> {
                throw unavailable;
              }))
          .isInstanceOf(WorldRuntimeInstallationRegistry.RegistryUnavailableException.class)
          .hasCause(unavailable);
    }
    for (String state : java.util.List.of("57014", "23514")) {
      var unrelated =
          new org.jooq.exception.DataAccessException("test", new SQLException("test", state));
      assertThatThrownBy(() ->
              WorldRuntimeInstallationRegistry.registryStorage(() -> {
                throw unrelated;
              }))
          .isSameAs(unrelated);
    }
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
