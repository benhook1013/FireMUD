package net.firedevops.firemud.recovery.config;

import static net.firedevops.firemud.recovery.config.RecoveryControllerOwnerConfiguration.JOURNAL_SCHEMA;
import static net.firedevops.firemud.recovery.config.RecoveryControllerOwnerConfiguration.MIGRATION_HISTORY_TABLE;
import static net.firedevops.firemud.recovery.config.RecoveryControllerOwnerConfiguration.MIGRATION_LOCATION;

import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Rejects implicit, malformed, or divergent recovery database endpoints before datasource setup.
 */
public final class RecoveryControlDatabaseHostEnvironmentPostProcessor
    implements EnvironmentPostProcessor, Ordered {
  public static final String HOST_PROPERTY = "FIREMUD_RECOVERY_CONTROL_DB_HOST";
  static final String PORT_PROPERTY = "FIREMUD_RECOVERY_CONTROL_DB_PORT";
  private static final String PASSWORD_PROPERTY = "FIREMUD_RECOVERY_CONTROL_DB_PASSWORD";

  @Override
  public void postProcessEnvironment(
      ConfigurableEnvironment environment, SpringApplication application) {
    try {
      // Hikari loads this JVM property whenever present, before Spring binds pool settings.
      if (System.getProperty("hikaricp.configurationFile") != null) {
        throw new SafeOverrideException(
            "hikaricp.configurationFile must be unset for the recovery datasource");
      }
      String host = environment.getProperty(HOST_PROPERTY);
      if (!isSingleHost(host)) {
        throw new SafeOverrideException(
            HOST_PROPERTY + " must name the isolated recovery database using exactly one host");
      }
      String port = environment.getProperty(PORT_PROPERTY, "5432");
      int portNumber = port.matches("[0-9]{1,5}") ? Integer.parseInt(port) : 0;
      if (portNumber < 1 || portNumber > 65535) {
        throw new SafeOverrideException(
            PORT_PROPERTY + " must be a decimal port from 1 through 65535");
      }
      // Use the same effective property that Boot reads for Flyway's activation condition.
      String flywayActivation = environment.getProperty("spring.flyway.enabled", "true");
      if (!"true".equals(flywayActivation) && !"false".equals(flywayActivation)) {
        throw new SafeOverrideException("spring.flyway.enabled must be true or false");
      }
      boolean flywayEnabled = "true".equals(flywayActivation);
      // Use Boot's relaxed binding for configuration properties, including environment-variable
      // and command-line overrides.
      Binder binder = Binder.get(environment);
      var configuredExclusions = binder.bind("spring.autoconfigure.exclude", String[].class);
      List<String> exclusions =
          configuredExclusions.isBound() ? Arrays.asList(configuredExclusions.get()) : List.of();
      if (exclusions.contains(RecoveryControllerOwnerConfiguration.class.getName())) {
        throw new SafeOverrideException(
            "spring.autoconfigure.exclude must retain the Recovery owner configuration");
      }
      if (exclusions.contains(DataSourceAutoConfiguration.class.getName())
          || (flywayEnabled && exclusions.contains(FlywayAutoConfiguration.class.getName()))) {
        throw new SafeOverrideException(
            "spring.autoconfigure.exclude must retain the recovery datasource and enabled Flyway");
      }
      if (flywayEnabled) {
        requireMigrationExecution(binder);
      }
      String url =
          "jdbc:postgresql://"
              + host
              + ":"
              + port
              + "/firemud_recovery_control?logServerErrorDetail=false&preferQueryMode=extended&options=-c%20lock_timeout%3D10s&socketTimeout=30";
      var primaryUrl = binder.bind("spring.datasource.url", String.class);
      if (!primaryUrl.isBound() || !Objects.equals(primaryUrl.get(), url)) {
        throw new SafeOverrideException(
            "spring.datasource.url must match the dedicated recovery datasource");
      }
      requireMatchingOverride(binder, "spring.datasource.hikari.jdbc-url", url);
      String user = environment.getProperty("FIREMUD_RECOVERY_CONTROL_DB_USER");
      requireMatchingOverride(binder, "spring.datasource.username", user);
      requireMatchingOverride(binder, "spring.datasource.hikari.username", user);
      String password = databasePassword(environment);
      var literalBinder =
          new Binder(ConfigurationPropertySources.get(environment), PlaceholdersResolver.NONE);
      requireMatchingOverride(literalBinder, "spring.datasource.password", password);
      requireMatchingOverride(literalBinder, "spring.datasource.hikari.password", password);
      requireMatchingOverride(
          binder, "spring.datasource.type", "com.zaxxer.hikari.HikariDataSource");
      requireAbsent(binder, "spring.datasource.jndi-name");
      requireAbsent(binder, "spring.datasource.hikari.data-source-class-name");
      requireAbsent(binder, "spring.datasource.hikari.data-source-j-n-d-i");
      Map<String, String> dataSourceProperties =
          binder
              .bind(
                  "spring.datasource.hikari.data-source-properties",
                  Bindable.mapOf(String.class, String.class))
              .orElse(Map.of());
      if (dataSourceProperties == null || !dataSourceProperties.isEmpty()) {
        throw new SafeOverrideException(
            "spring.datasource.hikari.data-source-properties is unsupported");
      }
      // Flyway must use the very same datasource, not create an independent connection endpoint.
      requireAbsent(binder, "spring.flyway.url");
      requireAbsent(binder, "spring.flyway.user");
      requireAbsent(binder, "spring.flyway.password");
      if (Boolean.TRUE.equals(
          binder.bind("spring.flyway.baseline-on-migrate", Boolean.class).orElse(null))) {
        throw new SafeOverrideException(
            "spring.flyway.baseline-on-migrate must be disabled for the recovery datasource");
      }
    } catch (SafeOverrideException invalidOverride) {
      throw invalidOverride;
    } catch (RuntimeException invalidOverride) {
      // Binding exceptions can carry URLs and passwords in both their message and cause.
      throw new IllegalStateException(
          "Recovery database overrides must retain the dedicated datasource and shared Flyway"
              + " connection");
    }
  }

  static String databasePassword(ConfigurableEnvironment environment) {
    for (var propertySource : environment.getPropertySources()) {
      Object value = propertySource.getProperty(PASSWORD_PROPERTY);
      if (value instanceof String password) {
        return password;
      }
      if (value != null) {
        break;
      }
    }
    throw new SafeOverrideException(PASSWORD_PROPERTY + " must be set as a string");
  }

  private static void requireMigrationExecution(Binder binder) {
    String target = binder.bind("spring.flyway.target", String.class).orElse("latest");
    if (!"latest".equalsIgnoreCase(target)) {
      throw new SafeOverrideException(
          "spring.flyway.target must be latest for the recovery migrations");
    }
    if (Boolean.FALSE.equals(
        binder.bind("spring.flyway.create-schemas", Boolean.class).orElse(null))) {
      throw new SafeOverrideException(
          "spring.flyway.create-schemas must be enabled to bootstrap the recovery schema");
    }
    if (Boolean.TRUE.equals(
        binder.bind("spring.flyway.skip-executing-migrations", Boolean.class).orElse(null))) {
      throw new SafeOverrideException(
          "spring.flyway.skip-executing-migrations must be disabled for the recovery migrations");
    }
    String validateOnMigrate = "spring.flyway.validate-on-migrate";
    if (binder.bind(validateOnMigrate, String.class).isBound()
        && !Boolean.TRUE.equals(binder.bind(validateOnMigrate, Boolean.class).orElse(null))) {
      throw new SafeOverrideException(
          "spring.flyway.validate-on-migrate must be enabled for the recovery migrations");
    }
    if (!Boolean.FALSE.equals(
        binder.bind("spring.flyway.placeholder-replacement", Boolean.class).orElse(false))) {
      throw new SafeOverrideException(
          "spring.flyway.placeholder-replacement must be disabled for the recovery migrations");
    }
    String placeholderPrefix =
        binder.bind("spring.flyway.placeholder-prefix", String.class).orElse("${");
    String placeholderSuffix =
        binder.bind("spring.flyway.placeholder-suffix", String.class).orElse("}");
    if (placeholderPrefix == null
        || placeholderSuffix == null
        || placeholderPrefix.isEmpty()
        || (!"${".equals(placeholderPrefix) && placeholderPrefix.contains("${"))
        || placeholderSuffix.isEmpty()
        || placeholderSuffix.contains("${")) {
      throw new SafeOverrideException(
          "spring.flyway placeholder delimiters must not contain runtime substitutions");
    }
    if (Boolean.TRUE.equals(binder.bind("spring.flyway.group", Boolean.class).orElse(null))) {
      throw new SafeOverrideException(
          "spring.flyway.group must be disabled for the recovery migrations");
    }
    if (Boolean.TRUE.equals(binder.bind("spring.flyway.mixed", Boolean.class).orElse(null))) {
      throw new SafeOverrideException(
          "spring.flyway.mixed must be disabled for the recovery migrations");
    }
    if (Boolean.FALSE.equals(
        binder.bind("spring.flyway.execute-in-transaction", Boolean.class).orElse(null))) {
      throw new SafeOverrideException(
          "spring.flyway.execute-in-transaction must be enabled for the recovery migrations");
    }
    if (Boolean.TRUE.equals(
        binder.bind("spring.flyway.skip-default-resolvers", Boolean.class).orElse(null))) {
      throw new SafeOverrideException(
          "spring.flyway.skip-default-resolvers must be disabled for the recovery migrations");
    }
    requireMigrationNaming(binder, "spring.flyway.sql-migration-prefix", "V");
    requireMigrationNaming(binder, "spring.flyway.sql-migration-separator", "__");
    requireMigrationNaming(binder, "spring.flyway.repeatable-sql-migration-prefix", "R");
    List<String> suffixes =
        binder
            .bind("spring.flyway.sql-migration-suffixes", Bindable.listOf(String.class))
            .orElse(List.of(".sql"));
    if (!List.of(".sql").equals(suffixes)) {
      throw new SafeOverrideException(
          "spring.flyway.sql-migration-suffixes must contain only .sql");
    }
    requireAbsent(binder, "spring.flyway.dry-run-output");
    String connectionInitSql =
        binder.bind("spring.datasource.hikari.connection-init-sql", String.class).orElse(null);
    if (connectionInitSql != null && !connectionInitSql.trim().isEmpty()) {
      throw new SafeOverrideException(
          "spring.datasource.hikari.connection-init-sql must be empty for the recovery migrations");
    }
    String connectionTestQuery =
        binder.bind("spring.datasource.hikari.connection-test-query", String.class).orElse(null);
    // Hikari trims the query and uses JDBC connection validation when it is empty.
    if (connectionTestQuery != null && !connectionTestQuery.trim().isEmpty()) {
      throw new SafeOverrideException(
          "spring.datasource.hikari.connection-test-query must be empty for the recovery migrations");
    }
    var initSqls = binder.bind("spring.flyway.init-sqls", Bindable.listOf(String.class));
    if (initSqls.isBound() && !initSqls.get().isEmpty()) {
      throw new SafeOverrideException(
          "spring.flyway.init-sqls must be empty for the recovery migrations");
    }
    String encoding = binder.bind("spring.flyway.encoding", String.class).orElse(null);
    if (encoding != null) {
      try {
        if (!StandardCharsets.UTF_8.equals(Charset.forName(encoding.trim()))) {
          throw new SafeOverrideException(
              "spring.flyway.encoding must be UTF-8 for the recovery migrations");
        }
      } catch (java.nio.charset.IllegalCharsetNameException
          | java.nio.charset.UnsupportedCharsetException invalidEncoding) {
        throw new SafeOverrideException(
            "spring.flyway.encoding must be UTF-8 for the recovery migrations");
      }
    }
    if (binder.bind("spring.flyway.callback-locations", Bindable.listOf(String.class)).isBound()) {
      throw new SafeOverrideException(
          "spring.flyway.callback-locations is unsupported for the recovery migrations");
    }
    if (!List.of()
        .equals(
            binder
                .bind("spring.flyway.ignore-migration-patterns", Bindable.listOf(String.class))
                .orElse(List.of()))) {
      throw new SafeOverrideException(
          "spring.flyway.ignore-migration-patterns must be empty for complete recovery migration validation");
    }
    if (!MIGRATION_HISTORY_TABLE.equals(
        binder.bind("spring.flyway.table", String.class).orElse(MIGRATION_HISTORY_TABLE))) {
      throw new SafeOverrideException(
          "spring.flyway.table must name the dedicated recovery migration history");
    }
    if (binder.bind("spring.flyway.tablespace", String.class).isBound()) {
      throw new SafeOverrideException(
          "spring.flyway.tablespace is unsupported for the recovery migration history");
    }
    String defaultSchema =
        binder.bind("spring.flyway.default-schema", String.class).orElse(JOURNAL_SCHEMA);
    if (!JOURNAL_SCHEMA.equals(defaultSchema)) {
      throw new SafeOverrideException("spring.flyway.default-schema must be recovery_control");
    }
    List<String> schemas =
        binder
            .bind("spring.flyway.schemas", Bindable.listOf(String.class))
            .orElse(List.of(JOURNAL_SCHEMA));
    if (!List.of(JOURNAL_SCHEMA).equals(schemas)) {
      throw new SafeOverrideException("spring.flyway.schemas must contain only recovery_control");
    }
    List<String> locations =
        binder
            .bind("spring.flyway.locations", Bindable.listOf(String.class))
            .orElse(List.of(MIGRATION_LOCATION));
    if (!List.of(MIGRATION_LOCATION).equals(locations)) {
      throw new SafeOverrideException(
          "spring.flyway.locations must contain only classpath:db/recovery-control-migration");
    }
  }

  private static void requireMigrationNaming(Binder binder, String property, String expected) {
    if (!expected.equals(binder.bind(property, String.class).orElse(expected))) {
      throw new SafeOverrideException(
          property + " must retain its default for the recovery migrations");
    }
  }

  private static void requireMatchingOverride(Binder binder, String property, String expected) {
    var value = binder.bind(property, String.class);
    if (value.isBound() && !Objects.equals(value.get(), expected)) {
      throw new SafeOverrideException(property + " must match the dedicated recovery datasource");
    }
  }

  private static void requireAbsent(Binder binder, String property) {
    if (binder.bind(property, String.class).isBound()) {
      throw new SafeOverrideException(property + " is unsupported for the recovery datasource");
    }
  }

  // Only validation branches with fixed, value-free text may use this exception type.
  private static final class SafeOverrideException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private SafeOverrideException(String message) {
      super(message);
    }
  }

  private static boolean isSingleHost(String host) {
    if (host == null || host.isEmpty()) return false;
    // JDBC interpolation requires brackets around IPv6. URI parsing validates the literal without
    // performing DNS resolution; scoped/escaped addresses and URL components are not supported.
    if (host.matches("\\[[0-9a-fA-F:.]+\\]")) {
      try {
        return URI.create("http://" + host).getHost() != null;
      } catch (IllegalArgumentException invalidLiteral) {
        return false;
      }
    }
    if (host.matches("[0-9]+(?:\\.[0-9]+){3}")) {
      for (String octet : host.split("\\.")) {
        if (octet.length() > 3 || Integer.parseInt(octet) > 255) return false;
      }
      return true;
    }
    return host.length() <= 253
        && host.matches(
            "[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*\\.?");
  }

  @Override
  public int getOrder() {
    return Ordered.LOWEST_PRECEDENCE;
  }
}
