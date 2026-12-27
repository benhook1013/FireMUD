package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import java.util.UUID;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Exercises the actual repository's row-lock boundary without migrating the gameplay schema. */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class CanonicalGameplayAdmittedTeardownLockIntegrationTest {
  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void aHeldBindingFailsItsOwnReadAndLeavesAnotherAdmissionAvailable() throws Exception {
    try (var caller =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var holder =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
      var sql = DSL.using(caller, SQLDialect.POSTGRES);
      sql.execute(
          "CREATE TABLE game_session_canonical_gameplay_binding_inventory"
              + " (transition_id UUID PRIMARY KEY)");
      sql.execute(
          "CREATE FUNCTION gs_admitted_effects_unsettled(UUID) RETURNS BOOLEAN"
              + " LANGUAGE sql STABLE AS 'SELECT false'");
      UUID blocked = UUID.randomUUID();
      UUID other = UUID.randomUUID();
      sql.execute(
          "INSERT INTO game_session_canonical_gameplay_binding_inventory VALUES (?), (?)",
          blocked,
          other);
      holder.setAutoCommit(false);
      DSL.using(holder, SQLDialect.POSTGRES)
          .execute(
              "SELECT 1 FROM game_session_canonical_gameplay_binding_inventory"
                  + " WHERE transition_id = ? FOR UPDATE",
              blocked);

      // An independent statement limit fails a regressed test instead of waiting forever.
      sql.execute("SET statement_timeout = '7s'");
      var owner = new CanonicalGameplayAdmittedTeardownRepository(sql);
      assertThatThrownBy(() -> owner.effectsUnsettled(blocked))
          .isInstanceOfSatisfying(
              DataAccessException.class,
              failure -> assertThat(failure.sqlState()).isEqualTo("55P03"));
      assertThat(owner.effectsUnsettled(other)).isFalse();
      assertThat(sql.fetchSingle("SHOW lock_timeout").get(0, String.class)).isEqualTo("0");

      // A stricter existing timeout must remain, both inside and outside the transaction.
      sql.execute("SET lock_timeout = '100ms'");
      var timeout =
          sql.transactionResult(configuration -> {
            var tx = DSL.using(configuration);
            CanonicalGameplayAdmittedTeardownRepository.boundLockWait(tx);
            return tx.fetchSingle("SHOW lock_timeout").get(0, String.class);
          });
      assertThat(timeout).isEqualTo("100ms");
      assertThat(sql.fetchSingle("SHOW lock_timeout").get(0, String.class)).isEqualTo("100ms");
      holder.rollback();
    }
  }

  @Test
  void expiredDecisionAndCompletionReleaseInventoryClockAfterTransitionLockTimeout()
      throws Exception {
    try (var caller =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var holder =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var independent =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
      var sql = DSL.using(caller, SQLDialect.POSTGRES);
      sql.execute(
          "CREATE TABLE game_session_canonical_binding_inventory_clock"
              + " (singleton_id INTEGER PRIMARY KEY, inventory_revision NUMERIC)");
      sql.execute("INSERT INTO game_session_canonical_binding_inventory_clock VALUES (1, 0)");
      sql.execute(
          "CREATE TABLE game_session_canonical_binding_transition (transition_id UUID PRIMARY KEY)");
      UUID blocked = UUID.randomUUID();
      sql.execute("INSERT INTO game_session_canonical_binding_transition VALUES (?)", blocked);
      holder.setAutoCommit(false);
      DSL.using(holder, SQLDialect.POSTGRES)
          .execute(
              "SELECT 1 FROM game_session_canonical_binding_transition WHERE transition_id=? FOR UPDATE",
              blocked);
      sql.execute("SET statement_timeout = '7s'");
      var owner = new ExpiredGameplayAdmissionSettlementRepository(sql);
      var work = org.mockito.Mockito.mock(ExpiredGameplayAdmissionSettlementRepository.Work.class);
      org.mockito.Mockito.when(work.transitionId()).thenReturn(blocked);
      var unrelated = DSL.using(independent, SQLDialect.POSTGRES);
      unrelated.execute("SET lock_timeout = '100ms'");
      for (Runnable operation :
          java.util.List.<Runnable>of(() -> owner.decide(blocked), () -> owner.complete(work))) {
        assertThatThrownBy(operation::run)
            .isInstanceOfSatisfying(
                DataAccessException.class,
                failure -> assertThat(failure.sqlState()).isEqualTo("55P03"));
        assertThat(
                unrelated
                    .fetchSingle(
                        "SELECT inventory_revision FROM game_session_canonical_binding_inventory_clock"
                            + " WHERE singleton_id=1 FOR UPDATE")
                    .get(0, Integer.class))
            .isZero();
        assertThat(sql.fetchSingle("SHOW lock_timeout").get(0, String.class)).isEqualTo("0");
      }
      holder.rollback();

      // The physical Redis teardown owners load these exact topology mappings before any Redis
      // call. A held inventory clock must also fail their own SQL transaction within five seconds.
      DSL.using(holder, SQLDialect.POSTGRES)
          .execute(
              "SELECT inventory_revision FROM game_session_canonical_binding_inventory_clock"
                  + " WHERE singleton_id=1 FOR UPDATE");
      var tags = new CanonicalGameplayTenantGameplayTagRepository(sql, "playable-dev", 1);
      UUID settlement = UUID.randomUUID();
      for (Runnable operation :
          java.util.List.<Runnable>of(
              () -> tags.assignmentForRetainedCapacityExecution(blocked),
              () -> tags.assignmentForSettledAdmission(blocked, settlement))) {
        assertThatThrownBy(operation::run)
            .isInstanceOfSatisfying(
                DataAccessException.class,
                failure -> assertThat(failure.sqlState()).isEqualTo("55P03"));
        assertThat(sql.fetchSingle("SHOW lock_timeout").get(0, String.class)).isEqualTo("0");
      }
      holder.rollback();
      assertThat(
              unrelated
                  .fetchSingle(
                      "SELECT inventory_revision FROM game_session_canonical_binding_inventory_clock"
                          + " WHERE singleton_id=1 FOR UPDATE")
                  .get(0, Integer.class))
          .isZero();
    }
  }
}
