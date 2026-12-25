package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Optional;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtReadinessTrustBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ReceiverUnavailableException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AccountDeployedSignerReadinessScopeTest {
  @ParameterizedTest
  @ValueSource(strings = {"", "environment", "cluster", "namespace", "clusterUid", "namespaceUid"})
  void everyProtectedBindingMustNameTheSameEnvironment(String changed) {
    var serving = mock(AccountJwtJwksApiBinding.ParsedBinding.class);
    when(serving.environmentId()).thenReturn("live");
    when(serving.clusterId()).thenReturn("cluster-1");
    when(serving.namespace()).thenReturn("games");
    when(serving.expectedClusterIncarnationUid()).thenReturn("cluster-uid");
    when(serving.expectedNamespaceUid()).thenReturn("namespace-uid");
    var api = mock(AccountJwtJwksApiBinding.class);
    when(api.current()).thenReturn(serving);

    var materializer = materializer(changed);
    var harness = harness("");
    var otherHarness = harness(changed);

    var scope = new AccountDeployedSignerReadinessScope(api, materializer, "games");
    if (changed.isEmpty()) {
      assertThatCode(scope::requireCurrent).doesNotThrowAnyException();
      assertThatCode(() -> scope.requireHarnessBinding(harness)).doesNotThrowAnyException();
      when(materializer.current()).thenReturn(Optional.empty());
      assertThatThrownBy(scope::requireCurrent).isInstanceOf(ReceiverUnavailableException.class);
    } else {
      // A harness from elsewhere is refused even while the deployed signer itself is current.
      var current = new AccountDeployedSignerReadinessScope(api, materializer(""), "games");
      assertThatCode(() -> current.requireHarnessBinding(harness)).doesNotThrowAnyException();
      assertThatThrownBy(() -> current.requireHarnessBinding(otherHarness))
          .isInstanceOf(ReceiverUnavailableException.class);
      assertThatThrownBy(scope::requireCurrent).isInstanceOf(ReceiverUnavailableException.class);
      assertThatThrownBy(() -> scope.requireHarnessBinding(harness))
          .isInstanceOf(ReceiverUnavailableException.class);
    }
  }

  private static AccountJwtSignerMaterializerTrustBinding materializer(String changed) {
    var owner = mock(AccountJwtSignerMaterializerTrustBinding.Binding.class);
    when(owner.environmentId()).thenReturn(value(changed, "environment", "live"));
    when(owner.clusterId()).thenReturn(value(changed, "cluster", "cluster-1"));
    when(owner.namespace()).thenReturn(value(changed, "namespace", "games"));
    when(owner.expectedClusterIncarnationUid())
        .thenReturn(value(changed, "clusterUid", "cluster-uid"));
    when(owner.expectedNamespaceUid()).thenReturn(value(changed, "namespaceUid", "namespace-uid"));
    var materializer = mock(AccountJwtSignerMaterializerTrustBinding.class);
    when(materializer.current()).thenReturn(Optional.of(owner));
    return materializer;
  }

  private static AccountJwtReadinessTrustBinding.Binding harness(String changed) {
    var harness = mock(AccountJwtReadinessTrustBinding.Binding.class);
    when(harness.environmentId()).thenReturn(value(changed, "environment", "live"));
    when(harness.clusterId()).thenReturn(value(changed, "cluster", "cluster-1"));
    when(harness.namespace()).thenReturn(value(changed, "namespace", "games"));
    when(harness.expectedClusterIncarnationUid())
        .thenReturn(value(changed, "clusterUid", "cluster-uid"));
    when(harness.expectedNamespaceUid())
        .thenReturn(value(changed, "namespaceUid", "namespace-uid"));
    return harness;
  }

  private static String value(String changed, String field, String expected) {
    return field.equals(changed) ? "other" : expected;
  }
}
