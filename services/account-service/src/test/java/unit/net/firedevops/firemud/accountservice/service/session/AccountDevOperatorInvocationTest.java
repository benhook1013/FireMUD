package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import java.security.cert.X509Certificate;
import java.util.List;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.junit.jupiter.api.Test;

class AccountDevOperatorInvocationTest {
  @Test
  void exactDedicatedCertificateNeverBecomesGenericWorkloadIdentity() throws Exception {
    var certificate = mock(X509Certificate.class);
    String uri = AccountDevOperatorInvocation.URI;
    when(certificate.getSubjectAlternativeNames()).thenReturn(List.<List<?>>of(List.of(6, uri)));
    assertThat(AccountDevOperatorInvocation.exactOperator(certificate)).isTrue();
    assertThat(GrpcPeerIdentity.parseUri(uri)).isEmpty();
    for (var unexpected :
        List.of(
            List.<List<?>>of(List.of(6, uri.replace("playable-dev/", "prod/"))),
            List.<List<?>>of(List.of(6, uri), List.of(6, uri)),
            List.<List<?>>of(
                List.of(
                    6, uri.replace("playable-dev-installation-operator", "spring-cloud-gateway"))),
            List.<List<?>>of(List.of(2, uri)))) {
      when(certificate.getSubjectAlternativeNames()).thenReturn(unexpected);
      assertThat(AccountDevOperatorInvocation.exactOperator(certificate)).isFalse();
    }
  }

  @Test
  void fabricatedGatewayContextCannotAuthorizeOperatorPhaseOrTouchIssuer() {
    var issuer = mock(AccountControlUiIssuanceService.class);
    var recent = mock(AccountRecentReauthenticationService.class);
    var terms = mock(AccountHostedTermsService.class);
    var phases = mock(AccountDevAuthoringPhaseDriver.class);
    var runner =
        new AccountDevHumanAuthoringPhaseRunner(
            true, "playable-dev", issuer, recent, terms, phases);
    assertThatThrownBy(() -> runner.createTenant(null, null, null))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> runner.deliverInitialDraftSource(null, null))
        .isInstanceOf(IllegalStateException.class);
    var gateway =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/playable-dev/sa/spring-cloud-gateway")
            .orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, gateway)
        .run(() -> {
          assertThatThrownBy(AccountDevOperatorInvocation::requireCurrent)
              .isInstanceOf(IllegalStateException.class);
          assertThatThrownBy(() -> runner.createTenant(null, null, null))
              .isInstanceOf(IllegalStateException.class);
          assertThatThrownBy(() -> runner.deliverInitialDraftSource(null, null))
              .isInstanceOf(IllegalStateException.class);
        });
    verifyNoInteractions(issuer, recent, terms, phases);
  }
}
