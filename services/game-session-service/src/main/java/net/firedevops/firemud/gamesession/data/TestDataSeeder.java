package net.firedevops.firemud.gamesession.data;

import lombok.RequiredArgsConstructor;
import net.firedevops.firemud.gamesession.entity.FeatureFlag;
import net.firedevops.firemud.gamesession.repository.FeatureFlagRepository;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Seeds deterministic smoke metadata when local compose explicitly enables it. */
@Component
@ConditionalOnProperty(
    prefix = "firemud.smoke.seed-demo-runtime",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = false)
@RequiredArgsConstructor
public class TestDataSeeder implements ApplicationRunner {
  private final FeatureFlagRepository featureFlagRepository;

  @Override
  @Transactional
  public void run(ApplicationArguments args) {
    FeatureFlag flag =
        featureFlagRepository.findByTenantIdAndName(1L, "double_xp").orElseGet(FeatureFlag::new);
    flag.setTenantId(1L);
    flag.setName("double_xp");
    flag.setEnabled(true);
    featureFlagRepository.save(flag);
  }
}
