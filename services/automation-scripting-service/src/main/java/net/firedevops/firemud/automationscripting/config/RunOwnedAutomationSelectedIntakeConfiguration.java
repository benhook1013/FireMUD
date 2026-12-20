package net.firedevops.firemud.automationscripting.config;

import io.grpc.BindableService;
import java.util.Map;
import net.firedevops.firemud.automationscripting.sourceintake.AutomationEmptySelectedSourceIntakeRepository;
import net.firedevops.firemud.automationscripting.sourceintake.AutomationEmptySelectedSourceIntakeService;
import net.firedevops.firemud.automationscripting.sourceintake.AutomationEmptySelectedSourceIntakeTerminalReadService;
import net.firedevops.firemud.automationscripting.sourceintake.AutomationSelectedEmptyPublicationDigestService;
import net.firedevops.firemud.automationscripting.sourceintake.AutomationSelectedSourceIntakeCommandGrpcService;
import net.firedevops.firemud.automationscripting.sourceintake.AutomationSelectedSourceIntakeTerminalReadGrpcService;
import net.firedevops.firemud.automationscripting.v1.AutomationScriptingServiceGrpc;
import net.firedevops.firemud.automationscripting.v1.AutomationSelectedSourceIntakeCommandServiceGrpc;
import net.firedevops.firemud.automationscripting.v1.AutomationSelectedSourceIntakeTerminalReadServiceGrpc;
import net.firedevops.firemud.common.account.sourceintake.AccountSelectedOwnerIntakeAuthorizationGrpcClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.publication.WorldSelectedOwnerInventoryGrpcClient;
import net.firedevops.firemud.common.runtimecatalog.RunOwnedRuntimeCatalogTransport;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("installed-play-kind & run-owned-kind-runtime-catalog & !prod & !production")
@ConditionalOnExpression(
    RunOwnedRuntimeCatalogTransport.ENABLED
        + " and ${firemud.smoke.kind-selected-owner-intake.enabled:false}"
        + " and !${firemud.pre-v1.gate-waivers.enabled:false}")
final class RunOwnedAutomationSelectedIntakeConfiguration {
  private final String namespace;

  RunOwnedAutomationSelectedIntakeConfiguration(
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    if (!"dev".equals(namespace)) {
      throw new IllegalArgumentException("Installed selected Automation intake requires dev");
    }
    this.namespace = namespace;
  }

  @Bean
  OwnerMethods installedAutomationOwnerMethods() {
    return new OwnerMethods(
        Map.of(
            AutomationSelectedSourceIntakeCommandServiceGrpc.getRetainSelectedSourceMethod()
                .getFullMethodName(),
            "game-design-service",
            AutomationSelectedSourceIntakeTerminalReadServiceGrpc
                .getReadSelectedSourceIntakeTerminalMethod()
                .getFullMethodName(),
            "account-service",
            AutomationScriptingServiceGrpc.getGetDraftDesignDigestMethod().getFullMethodName(),
            "game-design-service"));
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  AccountSelectedOwnerIntakeAuthorizationGrpcClient installedAutomationAccountRead(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels) {
    return new AccountSelectedOwnerIntakeAuthorizationGrpcClient(
        endpoints, tls, channels, namespace);
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  WorldSelectedOwnerInventoryGrpcClient installedAutomationWorldRead(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels) {
    return new WorldSelectedOwnerInventoryGrpcClient(endpoints, tls, channels, namespace);
  }

  @Bean
  AutomationEmptySelectedSourceIntakeRepository installedAutomationSourceRepository(
      DSLContext dsl) {
    return new AutomationEmptySelectedSourceIntakeRepository(dsl);
  }

  @Bean
  BindableService installedAutomationSourceIntake(
      AutomationEmptySelectedSourceIntakeRepository repository,
      AccountSelectedOwnerIntakeAuthorizationGrpcClient account,
      WorldSelectedOwnerInventoryGrpcClient world) {
    var owner =
        new AutomationEmptySelectedSourceIntakeService(repository, account, world, namespace);
    return RunOwnedRuntimeCatalogTransport.bind(
        new AutomationSelectedSourceIntakeCommandGrpcService(owner, namespace), namespace);
  }

  @Bean
  BindableService installedAutomationSourceTerminal(
      AutomationEmptySelectedSourceIntakeRepository repository) {
    var owner = new AutomationEmptySelectedSourceIntakeTerminalReadService(repository, namespace);
    return RunOwnedRuntimeCatalogTransport.bind(
        new AutomationSelectedSourceIntakeTerminalReadGrpcService(owner), namespace);
  }

  @Bean
  AutomationSelectedEmptyPublicationDigestService installedAutomationPublicationDigest(
      AutomationEmptySelectedSourceIntakeRepository repository) {
    return new AutomationSelectedEmptyPublicationDigestService(namespace, repository);
  }

  record OwnerMethods(Map<String, String> callers) {}
}
