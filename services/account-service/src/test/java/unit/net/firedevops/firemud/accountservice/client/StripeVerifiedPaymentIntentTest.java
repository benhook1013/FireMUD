package net.firedevops.firemud.accountservice.client;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class StripeVerifiedPaymentIntentTest {
  @Test
  void replayAcceptsOnlyEquivalentDecimalValuesWithinTheOriginalTokenClass() {
    var original = evidence("1000.0", "1000.00");
    assertThat(original.matchesReplayEvidence(evidence("1e3", "1000.000"))).isTrue();
    assertThat(original.matchesReplayEvidence(evidence("1000", "1000.000"))).isFalse();
    assertThat(original.matchesReplayEvidence(evidence("1000.0", "1000"))).isFalse();
    assertThat(original.matchesReplayEvidence(evidence("1000.10", "1000.00"))).isFalse();
    assertThat(evidence("1000", "1000").matchesReplayEvidence(evidence("1000", "1000"))).isTrue();
  }

  private static StripeVerifiedPaymentIntent evidence(String amount, String received) {
    return StripeVerifiedPaymentIntent.fromJson(
        """
        {"id":"pi_example","object":"payment_intent","status":"succeeded",
         "livemode":false,"customer":"cus_example","payment_method":"pm_example",
         "amount":%s,"amount_received":%s,"currency":"usd"}
        """
            .formatted(amount, received));
  }
}
