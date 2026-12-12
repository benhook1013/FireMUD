package net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AccountHostingFirstInvoicePaymentTest {
  @Test
  void retainsTheLongestWalletPaymentMethodReference() {
    String paymentMethod = "pm_" + "a".repeat(252);
    Instant captured = Instant.parse("2026-01-02T03:04:05Z");
    String digest = "sha256:" + "a".repeat(64);
    AccountHostingFirstInvoicePayment invoice =
        new AccountHostingFirstInvoicePayment(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1,
            "sub_fixture",
            "cus_fixture",
            paymentMethod,
            "in_fixture",
            "pi_fixture",
            2500,
            "usd",
            digest,
            "price_fixture",
            1,
            1,
            digest,
            false,
            captured,
            captured.plusSeconds(60));

    assertThat(invoice.providerPaymentMethodId()).isEqualTo(paymentMethod);
  }
}
