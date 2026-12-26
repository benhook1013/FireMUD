package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

class OrdinaryFirstWalkPlaySwitchesTest {
  private static final String BINDING =
      OrdinaryFirstWalkPlaySwitches.BINDING_ID + "=sha256:" + "a".repeat(64);

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(Switches.class);

  @Test
  void launchingAloneNeedsNoneOfThem() {
    runner.run(context -> assertThat(context).hasNotFailed());
    runner
        .withPropertyValues("firemud.canonical-gameplay-roster-owner-read.enabled=true")
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  void theCompleteSetStartsAndEverySingleGapIsNamed() {
    var complete = complete();
    runner.withPropertyValues(complete).run(context -> assertThat(context).hasNotFailed());
    for (var setting : complete) {
      var name = setting.substring(0, setting.indexOf('='));
      var others = Arrays.stream(complete).filter(other -> !other.equals(setting));
      refuses(name, others.toArray(String[]::new));
    }
  }

  @Test
  void signInAloneAndSecondLoginOwnersAreRefused() {
    refuses(OrdinaryFirstWalkPlaySwitches.ADMISSION, OrdinaryFirstWalkPlaySwitches.LOGIN + "=true");
    for (var other :
        List.of(
            "firemud.game-session.initial-gameplay-login.protected-sources.enabled",
            "firemud.pre-v1.gate-waivers.enabled")) {
      refuses(
          other + "=false",
          Stream.concat(Arrays.stream(complete()), Stream.of(other + "=true"))
              .toArray(String[]::new));
    }
  }

  @Test
  void aCacheAgeThatTheKeyReaderWouldRefuseIsNamed() {
    var name = OrdinaryFirstWalkPlaySwitches.CACHE_AGE;
    for (var age : List.of("1999", "300001", "a minute")) {
      refuses(
          name,
          Arrays.stream(complete())
              .map(setting -> setting.startsWith(name) ? name + "=" + age : setting)
              .toArray(String[]::new));
    }
  }

  private void refuses(String named, String... settings) {
    runner
        .withPropertyValues(settings)
        .run(context -> assertThat(context).as(named).getFailure().hasStackTraceContaining(named));
  }

  private static String[] complete() {
    return Stream.concat(
            OrdinaryFirstWalkPlaySwitches.SWITCHES.stream().map(name -> name + "=true"),
            Stream.of(
                BINDING,
                OrdinaryFirstWalkPlaySwitches.CACHE_AGE + "=60000",
                "firemud.services.account-service="
                    + FirstWalkWorkload.endpoint("account-service", 6565)))
        .toArray(String[]::new);
  }

  @Configuration(proxyBeanMethods = false)
  static class Switches {
    @Bean
    static OrdinaryFirstWalkPlaySwitches switches(Environment environment) {
      return new OrdinaryFirstWalkPlaySwitches(environment);
    }
  }
}
