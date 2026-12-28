package net.firedevops.firemud.springcloudgateway.health;

import java.util.Map;
import net.firedevops.firemud.common.health.DependencyReadinessSupport;
import net.firedevops.firemud.common.health.ReadinessTransitionTracker;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenAdmissionMonitor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/** Readiness contribution for first-party gameplay admission through the Gateway. */
@Component("gameplayRouteReadiness")
public class GameplayRouteReadinessHealthIndicator implements HealthIndicator {
  private static final String COMPONENT = "spring-cloud-gateway";
  private static final String CONTRACT = "Gateway /ws/game upgrade";
  private static final String UNAVAILABLE_REASON =
      "Canonical Account connect-context production, shared replay fencing, and dedicated Gateway "
          + "signing keys are not qualified, or the replay quarantine is still in force";

  private final ReadinessTransitionTracker readinessTransitionTracker;

  private final ConnectTokenAdmissionMonitor admission;

  @Autowired
  public GameplayRouteReadinessHealthIndicator(
      ReadinessTransitionTracker readinessTransitionTracker,
      ObjectProvider<ConnectTokenAdmissionMonitor> admission) {
    this(readinessTransitionTracker, admission.getIfAvailable());
  }

  GameplayRouteReadinessHealthIndicator(
      ReadinessTransitionTracker readinessTransitionTracker,
      @Nullable ConnectTokenAdmissionMonitor admission) {
    this.admission = admission;
    this.readinessTransitionTracker = readinessTransitionTracker;
  }

  @Override
  public org.springframework.boot.health.contributor.Health health() {
    if (admission != null && admission.open()) {
      return DependencyReadinessSupport.recordUp(
          readinessTransitionTracker,
          COMPONENT,
          CONTRACT,
          Map.of(
              "gameplayRoute",
              DependencyReadinessSupport.upDependency(
                  "websocketUpgrade", "first-party admission", "OPEN")));
    }
    return DependencyReadinessSupport.recordOutOfService(
        readinessTransitionTracker,
        COMPONENT,
        CONTRACT,
        "gameplayRoute",
        Map.of(
            "gameplayRoute",
            DependencyReadinessSupport.downDependency(
                "websocketUpgrade", "first-party admission", UNAVAILABLE_REASON)));
  }
}
