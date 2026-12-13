package net.firedevops.firemud.accountservice.client;

import java.math.BigDecimal;
import java.util.Objects;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Allowlisted PaymentIntent facts from a signed Stripe event. Checkout checks required facts. */
public record StripeVerifiedPaymentIntent(
    String id,
    String object,
    String status,
    Boolean livemode,
    String customer,
    String paymentMethod,
    Number amount,
    Number amountReceived,
    String currency) {
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
          .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
          .build();

  /** Validates the raw envelope after authenticating the exact signed bytes. */
  static JsonNode readVerifiedEvent(String payload) {
    JsonNode event;
    try {
      event = JSON.readTree(payload);
    } catch (JacksonException malformed) {
      // Do not expose any signed event content through a parser error.
      throw new IllegalArgumentException("Verified Stripe event must be valid JSON");
    }
    if (event == null || !event.isObject()) {
      throw new IllegalArgumentException("Verified Stripe event must be a JSON object");
    }
    JsonNode object = event.path("object");
    if (!(object.isMissingNode() || object.isNull() || object.isTextual())) {
      throw new IllegalArgumentException("Verified Stripe event must be valid JSON");
    }
    JsonNode created = event.path("created");
    JsonNode apiVersion = event.path("api_version");
    if (!event.path("id").isTextual()
        || !event.path("type").isTextual()
        || !created.isIntegralNumber()
        || !created.canConvertToLong()
        || !event.path("livemode").isBoolean()
        || !(apiVersion.isMissingNode() || apiVersion.isNull() || apiVersion.isTextual())) {
      throw new IllegalArgumentException("Verified Stripe event lacks required envelope fields");
    }
    return event;
  }

  static StripeVerifiedPaymentIntent fromVerifiedEvent(JsonNode event) {
    JsonNode node = event.path("data").path("object");
    return node.isObject() ? parseIntent(node) : null;
  }

  /** Reads a retained projection. Parsing does not authenticate the original delivery. */
  public static StripeVerifiedPaymentIntent fromJson(String json) {
    JsonNode node = readJson(json);
    if (!node.isObject()) {
      throw new IllegalArgumentException("Stripe PaymentIntent evidence must be an object");
    }
    return parseIntent(node);
  }

  public String toJson() {
    ObjectNode node = JSON.createObjectNode();
    node.put("id", id);
    node.put("object", object);
    node.put("status", status);
    node.put("livemode", livemode);
    node.put("customer", customer);
    node.put("payment_method", paymentMethod);
    node.set("amount", JSON.valueToTree(amount));
    node.set("amount_received", JSON.valueToTree(amountReceived));
    node.put("currency", currency);
    return JSON.writeValueAsString(node);
  }

  /** Compare verified redeliveries without changing the retained first receipt or token class. */
  public boolean matchesReplayEvidence(StripeVerifiedPaymentIntent other) {
    return other != null
        && Objects.equals(id, other.id)
        && Objects.equals(object, other.object)
        && Objects.equals(status, other.status)
        && Objects.equals(livemode, other.livemode)
        && Objects.equals(customer, other.customer)
        && Objects.equals(paymentMethod, other.paymentMethod)
        && sameAmountToken(amount, other.amount)
        && sameAmountToken(amountReceived, other.amountReceived)
        && Objects.equals(currency, other.currency);
  }

  private static boolean sameAmountToken(Number left, Number right) {
    if (left instanceof BigDecimal decimalLeft && right instanceof BigDecimal decimalRight) {
      return decimalLeft.compareTo(decimalRight) == 0;
    }
    return Objects.equals(left, right);
  }

  private static JsonNode readJson(String json) {
    try {
      return JSON.readTree(json);
    } catch (JacksonException malformed) {
      // The parser error can include input text from the signed event.
      throw new IllegalArgumentException("Invalid Stripe PaymentIntent evidence JSON");
    }
  }

  private static StripeVerifiedPaymentIntent parseIntent(JsonNode node) {
    return new StripeVerifiedPaymentIntent(
        text(node, "id"),
        text(node, "object"),
        text(node, "status"),
        mode(node),
        text(node, "customer"),
        text(node, "payment_method"),
        minorUnits(node, "amount"),
        minorUnits(node, "amount_received"),
        text(node, "currency"));
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isTextual() ? value.textValue() : null;
  }

  private static Boolean mode(JsonNode node) {
    JsonNode value = node.path("livemode");
    return value.isBoolean() ? value.booleanValue() : null;
  }

  private static Number minorUnits(JsonNode node, String field) {
    JsonNode value = node.path(field);
    if (value.isIntegralNumber()) return value.canConvertToLong() ? value.asLong() : null;
    if (!value.isFloatingPointNumber()) return null;
    BigDecimal decimal = value.decimalValue();
    // A decimal may veto cancellation when its value matches, but cannot establish fulfillment.
    return decimal.scale() == 0 ? decimal.setScale(1) : decimal;
  }
}
