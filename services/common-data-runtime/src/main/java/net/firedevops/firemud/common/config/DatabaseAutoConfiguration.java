package net.firedevops.firemud.common.config;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;

@AutoConfiguration
@AutoConfigureBefore(
    name = {
      "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
      "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
      "org.springframework.boot.sql.autoconfigure.flyway.FlywayAutoConfiguration"
    })
@EnableConfigurationProperties(PostgresProperties.class)
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification = "Properties are injected and not modified")
public final class DatabaseAutoConfiguration {
  private final PostgresProperties postgres;

  public DatabaseAutoConfiguration(PostgresProperties postgres) {
    this.postgres = Objects.requireNonNull(postgres);
  }

  @Bean
  @ConditionalOnProperty(
      prefix = "firemud.database",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = true)
  @ConditionalOnClass(name = "org.postgresql.Driver")
  public DataSource dataSource() {
    String url =
        String.format(
            "jdbc:postgresql://%s:%d/%s?currentSchema=%s",
            postgres.getHost(), postgres.getPort(), postgres.getDatabase(), postgres.getSchema());
    return DataSourceBuilder.create()
        .url(url)
        .username(postgres.getUsername())
        .password(postgres.getPassword())
        .build();
  }
}
