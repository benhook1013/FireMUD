package net.firedevops.firemud.entitymanagement.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.grpc.BindableService;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.security.CanonicalPreseededActorAssignmentPeerInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class RunOwnedPreseededActorAssignmentReadsConfigurationTest {
  private static final String FIXTURE = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true";
  private static final String READS = "FIREMUD_SMOKE_PRESEEDED_ACTOR_READS_ENABLED=true";
  private final ApplicationContextRunner context =
      new ApplicationContextRunner()
          .withUserConfiguration(RunOwnedPreseededActorReadsConfiguration.class)
          .withBean(CharacterRepository.class, () -> mock(CharacterRepository.class));

  @Test
  void fixtureAndReadOptInsAreBothRequired() {
    context.run(application -> assertThat(application).doesNotHaveBean(BindableService.class));
    context
        .withPropertyValues(FIXTURE)
        .run(application -> assertThat(application).doesNotHaveBean(BindableService.class));
    context
        .withPropertyValues(READS)
        .run(application -> assertThat(application).doesNotHaveBean(BindableService.class));
  }

  @Test
  void bindsOnlyTheTwoReadMethodsForTheRun() {
    context
        .withPropertyValues(
            FIXTURE,
            READS,
            "firemud.grpc.workload-namespace=test",
            "FIREMUD_SMOKE_RUN_ID=run-1",
            "spring.grpc.server.ssl.enabled=true",
            "spring.grpc.server.ssl.client-auth=REQUIRE")
        .run(
            application -> {
              assertThat(application).hasSingleBean(BindableService.class);
              var service = application.getBean(BindableService.class).bindService();
              assertThat(service.getMethods())
                  .extracting(method -> method.getMethodDescriptor().getFullMethodName())
                  .containsExactlyInAnyOrder(
                      CanonicalPreseededActorAssignmentPeerInterceptor.RECEIPT_READ_METHOD_NAME,
                      CanonicalPreseededActorAssignmentPeerInterceptor
                          .RUNTIME_REFERENCE_READ_METHOD_NAME);
            });
  }

  @Test
  void optInFailsWithoutClientCertificateAuthentication() {
    context
        .withPropertyValues(
            FIXTURE,
            READS,
            "firemud.grpc.workload-namespace=test",
            "FIREMUD_SMOKE_RUN_ID=run-1",
            "spring.grpc.server.ssl.enabled=true",
            "spring.grpc.server.ssl.client-auth=OPTIONAL")
        .run(
            application ->
                assertThat(application)
                    .getFailure()
                    .hasRootCauseMessage("Fixture preseeded actor reads require a run and mTLS"));
  }
}
