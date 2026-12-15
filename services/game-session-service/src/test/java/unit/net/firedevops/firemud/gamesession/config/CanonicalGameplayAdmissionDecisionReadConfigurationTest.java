package net.firedevops.firemud.gamesession.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import net.firedevops.firemud.gamesession.service.impl.CanonicalGameplayAdmissionDecisionReadGrpcService;
import net.firedevops.firemud.gamesession.v1.CanonicalGameplayAdmissionDecisionReadServiceGrpc;
import org.junit.jupiter.api.Test;

class CanonicalGameplayAdmissionDecisionReadConfigurationTest {
  @Test
  void bindsOnlyTheFourSupportedAccountReads() {
    var receiver = mock(CanonicalGameplayAdmissionDecisionReadGrpcService.class);
    var binding =
        CanonicalGameplayAdmissionDecisionReadConfiguration.bindSpringDecisionReads(receiver);
    var service = CanonicalGameplayAdmissionDecisionReadServiceGrpc.SERVICE_NAME;
    assertThat(binding.getServiceDescriptor().getName()).isEqualTo(service);
    assertThat(
            binding.getMethods().stream()
                .map(method -> method.getMethodDescriptor().getFullMethodName()))
        .containsExactlyInAnyOrder(
            service + "/ListVisiblePublicProductionAdmissionTargets",
            service + "/ResolvePublishedRealmAdmissionTarget",
            service + "/GetPublishedRealmAdmissionOwnerRead",
            service + "/GetCanonicalGameplayAdmissionDecision");
  }
}
