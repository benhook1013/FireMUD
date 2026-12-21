package net.firedevops.firemud.accountservice.repository;

import java.time.Instant;
import java.util.Objects;
import net.firedevops.firemud.accountservice.client.StripeVerifiedPaymentIntent;

/**
 * Immutable retained webhook receipt; pending means no provider or billing correlation was made.
 */
public record StripeEventInboxRecord(
    String providerEventId,
    StripeVerifiedPaymentIntent successfulPaymentIntent,
    String payloadSha256,
    String eventType,
    long eventCreatedAtEpochSeconds,
    String providerApiVersion,
    boolean livemode,
    Instant receivedAt,
    String processingStatus) {
  public static final String PENDING = "PENDING";

  public StripeEventInboxRecord {
    requireNonblank(providerEventId, "Stripe event ID");
    requireNonblank(payloadSha256, "Stripe payload digest");
    requireNonblank(eventType, "Stripe event type");
    Objects.requireNonNull(receivedAt, "local received timestamp is required");
    if (!PENDING.equals(processingStatus)) {
      throw new IllegalArgumentException("Stripe intake receipts must remain pending");
    }
    if (!payloadSha256.matches("sha256:[0-9a-f]{64}")) {
      throw new IllegalArgumentException("Stripe payload digest has an invalid shape");
    }
    if (successfulPaymentIntent != null && !"payment_intent.succeeded".equals(eventType)) {
      throw new IllegalArgumentException(
          "Only a signed payment success retains PaymentIntent facts");
    }
  }

  private static void requireNonblank(String value, String label) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(label + " must not be blank");
    }
  }
}
