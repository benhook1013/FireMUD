package net.firedevops.firemud.accountservice.service.session;

import java.util.Objects;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding.ParsedBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtReadinessTrustBinding.Binding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ReceiverUnavailableException;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;

/**
 * Ordinary deployment scope: the separately mounted Kubernetes API, materializer and harness
 * bindings must all name the same environment, cluster and namespace incarnation as this workload.
 */
public final class AccountDeployedSignerReadinessScope implements AccountSignerReadinessScope {
  private final AccountJwtJwksApiBinding api;
  private final AccountJwtSignerMaterializerTrustBinding materializer;
  private final String namespace;

  public AccountDeployedSignerReadinessScope(
      AccountJwtJwksApiBinding api,
      AccountJwtSignerMaterializerTrustBinding materializer,
      String namespace) {
    this.api = Objects.requireNonNull(api);
    this.materializer = Objects.requireNonNull(materializer);
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("An exact Account workload namespace is required");
    }
    this.namespace = namespace;
  }

  @Override
  public void requireCurrent() {
    var owner = materializer.current().orElseThrow(ReceiverUnavailableException::new);
    requireSameScope(
        owner.environmentId(),
        owner.clusterId(),
        owner.namespace(),
        owner.expectedClusterIncarnationUid(),
        owner.expectedNamespaceUid());
  }

  @Override
  public void requireHarnessBinding(Binding harness) {
    requireSameScope(
        harness.environmentId(),
        harness.clusterId(),
        harness.namespace(),
        harness.expectedClusterIncarnationUid(),
        harness.expectedNamespaceUid());
  }

  private void requireSameScope(
      String environment,
      String cluster,
      String bindingNamespace,
      String clusterUid,
      String namespaceUid) {
    ParsedBinding serving = api.current();
    if (!namespace.equals(serving.namespace())
        || !namespace.equals(bindingNamespace)
        || !environment.equals(serving.environmentId())
        || !cluster.equals(serving.clusterId())
        || !clusterUid.equals(serving.expectedClusterIncarnationUid())
        || !namespaceUid.equals(serving.expectedNamespaceUid())) {
      throw new ReceiverUnavailableException();
    }
  }
}
