package net.firedevops.firemud.recovery.config;

import com.zaxxer.hikari.HikariDataSource;
import java.util.Arrays;
import javax.sql.DataSource;
import net.firedevops.firemud.recovery.journal.InitialGameplayReleaseJournal;
import net.firedevops.firemud.recovery.journal.InitialGameplayReleaseTupleCodec;
import net.firedevops.firemud.recovery.journal.JooqInitialGameplayReleaseJournal;
import net.firedevops.firemud.recovery.service.DeniedInitialGameplayReleaseEffectPort;
import net.firedevops.firemud.recovery.service.DeniedInitialGameplayReleaseEvidenceProvider;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseController;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseEffectPort;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseEvidenceProvider;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.CoreMigrationType;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.migration.JavaMigration;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.jooq.DSLContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureOrder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.flyway.autoconfigure.FlywayDataSource;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

@AutoConfiguration(
    beforeName = "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    afterName = "org.springframework.boot.jooq.autoconfigure.JooqAutoConfiguration")
@AutoConfigureOrder(Ordered.LOWEST_PRECEDENCE)
public class RecoveryControllerOwnerConfiguration {
  static final String MIGRATION_LOCATION = "classpath:db/recovery-control-migration";
  static final String JOURNAL_SCHEMA = "recovery_control";
  static final String MIGRATION_HISTORY_TABLE = "flyway_schema_history_recovery_control";
  private static final MigrationVersion JOURNAL_BASELINE = MigrationVersion.fromVersion("1");

  @Bean
  static BeanPostProcessor recoveryDatabaseCredential(ConfigurableEnvironment environment) {
    return new BeanPostProcessor() {
      @Override
      public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof HikariDataSource hikari && "dataSource".equals(beanName)) {
          String expectedJdbcUrl = environment.getProperty("spring.datasource.url");
          if (expectedJdbcUrl != null && expectedJdbcUrl.equals(hikari.getJdbcUrl())) {
            // Apply the literal credential after Boot has bound the pool's other properties.
            hikari.setPassword(
                RecoveryControlDatabaseHostEnvironmentPostProcessor.databasePassword(environment));
          }
        }
        return bean;
      }
    };
  }

  @Bean
  @ConditionalOnBooleanProperty(name = "spring.flyway.enabled", matchIfMissing = true)
  Flyway flyway(
      DataSource journalDataSource,
      ConfigurableEnvironment environment,
      @FlywayDataSource ObjectProvider<DataSource> separateMigrationSources,
      ObjectProvider<FlywayConnectionDetails> migrationConnectionDetails,
      ObjectProvider<FlywayConfigurationCustomizer> customizers,
      @Qualifier("recoveryTransactionalMigrationCallback") Callback migrationCallback,
      ObjectProvider<Callback> callbacks,
      ObjectProvider<JavaMigration> javaMigrations) {
    if (separateMigrationSources.iterator().hasNext()
        || migrationConnectionDetails.iterator().hasNext()
        || customizers.iterator().hasNext()
        || callbacks.stream().anyMatch(callback -> callback != migrationCallback)
        || javaMigrations.iterator().hasNext()) {
      throw new FlywayException("Recovery Flyway does not accept external configuration beans");
    }
    String expectedJdbcUrl = environment.getProperty("spring.datasource.url");
    if (!(journalDataSource instanceof HikariDataSource hikari)
        || expectedJdbcUrl == null
        || !expectedJdbcUrl.equals(hikari.getJdbcUrl())) {
      throw new FlywayException("Recovery Flyway must use the configured dedicated JDBC endpoint");
    }
    if (hikari.isReadOnly() || !hikari.isAutoCommit()) {
      throw new FlywayException(
          "Recovery Flyway requires a writable journal datasource with autocommit enabled");
    }

    var flyway =
        Flyway.configure()
            .dataSource(journalDataSource)
            .locations(MIGRATION_LOCATION)
            .schemas(JOURNAL_SCHEMA)
            .defaultSchema(JOURNAL_SCHEMA)
            .table(MIGRATION_HISTORY_TABLE)
            .validateMigrationNaming(true)
            .placeholderReplacement(false)
            .ignoreMigrationPatterns(new String[0])
            .skipDefaultCallbacks(true)
            .callbacks(migrationCallback)
            .load();
    // Guard against Flyway's own classpath callback discovery.
    if (!Arrays.equals(
        flyway.getConfiguration().getCallbacks(), new Callback[] {migrationCallback})) {
      throw new FlywayException(
          "Recovery Flyway requires only the transactional migration callback");
    }
    PostgreSQLConfigurationExtension postgres =
        flyway.getConfigurationExtension(PostgreSQLConfigurationExtension.class);
    if (postgres == null) {
      throw new FlywayException("Recovery Flyway PostgreSQL extension is unavailable");
    }
    // Session locking lets PostgreSQL commit migration DDL and its history on one connection.
    postgres.setTransactionalLock(false);
    return flyway;
  }

  @Bean
  @Lazy(false)
  @ConditionalOnBooleanProperty(name = "spring.flyway.enabled", matchIfMissing = true)
  FlywayMigrationInitializer flywayInitializer(
      Flyway flyway, RecoveryJournalHealthIndicator journalHealth) {
    return new FlywayMigrationInitializer(flyway, recoveryFlywayMigrationStrategy(journalHealth));
  }

  @Bean
  Callback recoveryTransactionalMigrationCallback() {
    return new RecoveryTransactionalMigrationCallback();
  }

  @Bean
  RecoveryJournalHealthIndicator recoveryJournalHealthIndicator() {
    return new RecoveryJournalHealthIndicator();
  }

  FlywayMigrationStrategy recoveryFlywayMigrationStrategy(
      RecoveryJournalHealthIndicator journalHealth) {
    return flyway -> {
      flyway.migrate();
      var validation = flyway.validateWithResult();
      if (!validation.validationSuccessful
          || Arrays.stream(flyway.info().applied())
              .noneMatch(migration ->
                  JOURNAL_BASELINE.equals(migration.getVersion())
                      && migration.getType() == CoreMigrationType.SQL
                      && migration.getState() == MigrationState.SUCCESS)) {
        throw new FlywayException("Recovery Flyway must validate the applied SQL V1 migration");
      }
      journalHealth.markMigrationsValidated();
    };
  }

  @Bean
  @ConditionalOnMissingBean(InitialGameplayReleaseEvidenceProvider.class)
  InitialGameplayReleaseEvidenceProvider deniedInitialGameplayReleaseEvidenceProvider() {
    return new DeniedInitialGameplayReleaseEvidenceProvider();
  }

  @Bean
  @ConditionalOnMissingBean(InitialGameplayReleaseEffectPort.class)
  InitialGameplayReleaseEffectPort deniedInitialGameplayReleaseEffectPort() {
    return new DeniedInitialGameplayReleaseEffectPort();
  }

  @Bean
  @ConditionalOnMissingBean(InitialGameplayReleaseJournal.class)
  InitialGameplayReleaseJournal initialGameplayReleaseJournal(
      DSLContext dsl, InitialGameplayReleaseTupleCodec tupleCodec) {
    return new JooqInitialGameplayReleaseJournal(dsl, tupleCodec);
  }

  @Bean
  @ConditionalOnMissingBean(InitialGameplayReleaseController.class)
  InitialGameplayReleaseController initialGameplayReleaseController(
      InitialGameplayReleaseJournal journal,
      InitialGameplayReleaseTupleCodec tupleCodec,
      InitialGameplayReleaseEvidenceProvider evidenceProvider,
      InitialGameplayReleaseEffectPort effectPort) {
    return new InitialGameplayReleaseController(journal, tupleCodec, evidenceProvider, effectPort);
  }
}
