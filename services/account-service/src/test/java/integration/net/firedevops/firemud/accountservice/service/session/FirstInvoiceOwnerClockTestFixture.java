package net.firedevops.firemud.accountservice.service.session;

import java.time.Clock;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository;
import net.firedevops.firemud.accountservice.repository.StripeEventInboxRepository;
import net.firedevops.firemud.accountservice.service.AccountHostingSubscriptionLifecycleService;
import org.springframework.transaction.PlatformTransactionManager;

/** Exposes the ordinary checkout owner with the same controlled clock as its repository fixture. */
public final class FirstInvoiceOwnerClockTestFixture {
  private FirstInvoiceOwnerClockTestFixture() {}

  public static AccountHostingFirstInvoicePaymentService owner(
      AccountControlUiActorService actors,
      AccountRecentReauthenticationService reauthentication,
      AccountHostingFirstInvoicePaymentRepository payments,
      StripeEventInboxRepository inbox,
      StripeHostingFirstInvoicePaymentClient provider,
      StripeHostingWebhookVerifier verifier,
      AccountHostingSubscriptionLifecycleService lifecycle,
      PlatformTransactionManager transactionManager,
      Clock clock) {
    return new AccountHostingFirstInvoicePaymentService(
        actors,
        reauthentication,
        payments,
        inbox,
        provider,
        verifier,
        lifecycle,
        transactionManager,
        clock);
  }
}
