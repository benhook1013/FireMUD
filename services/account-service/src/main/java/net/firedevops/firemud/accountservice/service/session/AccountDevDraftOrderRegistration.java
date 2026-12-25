package net.firedevops.firemud.accountservice.service.session;

import io.grpc.Server;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.accountservice.authordraft.AccountDraftCommitOrderReadGrpcService;
import net.firedevops.firemud.accountservice.authordraft.AccountDraftCommitOrderReadService;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Explicit unstarted listener for the two owner callbacks a reviewed Draft commit needs. Game
 * Design claims the original order with the creator credential; World only reads the held order.
 * Each existing owner checks its own exact peer.
 */
final class AccountDevDraftOrderRegistration {
  private AccountDevDraftOrderRegistration() {}

  static Server createUnstarted(
      boolean enabled,
      String namespace,
      String privateAddress,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      AccountControlUiActorService actors,
      AccountHostedTermsService terms,
      DraftAuthorizationFenceRepository fences,
      PlatformTransactionManager transactions) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
        enabled, namespace, privateAddress);
    String ns = DevOperatorAction.NAMESPACE;
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        true,
        ns,
        privateAddress,
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.ACCOUNT_DRAFT_ORDER,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        List.of(
            new AccountOriginalDraftOrderGrpcService(
                    new AccountOriginalDraftOrderService(Objects.requireNonNull(actors), ns),
                    Objects.requireNonNull(terms),
                    ns)
                .bindService(),
            new AccountDraftCommitOrderReadGrpcService(
                    new AccountDraftCommitOrderReadService(
                        Objects.requireNonNull(fences), Objects.requireNonNull(transactions), ns),
                    ns)
                .bindService()));
  }
}
