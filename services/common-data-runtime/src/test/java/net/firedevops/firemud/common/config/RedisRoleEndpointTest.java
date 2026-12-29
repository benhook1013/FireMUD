package net.firedevops.firemud.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Objects;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class RedisRoleEndpointTest {
  @ParameterizedTest
  @ValueSource(strings = {"%zz", " "})
  void malformedCredentialBearingUrlDoesNotExposeCredentials(
      String malformedPart, CapturedOutput output) {
    var sentinel = "REVIEW_SENTINEL_DUMMY_ONLY";
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(RedisRoleAutoConfiguration.class))
        .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
        .withUserConfiguration(CacheRedisConfiguration.class)
        .withPropertyValues(
            "firemud.redis.cache.url=redis://user:"
                + sentinel
                + malformedPart
                + "@cache.invalid:6379")
        .run(context -> {
          assertThat(context).hasFailed();
          var failure = Objects.requireNonNull(context.getStartupFailure());
          assertThat(failure)
              .hasRootCauseInstanceOf(IllegalArgumentException.class)
              .hasRootCauseMessage("A Redis role URL is malformed");
          var trace = new StringWriter();
          failure.printStackTrace(new PrintWriter(trace));
          assertThat(trace.toString()).doesNotContain(sentinel);
          assertThat(output.getAll()).doesNotContain(sentinel);
        });
  }
}
