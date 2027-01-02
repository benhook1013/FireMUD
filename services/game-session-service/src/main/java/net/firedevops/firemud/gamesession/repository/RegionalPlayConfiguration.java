package net.firedevops.firemud.gamesession.repository;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import javax.sql.DataSource;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.client.RegionHealthClient;
import net.firedevops.firemud.gamesession.client.RegionLookClient;
import net.firedevops.firemud.gamesession.region.CommandHistory;
import net.firedevops.firemud.gamesession.region.PostgresRegionCommands;
import net.firedevops.firemud.gamesession.region.RegionConnections;
import net.firedevops.firemud.gamesession.region.RegionPlayerLook;
import net.firedevops.firemud.gamesession.region.RegionRoster;
import net.firedevops.firemud.gamesession.region.RegionScheduler;
import net.firedevops.firemud.gamesession.region.RegionSettings;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.impl.DataSourceConnectionProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;

/** Imported by ordinary first-walk PLAY. No independent switch or public command listener. */
class RegionalPlayConfiguration {
  private static final Duration FUTURE_ALLOWANCE = Duration.ofSeconds(5);

  // The statement timeout starts too late for BEGIN and does not cover COMMIT or rollback.
  // Hikari restores the driver's previous network timeout on return to the pool.
  static final class RecoveryConnections extends DataSourceConnectionProvider {
    private static final int READ_LIMIT_MS = 5000;

    RecoveryConnections(DataSource pool) {
      super(pool);
    }

    @Override
    public Connection acquire() {
      var loan = super.acquire();
      try {
        int current = loan.getNetworkTimeout();
        if (current == 0 || current > READ_LIMIT_MS)
          loan.setNetworkTimeout(Runnable::run, READ_LIMIT_MS);
        return loan;
      } catch (SQLException | RuntimeException | Error failure) {
        try {
          release(loan);
        } catch (RuntimeException | Error returnFailure) {
          if (returnFailure != failure) returnFailure.addSuppressed(failure);
          throw new RegionalReadReturnUnproven(returnFailure);
        }
        if (failure instanceof Error error) throw error;
        throw new DataAccessException("Cannot bound regional recovery reads", failure);
      }
    }

    /** Bounds each read on the main pool, so a silent network loss cannot hold its caller. */
    static DSLContext bounded(DSLContext source) {
      var config = source.configuration();
      if (!(config.connectionProvider() instanceof DataSourceConnectionProvider provider))
        throw new IllegalStateException("Expected a pooled Game Session data source");
      return config.derive(new RecoveryConnections(provider.dataSource())).dsl();
    }
  }

  // Keep recovery capacity independent of command load without replacing Boot's primary pool.
  static final class RecoverySql implements AutoCloseable {
    private final HikariDataSource pool;
    private final DSLContext db;
    private final CommandHistory history;

    RecoverySql(DataSource source, int workers) throws SQLException {
      var main = source.unwrap(HikariDataSource.class);
      pool = DataSourceBuilder.derivedFrom(main).type(HikariDataSource.class).build();
      pool.setDataSourceProperties(main.getDataSourceProperties());
      pool.setSchema(main.getSchema());
      pool.setConnectionInitSql(main.getConnectionInitSql());
      pool.setPoolName("region-recovery");
      pool.setMinimumIdle(0);
      pool.setMaximumPoolSize(workers + 2);
      pool.setConnectionTimeout(1000);
      db = DSL.using(new RecoveryConnections(pool), SQLDialect.POSTGRES);
      history = new CommandHistory(db, FUTURE_ALLOWANCE);
    }

    // A finish must always have a destination, including during startup recovery. Dropping
    // older pieces is independent and requires the restore owner's explicit clearance.
    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public void prepareHistory() {
      history.prepare();
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public void cleanHistory() {
      // First-walk moves have no external references to history. The drop function guards
      // open commands and recent completions. Notices carry their own answers. Any new holder
      // must take the piece lock when recording a reference. Before enabling remote follow-ups,
      // replace this unconditional clearance with a check for outstanding references and holds.
      history.clean((tx, start, end) -> true);
    }

    @Override
    public void close() {
      pool.close();
    }
  }

  @Bean(initMethod = "prepareHistory", destroyMethod = "close")
  @DependsOnDatabaseInitialization
  RecoverySql regionRecoverySql(DataSource source, RegionSettings settings) throws SQLException {
    return new RecoverySql(source, settings.recoveryWorkers());
  }

  @Bean
  RegionRoster regionRoster(RecoverySql sql, RuntimeIdentity runtime, RegionSettings settings) {
    return new RegionRoster(sql.db, runtime.serviceInstanceId(), settings.intervalMs());
  }

  @Bean
  PostgresRegionCommands regionCommands(
      DSLContext db, RuntimeIdentity runtime, RegionRoster roster) {
    // Saves share their workers with the retries of session ends. A lost connection must give
    // the worker back, or an end that was never recorded could wait behind it for good.
    return commands(RecoveryConnections.bounded(db), runtime, roster);
  }

  @Bean
  PostgresRegionCommands regionRecovery(
      RecoverySql sql, RuntimeIdentity runtime, RegionRoster roster) {
    return commands(sql.db, runtime, roster);
  }

  private static PostgresRegionCommands commands(
      DSLContext db, RuntimeIdentity runtime, RegionRoster roster) {
    return new PostgresRegionCommands(
        db, runtime.serviceInstanceId(), roster::targets, FUTURE_ALLOWANCE);
  }

  @Bean
  RegionConnections regionConnections(
      RegionRoster roster, AdmittedGameplayTeardown teardown, RegionalLeaseOwner leases) {
    return roster.connections(teardown, leases);
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  RegionLookClient regionLookClient(FirstWalkWorkload workload) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setGameLogicService(
        FirstWalkWorkload.endpoint(
            "game-logic-service", FirstWalkPorts.GAME_LOGIC_REGION_PLANNING));
    return new RegionLookClient(endpoints, workload.tls(), workload.channels());
  }

  @Bean(destroyMethod = "shutdownNow")
  ScheduledExecutorService playerCommandWorkers(RegionSettings settings) {
    return Executors.newScheduledThreadPool(
        settings.workers(), Thread.ofVirtual().name("player-command-", 0).factory());
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  RegionHealthClient regionHealthClient(FirstWalkWorkload workload) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setEntityManagementService(
        FirstWalkWorkload.endpoint("entity-management-service", FirstWalkPorts.ENTITY_REGION_LOOK));
    return new RegionHealthClient(endpoints, workload.tls(), workload.channels());
  }

  @Bean(initMethod = "recover")
  RegionalPlay regionalPlay(
      RegionRoster roster,
      @Qualifier("regionCommands") PostgresRegionCommands commands,
      @Qualifier("regionRecovery") PostgresRegionCommands recovery,
      RegionConnections connections,
      @Qualifier("playerCommandWorkers") ScheduledExecutorService workers,
      RegionScheduler scheduler,
      AdmittedSessions admissions,
      DSLContext db,
      RegionLookClient client,
      RegionHealthClient health,
      @Value("${firemud.movement.post-move-look-enabled:true}") boolean postMoveLook,
      @Value("${firemud.movement.step-delay-ms:1000}") long delay) {
    return new RegionalPlay(
        roster,
        commands,
        recovery,
        connections,
        workers,
        scheduler,
        admissions,
        new RegionPlayerLook(RecoveryConnections.bounded(db), client, postMoveLook),
        delay,
        health::read);
  }
}
