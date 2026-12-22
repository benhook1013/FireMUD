package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Deadline;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.gamesession.OperationDeadline;
import org.jooq.ConnectionProvider;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

class CanonicalGameplayRegionHandoffDeadlineTest {
  @Test
  void installationBudgetKeepsSampledMonotonicCutoffWhenWallClockMovesBack() {
    long renewalStartedAt = Clock.systemUTC().millis();
    long wallDeadline = renewalStartedAt + 5_000L;
    Deadline renewalCutoff = Deadline.after(3, TimeUnit.SECONDS);
    Clock rewound = Clock.fixed(Instant.ofEpochMilli(renewalStartedAt - 60_000L), ZoneOffset.UTC);
    var sql = sqlWithoutStorage();
    var tags = new CanonicalGameplayTenantGameplayTagRepository(sql, "test", 1);
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(sql, rewound, tags);

    Deadline admitted =
        repository.within(
            OperationDeadline.start(rewound, wallDeadline).withLimit(renewalCutoff),
            CanonicalGameplayOriginalNewCapacityExecutionBudget::operationDeadline);

    assertThat(admitted)
        .as("the wall step neither shortens nor extends the frozen renewal cutoff")
        .isBetween(renewalCutoff.offset(-10, TimeUnit.MILLISECONDS), renewalCutoff);
  }

  @Test
  void transferInventoryReadDoesNotStartAfterTheEnclosingMonotonicDeadline() {
    var inventory = new CanonicalGameplayBindingInventoryRepository(sqlWithoutStorage());
    var clock = Clock.systemUTC();
    var operations = new AtomicInteger();
    assertThatThrownBy(() ->
            inventory.withinTransferRead(
                clock,
                OperationDeadline.start(clock, clock.millis() + 10_000L)
                    .withLimit(Deadline.after(0, TimeUnit.NANOSECONDS)),
                unused -> operations.incrementAndGet()))
        .isExactlyInstanceOf(
            CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
    assertThat(operations).hasValue(0);

    int admitted =
        inventory.withinTransferRead(
            clock,
            OperationDeadline.start(clock, clock.millis() + 10_000L)
                .withLimit(Deadline.after(3, TimeUnit.SECONDS)),
            unused -> operations.incrementAndGet());
    assertThat(admitted).isOne();
    assertThat(operations).hasValue(1);
  }

  private static DSLContext sqlWithoutStorage() {
    return DSL.using(
        new ConnectionProvider() {
          @Override
          public Connection acquire() {
            throw new AssertionError("Deadline admission must not acquire a SQL connection");
          }

          @Override
          public void release(Connection connection) {
            throw new AssertionError("Deadline admission must not release a SQL connection");
          }
        },
        SQLDialect.POSTGRES);
  }
}
