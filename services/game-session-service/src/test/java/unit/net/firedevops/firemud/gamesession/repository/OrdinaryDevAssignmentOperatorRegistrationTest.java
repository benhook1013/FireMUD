package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.gamesession.v1.AssignPreseededOperationRequest;
import org.junit.jupiter.api.Test;

class OrdinaryDevAssignmentOperatorRegistrationTest {
  @Test
  void exactSingleOperationAndInstallerPeerOnly() throws Exception {
    var id = UUID.randomUUID();
    var request =
        AssignPreseededOperationRequest.newBuilder()
            .addSchemaVersion(1)
            .addOperatorOperationId(id.toString())
            .build();
    assertThat(OrdinaryDevAssignmentOperatorRegistration.operation(request)).isEqualTo(id);
    assertThatThrownBy(() ->
            OrdinaryDevAssignmentOperatorRegistration.operation(
                request.toBuilder().addOperatorOperationId(id.toString()).build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            OrdinaryDevAssignmentOperatorRegistration.operation(
                request.toBuilder()
                    .clearOperatorOperationId()
                    .addOperatorOperationId("00000000-0000-0000-0000-000000000000")
                    .build()))
        .isInstanceOf(IllegalArgumentException.class);
    var cert = mock(X509Certificate.class);
    String uri = "spiffe://firemud/ns/playable-dev/sa/playable-dev-installation-operator";
    when(cert.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6, uri)));
    assertThat(OrdinaryDevAssignmentOperatorRegistration.exactOperator(cert)).isTrue();
    when(cert.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6, uri), List.of(6, uri)));
    assertThat(OrdinaryDevAssignmentOperatorRegistration.exactOperator(cert)).isFalse();
    when(cert.getSubjectAlternativeNames())
        .thenReturn(
            List.of(List.of(6, "spiffe://firemud/ns/playable-dev/sa/game-session-service")));
    assertThat(OrdinaryDevAssignmentOperatorRegistration.exactOperator(cert)).isFalse();
  }
}
