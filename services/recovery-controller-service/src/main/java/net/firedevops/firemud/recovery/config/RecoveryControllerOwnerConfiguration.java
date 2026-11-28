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
import org.flywaydb.core.api.Location;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.jooq.DSLContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureOrder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

@AutoConfiguration(afterName = "org.springframework.boot.jooq.autoconfigure.JooqAutoConfiguration")
@AutoConfigureOrder(Ordered.LOWEST_PRECEDENCE)
public class RecoveryControllerOwnerConfiguration {
  private static final MigrationVersion JOURNAL_BASELINE = MigrationVersion.fromVersion("1");

  @Bean
  static BeanPostProcessor recoveryDatabaseConfigurationGuard(
      ObjectProvider<DataSource> journalDataSource, ConfigurableEnvironment environment) {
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
        if (bean instanceof Flyway flyway) {
          validateEffectiveFlywayConfiguration(
              flyway,
              journalDataSource.getObject(),
              environment.getProperty("spring.datasource.url"));
        }
        return bean;
      }
    };
  }

  private static void validateEffectiveFlywayConfiguration(
      Flyway flyway, DataSource journalDataSource, String expectedJdbcUrl) {
    var configuration = flyway.getConfiguration();
    if (configuration.getDataSource() != journalDataSource) {
      throw new FlywayException("Recovery Flyway must use the journal datasource");
    }
    if (!(journalDataSource instanceof HikariDataSource hikari)
        || expectedJdbcUrl == null
        || !expectedJdbcUrl.equals(hikari.getJdbcUrl())) {
      throw new FlywayException("Recovery Flyway must use the configured dedicated JDBC endpoint");
    }
    if (hikari.isReadOnly() || !hikari.isAutoCommit()) {
      throw new FlywayException(
          "Recovery Flyway requires a writable journal datasource with autocommit enabled");
    }
    if (configuration.isGroup()) {
      throw new FlywayException("Recovery Flyway must commit each migration separately");
    }
    if (!configuration.isValidateOnMigrate()) {
      throw new FlywayException("Recovery Flyway must validate migrations before applying them");
    }
    if (configuration.isMixed()) {
      throw new FlywayException("Recovery Flyway must not use mixed migration mode");
    }
    if (!configuration.isExecuteInTransaction()) {
      throw new FlywayException("Recovery Flyway must execute each migration in a transaction");
    }
    String initSql = configuration.getInitSql();
    if (initSql != null && !initSql.isBlank()) {
      throw new FlywayException("Recovery Flyway init SQL must be empty");
    }
    if (configuration.isBaselineOnMigrate()) {
      throw new FlywayException("Recovery Flyway must not baseline on migrate");
    }
    if (configuration.isSkipDefaultResolvers() || configuration.getResolvers().length != 0) {
      throw new FlywayException("Recovery Flyway requires the default migration resolvers");
    }
    if (configuration.getIgnoreMigrationPatterns().length != 0) {
      throw new FlywayException("Recovery Flyway must validate the complete migration history");
    }
    if (configuration.isPlaceholderReplacement()) {
      throw new FlywayException("Recovery Flyway must not replace migration placeholders");
    }
    if (!configuration.isCreateSchemas()) {
      throw new FlywayException("Recovery Flyway must create its dedicated schema");
    }
    if (!"V".equals(configuration.getSqlMigrationPrefix())
        || !"__".equals(configuration.getSqlMigrationSeparator())
        || !"R".equals(configuration.getRepeatableSqlMigrationPrefix())
        || !Arrays.equals(configuration.getSqlMigrationSuffixes(), new String[] {".sql"})) {
      throw new FlywayException("Recovery Flyway requires the default SQL migration naming");
    }
    var javaMigrations = configuration.getJavaMigrations();
    if (javaMigrations != null && javaMigrations.length != 0) {
      throw new FlywayException("Recovery Flyway must not use Java migrations");
    }
    if (configuration.isSkipExecutingMigrations() || configuration.getDryRunOutput() != null) {
      throw new FlywayException("Recovery Flyway must execute migrations before recording them");
    }
    Location[] locations = configuration.getLocations();
    if (locations == null
        || locations.length != 1
        || !"classpath:db/recovery-control-migration".equals(locations[0].getDescriptor())) {
      throw new FlywayException(
          "Recovery Flyway locations must contain only classpath:db/recovery-control-migration");
    }
    String[] schemas = configuration.getSchemas();
    if (schemas == null || schemas.length != 1 || !"recovery_control".equals(schemas[0])) {
      throw new FlywayException("Recovery Flyway schemas must contain only recovery_control");
    }
    if (!"recovery_control".equals(configuration.getDefaultSchema())) {
      throw new FlywayException("Recovery Flyway default schema must be recovery_control");
    }
    if (!"flyway_schema_history_recovery_control".equals(configuration.getTable())) {
      throw new FlywayException(
          "Recovery Flyway history table must be flyway_schema_history_recovery_control");
    }
    if (configuration.getLockRetryCount() < 0) {
      throw new FlywayException("Recovery Flyway lock retries must be finite");
    }
    if (configuration.getConnectRetries() < 0) {
      throw new FlywayException("Recovery Flyway connect retries must be non-negative");
    }
    Callback[] callbacks = configuration.getCallbacks();
    if (!configuration.isSkipDefaultCallbacks()
        || configuration.getCallbackLocations().length != 0
        || callbacks == null
        || callbacks.length != 1
        || !(callbacks[0] instanceof RecoveryTransactionalMigrationCallback)) {
      throw new FlywayException(
          "Recovery Flyway requires only the transactional migration callback");
    }
    PostgreSQLConfigurationExtension postgres =
        flyway.getConfigurationExtension(PostgreSQLConfigurationExtension.class);
    if (!MigrationVersion.LATEST.equals(configuration.getTarget())) {
      throw new FlywayException("Recovery Flyway target must be latest");
    }
    if (postgres == null) {
      throw new FlywayException("Recovery Flyway PostgreSQL extension is unavailable");
    }
    // Session locking lets PostgreSQL commit migration DDL and its history on one connection.
    postgres.setTransactionalLock(false);
  }

  @Bean
  RecoveryJournalHealthIndicator recoveryJournalHealthIndicator() {
    return new RecoveryJournalHealthIndicator();
  }

  @Bean
  @ConditionalOnMissingBean(FlywayMigrationStrategy.class)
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
  Callback recoveryTransactionalMigrationCallback() {
    return new RecoveryTransactionalMigrationCallback();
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
