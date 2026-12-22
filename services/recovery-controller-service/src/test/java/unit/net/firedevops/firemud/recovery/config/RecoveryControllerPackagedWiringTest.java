package net.firedevops.firemud.recovery.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import net.firedevops.firemud.common.config.DatabaseAutoConfiguration;
import net.firedevops.firemud.recovery.RecoveryControllerServiceApplication;
import net.firedevops.firemud.recovery.journal.InitialGameplayReleaseJournal;
import net.firedevops.firemud.recovery.journal.JooqInitialGameplayReleaseJournal;
import net.firedevops.firemud.recovery.service.DeniedInitialGameplayReleaseEffectPort;
import net.firedevops.firemud.recovery.service.DeniedInitialGameplayReleaseEvidenceProvider;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseController;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseEffectPort;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseEvidenceProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.util.ClassUtils;

@Isolated("Tests packaged startup while isolating the native Hikari configuration JVM property")
class RecoveryControllerPackagedWiringTest {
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

  private SpringApplicationBuilder packagedApplication() {
    var environment = new StandardEnvironment();
    // Isolate datasource settings before Boot runs the packaged environment guard.
    var propertySources = environment.getPropertySources();
    propertySources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
    propertySources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
    return new SpringApplicationBuilder(RecoveryControllerServiceApplication.class)
        .environment(environment)
        .web(WebApplicationType.NONE);
  }

  @Test
  void packagedApplicationDiscoversDeniedOwnerAndIsolatedJournalWithoutRedis() {
    String password = "fixture${spring.datasource.hikari.password}tail";
    try (var context =
        packagedApplication()
            .run(
                "--spring.config.location=classpath:/application.yml",
                "--FIREMUD_RECOVERY_CONTROL_DB_HOST=recovery-control.invalid",
                "--FIREMUD_RECOVERY_CONTROL_DB_PORT=5432",
                "--FIREMUD_RECOVERY_CONTROL_DB_USER=recovery",
                "--FIREMUD_RECOVERY_CONTROL_DB_PASSWORD=" + password,
                "--firemud.auth.jwt-secret=fixture-only-4c5f8d93e7ad4f58a8d81235cb7521b0d8439508",
                "--spring.jooq.sql-dialect=POSTGRES",
                "--spring.flyway.enabled=false",
                "--spring.grpc.server.enabled=false",
                "--spring.ssl.bundle.pem.firemud-grpc.keystore.certificate=classpath:certs/dev-cert.pem",
                "--spring.ssl.bundle.pem.firemud-grpc.keystore.private-key=classpath:certs/dev-key.pem",
                "--spring.ssl.bundle.pem.firemud-grpc.truststore.certificate=classpath:certs/dev-ca.pem")) {
      assertThat(ConditionEvaluationReport.get(context.getBeanFactory()).getExclusions())
          .contains(DataSourceInitializationAutoConfiguration.class.getName());
      assertThat(context.getBean(InitialGameplayReleaseEvidenceProvider.class))
          .isInstanceOf(DeniedInitialGameplayReleaseEvidenceProvider.class);
      assertThat(context.getBean(InitialGameplayReleaseEffectPort.class))
          .isInstanceOf(DeniedInitialGameplayReleaseEffectPort.class);
      assertThat(context.getBean(InitialGameplayReleaseJournal.class))
          .isInstanceOf(JooqInitialGameplayReleaseJournal.class);
      assertThat(context.getBeansOfType(InitialGameplayReleaseController.class)).hasSize(1);
      assertThat(context.getBeansOfType(DatabaseAutoConfiguration.class)).isEmpty();
      assertThat(context.getBeansOfType(DataSource.class)).hasSize(1);
      assertThat(context.getBeansOfType(Flyway.class)).isEmpty();
      var dataSource = context.getBean(HikariDataSource.class);
      assertThat(dataSource.getPassword()).isEqualTo(password);
      assertThat(dataSource.getJdbcUrl())
          .isEqualTo(
              "jdbc:postgresql://recovery-control.invalid:5432/firemud_recovery_control?logServerErrorDetail=false&preferQueryMode=extended&options=-c%20lock_timeout%3D10s&socketTimeout=30");
      assertThat(
              context
                  .getEnvironment()
                  .getProperty("management.endpoint.health.group.readiness.include"))
          .isEqualTo("readinessState,db,recoveryJournal");
      assertThat(context.containsBean("dbHealthContributor")).isTrue();
      assertThat(context.getBean(RecoveryJournalHealthIndicator.class).health().getStatus())
          .isEqualTo(Status.DOWN);
      assertThat(
              context
                  .getEnvironment()
                  .getProperty("management.endpoint.health.group.liveness.include"))
          .isEqualTo("livenessState");
      String redisConnectionFactory =
          "org.springframework.data.redis.connection.RedisConnectionFactory";
      ClassLoader loader = context.getClassLoader();
      // common-data-runtime puts Redis on the runtime classpath, not the test compile classpath.
      assertThat(
              context.getBeansOfType(ClassUtils.resolveClassName(redisConnectionFactory, loader)))
          .isEmpty();
    }
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void packagedApplicationRefusesPasswordAliasWithoutLoggingCredential(CapturedOutput output) {
    String password = "fixture${spring.datasource.hikari.password}tail";
    assertThatThrownBy(() ->
            packagedApplication()
                .run(
                    "--spring.config.location=classpath:/application.yml",
                    "--FIREMUD_RECOVERY_CONTROL_DB_HOST=recovery-control.invalid",
                    "--FIREMUD_RECOVERY_CONTROL_DB_USER=recovery",
                    "--FIREMUD_RECOVERY_CONTROL_DB_PASSWORD=" + password,
                    "--spring.datasource.hikari.password=" + password,
                    "--spring.flyway.enabled=false"))
        .hasMessage("spring.datasource.hikari.password is unsupported for the recovery datasource")
        .hasNoCause();
    assertThat(output.getAll()).doesNotContain(password);
  }
}
