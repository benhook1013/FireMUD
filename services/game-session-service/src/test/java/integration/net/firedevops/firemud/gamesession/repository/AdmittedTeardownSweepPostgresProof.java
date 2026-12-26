package net.firedevops.firemud.gamesession.repository;

import static net.firedevops.firemud.gamesession.repository.AdmittedTeardownSweep.Duty.FINAL;
import static net.firedevops.firemud.gamesession.repository.AdmittedTeardownSweep.Duty.RECEIPT;
import static net.firedevops.firemud.gamesession.repository.AdmittedTeardownSweep.Duty.RELEASE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamesession.repository.AdmittedTeardownSweep.Duty;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * PostgreSQL scheduling proof with controlled projections of the three sources. Actual guarded
 * state changes, including deletion at settlement, run in the Account composition tests.
 */
final class AdmittedTeardownSweepPostgresProof {
  private static final String RETRY = "game_session_admitted_teardown_retry";
  private final DSLContext sql;
  private final CanonicalGameplayAdmittedTeardownRepository claims;

  static void run(DriverManagerDataSource source) throws Exception {
    var db = DSL.using(source, SQLDialect.POSTGRES);
    db.execute("CREATE SCHEMA sweep");
    try {
      db.execute("CREATE TABLE sweep." + RETRY + " (LIKE " + RETRY + " INCLUDING ALL)");
      var scoped = new HikariConfig();
      scoped.setDataSource(source);
      scoped.setSchema("sweep");
      scoped.setMaximumPoolSize(5);
      try (var workers = new HikariDataSource(scoped)) {
        var proof = new AdmittedTeardownSweepPostgresProof(DSL.using(workers, SQLDialect.POSTGRES));
        proof.lockedTransition();
        proof.backlog();
        proof.race();
        proof.crashBeforeCall();
      }
    } finally {
      db.execute("DROP SCHEMA sweep CASCADE");
    }
  }

  private AdmittedTeardownSweepPostgresProof(DSLContext sql) {
    this.sql = sql;
    claims = new CanonicalGameplayAdmittedTeardownRepository(sql);
    sql.execute(
        """
        CREATE TABLE game_session_canonical_binding_transition AS
        SELECT gen_random_uuid() transition_id, i candidate_binding_ref, statement_timestamp() created_at,
               'NEW_BINDING' admission_lease_kind, 'retained' original_new_capacity_execution_digest,
               CASE WHEN i<=80 THEN 'PROVISIONAL' ELSE 'COMMITTED' END status,
               CASE WHEN i%2=0 THEN 100 ELSE 200 END original_new_continuity_expires_at_ms
        FROM generate_series(1,240) i
        """);
    sql.execute(
        """
        CREATE TABLE game_session_original_new_capacity_execution AS
        SELECT transition_id,'AUTHORIZED' status FROM game_session_canonical_binding_transition
        WHERE candidate_binding_ref <= 80
        """);
    sql.execute(
        """
        CREATE TABLE game_session_canonical_gameplay_binding_inventory AS
        SELECT transition_id,candidate_binding_ref binding_ref,
               CASE WHEN candidate_binding_ref <=160 THEN 'ACTIVE' ELSE 'TERMINAL' END lifecycle
        FROM game_session_canonical_binding_transition WHERE candidate_binding_ref>80
        """);
    sql.execute(
        """
        CREATE TABLE game_session_original_new_admitted_logout_intent AS
        SELECT transition_id FROM game_session_canonical_binding_transition
        WHERE candidate_binding_ref>80 AND candidate_binding_ref%2=1
        """);
    sql.execute(
        """
        CREATE TABLE game_session_original_new_admitted_teardown AS
        SELECT transition_id,'TERMINAL' state FROM game_session_canonical_binding_transition
        WHERE candidate_binding_ref>160
        """);
  }

  private void lockedTransition() {
    // The retry row references the transition. Skip a locked parent before the insert can wait.
    UUID first =
        sql.transactionResult(configuration -> {
          UUID locked =
              DSL.using(configuration)
                  .fetchSingle(
                      """
                      SELECT transition_id FROM game_session_canonical_binding_transition
                      WHERE status='PROVISIONAL' ORDER BY created_at, transition_id LIMIT 1 FOR UPDATE
                      """)
                  .get(0, UUID.class);
          assertThat(claims.claim(FINAL, 100, Set.of())).isNotNull().isNotEqualTo(locked);
          return locked;
        });
    assertThat(claims.claim(FINAL, 100, Set.of())).isEqualTo(first);
    sql.execute("DELETE FROM " + RETRY);
  }

  private void backlog() {
    var seen = new ArrayList<UUID>();
    var sweep =
        new AdmittedTeardownSweep(
            duty -> claims.claim(duty, 100, Set.of()),
            (duty, id) -> {
              seen.add(id);
              return false;
            },
            Duration.ofSeconds(4));
    assertThat(sweep.run()).isEqualTo(64);
    for (Duty duty : Duty.values()) {
      assertThat(
              sql.fetchSingle("SELECT count(*) FROM " + RETRY + " WHERE duty=?", duty.name())
                  .get(0, Integer.class))
          .isEqualTo(duty.limit);
    }
    assertThat(sweep.run()).isEqualTo(64);
    assertThat(seen).hasSize(128).doesNotHaveDuplicates();
    assertThat(
            sql.fetchSingle("SELECT count(*) FROM " + RETRY + " WHERE attempts<>1")
                .get(0, Integer.class))
        .isZero();
    sql.execute("DELETE FROM " + RETRY);
  }

  private void race() throws Exception {
    var first = new CountDownLatch(1);
    var proceed = new CountDownLatch(1);
    Set<UUID> seen = ConcurrentHashMap.newKeySet();
    var other = new CanonicalGameplayAdmittedTeardownRepository(sql);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var one =
          pool.submit(() -> {
            var sweep =
                new AdmittedTeardownSweep(
                    duty -> claims.claim(duty, 100, Set.of()),
                    (duty, id) -> {
                      assertThat(seen.add(id)).isTrue();
                      if (first.getCount() > 0) {
                        first.countDown();
                        try {
                          assertThat(proceed.await(5, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException stopped) {
                          throw new AssertionError(stopped);
                        }
                      }
                      return false;
                    },
                    Duration.ofSeconds(10));
            return sweep.run();
          });
      try {
        assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
        // Another connection can lock both the claimed source and retry during the callback.
        sql.transaction(configuration -> {
          var tx = DSL.using(configuration);
          assertThat(
                  tx.fetch(
                      """
                      SELECT * FROM game_session_canonical_gameplay_binding_inventory b
                      JOIN game_session_admitted_teardown_retry r USING (transition_id)
                      FOR UPDATE NOWAIT
                      """))
              .hasSize(1);
          assertThatThrownBy(() ->
                  new CanonicalGameplayAdmittedTeardownRepository(tx).claim(RELEASE, 100, Set.of()))
              .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
        });
        var two =
            pool.submit(() ->
                new AdmittedTeardownSweep(
                        duty -> other.claim(duty, 100, Set.of()),
                        (duty, id) -> {
                          assertThat(seen.add(id)).isTrue();
                          return false;
                        },
                        Duration.ofSeconds(4))
                    .run());
        assertThat(two.get(5, TimeUnit.SECONDS)).isEqualTo(64);
      } finally {
        proceed.countDown();
      }
      assertThat(one.get(5, TimeUnit.SECONDS)).isEqualTo(64);
    }
    assertThat(seen).hasSize(128);
    sql.execute("DELETE FROM " + RETRY);
  }

  private void crashBeforeCall() {
    var replacement = new CanonicalGameplayAdmittedTeardownRepository(sql);
    for (Duty duty : List.of(FINAL, RELEASE, RECEIPT)) {
      Set<UUID> held = new HashSet<>();
      for (int i = 0; i < 80; i++) {
        UUID id = claims.claim(duty, 100, Set.of());
        assertThat(id).isNotNull();
        assertThat(held.add(id)).isTrue();
      }
      assertThat(replacement.claim(duty, 100, Set.of())).isNull();
      UUID interrupted = held.iterator().next();
      int seconds = duty == RECEIPT ? 60 : 30;
      for (int attempt = 1; attempt <= 6; attempt++) {
        var row =
            sql.fetchSingle(
                "SELECT attempts,extract(epoch FROM next_try_at-clock_timestamp()) FROM "
                    + RETRY
                    + " WHERE transition_id=?",
                interrupted);
        assertThat(row.get(0, Integer.class)).isEqualTo(Math.min(attempt, 5));
        assertThat(row.get(1, Double.class)).isBetween(seconds - 10.0, (double) seconds);
        sql.execute(
            "UPDATE " + RETRY + " SET next_try_at=statement_timestamp() WHERE transition_id=?",
            interrupted);
        assertThat(replacement.claim(duty, 100, Set.of())).isEqualTo(interrupted);
        seconds = Math.min(300, seconds * 2);
      }
      sql.execute("DELETE FROM " + RETRY + " WHERE transition_id=?", interrupted);
      assertThat(replacement.claim(duty, 100, Set.of())).isEqualTo(interrupted);
    }
  }
}
