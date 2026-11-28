package net.firedevops.firemud.recovery.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import net.firedevops.firemud.recovery.journal.InitialGameplayReleaseJournal;
import net.firedevops.firemud.recovery.journal.InitialGameplayReleaseTupleCodec;
import net.firedevops.firemud.recovery.journal.JooqInitialGameplayReleaseJournal;
import net.firedevops.firemud.recovery.service.DeniedInitialGameplayReleaseEffectPort;
import net.firedevops.firemud.recovery.service.DeniedInitialGameplayReleaseEvidenceProvider;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseController;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseEffectPort;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseEvidenceProvider;
import net.firedevops.firemud.recovery.service.OwnerBoundaryUnavailableException;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.migration.JavaMigration;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.impl.DataSourceConnectionProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.jooq.autoconfigure.JooqAutoConfiguration;
import org.springframework.boot.jooq.autoconfigure.SpringTransactionProvider;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Isolated("Tests the native Hikari configuration JVM property")
class RecoveryControllerOwnerConfigurationTest {
  private static final String HIKARICP_CONFIGURATION_FILE = "hikaricp.configurationFile";
  private String priorHikariConfigurationFile;

  @BeforeEach
  void clearAmbientHikariConfigurationFile() {
    priorHikariConfigurationFile = System.getProperty(HIKARICP_CONFIGURATION_FILE);
    System.clearProperty(HIKARICP_CONFIGURATION_FILE);
  }

  @AfterEach
  void restoreAmbientHikariConfigurationFile() {
    if (priorHikariConfigurationFile == null) {
      System.clearProperty(HIKARICP_CONFIGURATION_FILE);
    } else {
      System.setProperty(HIKARICP_CONFIGURATION_FILE, priorHikariConfigurationFile);
    }
  }

  private ApplicationContextRunner defaults() {
    return new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(RecoveryControllerOwnerConfiguration.class))
        .withBean(DSLContext.class, () -> DSL.using(SQLDialect.POSTGRES))
        .withBean(InitialGameplayReleaseTupleCodec.class, InitialGameplayReleaseTupleCodec::new);
  }

  @Test
  void defaultsRemainDeniedAndJournalBacked() {
    defaults()
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).hasSingleBean(InitialGameplayReleaseEvidenceProvider.class);
          assertThat(context.getBean(InitialGameplayReleaseEvidenceProvider.class))
              .isInstanceOf(DeniedInitialGameplayReleaseEvidenceProvider.class);
          assertThat(context.getBean(InitialGameplayReleaseEffectPort.class))
              .isInstanceOf(DeniedInitialGameplayReleaseEffectPort.class);
          assertThat(context.getBean(InitialGameplayReleaseJournal.class))
              .isInstanceOf(JooqInitialGameplayReleaseJournal.class);
          assertThat(context).hasSingleBean(InitialGameplayReleaseController.class);
        });
  }

  @Test
  void replacementAutoConfigurationPrecedesEveryFallback() {
    defaults()
        .withConfiguration(AutoConfigurations.of(Replacements.class))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).hasSingleBean(InitialGameplayReleaseEvidenceProvider.class);
          assertThat(context).hasSingleBean(InitialGameplayReleaseEffectPort.class);
          assertThat(context).hasSingleBean(InitialGameplayReleaseJournal.class);
          assertThat(context).hasSingleBean(InitialGameplayReleaseController.class);
          assertThat(context).doesNotHaveBean("deniedInitialGameplayReleaseEvidenceProvider");
          assertThat(context).doesNotHaveBean("deniedInitialGameplayReleaseEffectPort");
          assertThat(context.getBean(InitialGameplayReleaseJournal.class))
              .isSameAs(context.getBean("replacementJournal"));
          assertThat(context.getBean(InitialGameplayReleaseController.class))
              .isSameAs(context.getBean("replacementController"));
        });
  }

  @Test
  void dedicatedDatasourceOwnsFlywayAndJooq() {
    AtomicInteger migrationCalls = new AtomicInteger();
    databaseWiringRunner(null, migrationCalls)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).hasSingleBean(DataSource.class);
          HikariDataSource datasource = context.getBean(HikariDataSource.class);
          assertThat(datasource.getJdbcUrl())
              .isEqualTo(
                  "jdbc:postgresql://recovery-control.invalid:5544/firemud_recovery_control?logServerErrorDetail=false&preferQueryMode=extended&options=-c%20lock_timeout%3D10s&socketTimeout=30");
          assertThat(datasource.isReadOnly()).isFalse();
          assertThat(datasource.isAutoCommit()).isTrue();
          Flyway flyway = context.getBean(Flyway.class);
          assertThat(flyway.getConfiguration().getDataSource()).isSameAs(datasource);
          assertThat(flyway.getConfiguration().getLocations())
              .extracting(location -> location.getDescriptor())
              .containsExactly("classpath:db/recovery-control-migration");
          var provider =
              (DataSourceConnectionProvider)
                  context.getBean(DSLContext.class).configuration().connectionProvider();
          var proxy = (TransactionAwareDataSourceProxy) provider.dataSource();
          assertThat(proxy.getTargetDataSource()).isSameAs(datasource);
          assertThat(flyway.getConfiguration().getIgnoreMigrationPatterns()).isEmpty();
          assertThat(flyway.getConfiguration().isSkipDefaultCallbacks()).isTrue();
          assertThat(flyway.getConfiguration().getCallbackLocations()).isEmpty();
          assertThat(context.getBean(RecoveryJournalHealthIndicator.class).health().getStatus())
              .isEqualTo(Status.DOWN);
        });
    assertThat(migrationCalls).hasValue(1);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "spring.datasource.hikari.read-only=true",
        "spring.datasource.hikari.auto-commit=false"
      })
  void jdbcPoolRequiresWritesAndAutocommitBeforeMigration(String property) {
    AtomicInteger migrationCalls = new AtomicInteger();
    databaseWiringRunner(null, migrationCalls)
        .withPropertyValues(property)
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .hasStackTraceContaining(
                  "Recovery Flyway requires a writable journal datasource with autocommit enabled");
        });
    assertThat(migrationCalls).hasValue(0);
  }

  @Test
  void alternateJdbcConnectionDetailsAreRejectedBeforeMigration() {
    var details = mock(JdbcConnectionDetails.class);
    when(details.getJdbcUrl())
        .thenReturn("jdbc:postgresql://other-recovery.invalid:5544/firemud_recovery_control");
    when(details.getDriverClassName()).thenReturn("org.postgresql.Driver");
    AtomicInteger migrationCalls = new AtomicInteger();
    databaseWiringRunner(null, migrationCalls)
        .withBean(JdbcConnectionDetails.class, () -> details)
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .hasStackTraceContaining(
                  "Recovery Flyway must use the configured dedicated JDBC endpoint");
        });
    assertThat(migrationCalls).hasValue(0);
  }

  @Test
  void effectiveMixedModeCustomizerIsRejectedBeforeMigration() {
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.mixed(true),
        "Recovery Flyway must not use mixed migration mode");
  }

  @Test
  void effectiveNonTransactionalModeCustomizerIsRejectedBeforeMigration() {
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.executeInTransaction(false),
        "Recovery Flyway must execute each migration in a transaction");
  }

  @Test
  void effectiveInitSqlCustomizerIsRejectedBeforeMigration() {
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.initSql("SET lock_timeout = 0"),
        "Recovery Flyway init SQL must be empty");
  }

  @Test
  void effectiveBaselineOnMigrateCustomizerIsRejectedBeforeMigration() {
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.baselineOnMigrate(true),
        "Recovery Flyway must not baseline on migrate");
  }

  @Test
  void effectiveDisabledDefaultResolversCustomizerIsRejectedBeforeMigration() {
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.skipDefaultResolvers(true),
        "Recovery Flyway requires the default migration resolvers");
  }

  @Test
  void effectiveIgnorePatternCustomizerIsRejectedBeforeMigration() {
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.ignoreMigrationPatterns("*:future"),
        "Recovery Flyway must validate the complete migration history");
  }

  @Test
  void effectiveCallbackDiscoveryCustomizersAreRejectedBeforeMigration() {
    String diagnostic = "Recovery Flyway requires only the transactional migration callback";
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.skipDefaultCallbacks(false), diagnostic);
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.callbackLocations("classpath:db/callbacks"), diagnostic);
  }

  @Test
  void effectivePlaceholderCustomizerIsRejectedBeforeMigration() {
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.placeholderReplacement(true),
        "Recovery Flyway must not replace migration placeholders");
  }

  @Test
  void effectiveCreateSchemasCustomizerIsRejectedBeforeMigration() {
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.createSchemas(false),
        "Recovery Flyway must create its dedicated schema");
  }

  @Test
  void effectiveAlternateNamingCustomizersAreRejectedBeforeMigration() {
    String diagnostic = "Recovery Flyway requires the default SQL migration naming";
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.sqlMigrationPrefix("X"), diagnostic);
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.sqlMigrationSeparator("_"), diagnostic);
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.repeatableSqlMigrationPrefix("Q"), diagnostic);
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.sqlMigrationSuffixes(".ddl"), diagnostic);
  }

  @Test
  void effectiveJavaMigrationCustomizerIsRejectedBeforeMigration() {
    assertEffectiveFlywayOverrideRejected(
        configuration -> configuration.javaMigrations(mock(JavaMigration.class)),
        "Recovery Flyway must not use Java migrations");
  }

  private void assertEffectiveFlywayOverrideRejected(
      FlywayConfigurationCustomizer customizer, String expectedMessage) {
    AtomicInteger migrationCalls = new AtomicInteger();
    databaseWiringRunner(customizer, migrationCalls)
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure()).hasStackTraceContaining(expectedMessage);
        });
    assertThat(migrationCalls).hasValue(0);
  }

  private ApplicationContextRunner databaseWiringRunner(
      FlywayConfigurationCustomizer flywayCustomizer, AtomicInteger migrationCalls) {
    var runner =
        new ApplicationContextRunner()
            .withInitializer(context -> {
              var sources = context.getEnvironment().getPropertySources();
              sources.remove(
                  org.springframework.core.env.StandardEnvironment
                      .SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
              sources.remove(
                  org.springframework.core.env.StandardEnvironment
                      .SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
              try {
                for (var source :
                    new YamlPropertySourceLoader()
                        .load("recovery-service", new ClassPathResource("application.yml"))) {
                  context.getEnvironment().getPropertySources().addLast(source);
                }
              } catch (IOException exception) {
                throw new IllegalStateException(exception);
              }
            })
            .withConfiguration(
                AutoConfigurations.of(
                    DataSourceAutoConfiguration.class,
                    FlywayAutoConfiguration.class,
                    JooqAutoConfiguration.class,
                    RecoveryControllerOwnerConfiguration.class))
            .withPropertyValues(
                "FIREMUD_RECOVERY_CONTROL_DB_HOST=recovery-control.invalid",
                "FIREMUD_RECOVERY_CONTROL_DB_PORT=5544",
                "FIREMUD_RECOVERY_CONTROL_DB_USER=recovery",
                "FIREMUD_RECOVERY_CONTROL_DB_PASSWORD=test-only",
                "spring.jooq.sql-dialect=POSTGRES")
            .withBean(InitialGameplayReleaseTupleCodec.class, InitialGameplayReleaseTupleCodec::new)
            // Wiring proof must not depend on a running PostgreSQL or apply migrations.
            .withBean(
                FlywayMigrationStrategy.class, () -> flyway -> migrationCalls.incrementAndGet());
    if (flywayCustomizer != null) {
      runner = runner.withBean(FlywayConfigurationCustomizer.class, () -> flywayCustomizer);
    }
    return runner;
  }

  @Test
  void configuredJooqTransactionIsRejectedBeforeOwnerEffectDispatch() throws SQLException {
    DataSource dataSource = mock(DataSource.class);
    Connection connection = mock(Connection.class);
    when(dataSource.getConnection()).thenReturn(connection);
    when(connection.getAutoCommit()).thenReturn(true);
    InitialGameplayReleaseJournal journal = mock(InitialGameplayReleaseJournal.class);
    InitialGameplayReleaseEffectPort effectPort = mock(InitialGameplayReleaseEffectPort.class);
    InitialGameplayReleaseController controller =
        new InitialGameplayReleaseController(
            journal,
            new InitialGameplayReleaseTupleCodec(),
            mock(InitialGameplayReleaseEvidenceProvider.class),
            effectPort);

    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                DataSourceTransactionManagerAutoConfiguration.class, JooqAutoConfiguration.class))
        .withBean(DataSource.class, () -> dataSource)
        .withPropertyValues("spring.jooq.sql-dialect=POSTGRES")
        .run(context -> {
          assertThat(context).hasNotFailed();
          DSLContext dsl = context.getBean(DSLContext.class);
          assertThat(dsl.configuration().transactionProvider())
              .isInstanceOf(SpringTransactionProvider.class);
          var rollback = new IllegalStateException("rollback caller-owned jOOQ transaction");
          assertThatThrownBy(() ->
                  dsl.transactionResult(configuration -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                        .isTrue();
                    assertThatThrownBy(() -> controller.reconcileNextEffect(UUID.randomUUID()))
                        .isInstanceOf(OwnerBoundaryUnavailableException.class)
                        .hasMessageContaining("RECONCILIATION_REQUIRES_NO_CALLER_TRANSACTION");
                    throw rollback;
                  }))
              .satisfies(failure ->
                  assertThat(failure == rollback || failure.getCause() == rollback)
                      .as("the deliberate callback rollback exception is propagated")
                      .isTrue());
          verify(connection).rollback();
          verifyNoInteractions(journal, effectPort);
        });
  }

  @TestComponent
  @AutoConfiguration
  static class Replacements {
    @Bean
    InitialGameplayReleaseEvidenceProvider replacementEvidence() {
      return mock(InitialGameplayReleaseEvidenceProvider.class);
    }

    @Bean
    InitialGameplayReleaseEffectPort replacementEffect() {
      return mock(InitialGameplayReleaseEffectPort.class);
    }

    @Bean
    InitialGameplayReleaseJournal replacementJournal() {
      return mock(InitialGameplayReleaseJournal.class);
    }

    @Bean
    InitialGameplayReleaseController replacementController() {
      return mock(InitialGameplayReleaseController.class);
    }
  }
}
