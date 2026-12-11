package net.firedevops.firemud.accountservice.client;

import com.stripe.StripeClient;
import com.stripe.exception.StripeException;
import com.stripe.model.Invoice;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Subscription;
import com.stripe.net.RequestOptions;
import com.stripe.param.InvoiceRetrieveParams;
import com.stripe.param.PaymentIntentConfirmParams;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePayment;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ClaimBearerBudgetRefused;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ClaimTransportBudgetRefused;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.CommandClaim;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.ConfirmationDispatch;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProviderDispatch;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Existing invoice/intent only. Never creates a PaymentIntent, Checkout Session or replacement. */
public final class StripeHostingFirstInvoicePaymentClient {
  private final StripeClient stripe;
  private final Clock clock;
  private final StripeHostingSubscriptionObserver subscriptionObserver;
  private final RequestOptions options;
  private final Duration claimSafetyMargin;

  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "Private injected SDK transport remains owner-composed; copying it would discard the"
              + " configured provider transport.")
  public StripeHostingFirstInvoicePaymentClient(
      StripeClient stripe, Clock clock, Duration connect, Duration read) {
    this.stripe = Objects.requireNonNull(stripe);
    this.clock = Objects.requireNonNull(clock);
    subscriptionObserver = new StripeHostingSubscriptionObserver(stripe, clock, connect, read);
    int connectMillis = timeout(connect);
    int readMillis = timeout(read);
    claimSafetyMargin = Duration.ofMillis((long) connectMillis + readMillis);
    options =
        RequestOptions.builder()
            .setConnectTimeout(connectMillis)
            .setReadTimeout(readMillis)
            .setMaxNetworkRetries(0)
            .build();
  }

  public Observation capture(ProviderDispatch dispatch, String providerId) throws StripeException {
    outsideSql();
    if (!dispatch.readyForProviderIo())
      throw new IllegalStateException("Independent provider-dispatch receipt required");
    Instant started = clock.instant();
    var binding = dispatch.expectedBinding(providerId);
    var subscription = retrieveBoundSubscription(binding);
    if ("canceled".equals(subscription.getStatus())) throw new ProviderSubscriptionCanceled();
    require("incomplete".equals(subscription.getStatus()) && subscription.getCreated() != null);
    String invoiceId = subscription.getLatestInvoice();
    require(invoiceId != null && invoiceId.matches("in_[A-Za-z0-9]{1,251}"));
    Instant expiry;
    try {
      Instant created = Instant.ofEpochSecond(subscription.getCreated());
      require(!created.isAfter(started));
      expiry = created.plus(Duration.ofHours(23));
    } catch (DateTimeException invalidCreated) {
      throw refused();
    }
    var result =
        readInvoice(
                invoiceId,
                providerId,
                binding.providerCustomerId(),
                binding.providerPaymentMethodId(),
                binding.livemode(),
                binding.providerPriceId(),
                binding.expectedQuantity(),
                started,
                expiry,
                InvoiceReadPurpose.CAPTURE)
            .observation();
    require(!"succeeded".equals(result.status()));
    return result;
  }

  private Subscription retrieveBoundSubscription(
      StripeHostingSubscriptionObserver.ExpectedBinding binding) throws StripeException {
    var subscription = stripe.subscriptions().retrieve(binding.providerSubscriptionId(), options);
    require(
        subscription != null
            && "subscription".equals(subscription.getObject())
            && binding.providerSubscriptionId().equals(subscription.getId())
            && binding.providerCustomerId().equals(subscription.getCustomer())
            && binding.providerPaymentMethodId().equals(subscription.getDefaultPaymentMethod())
            && Boolean.valueOf(binding.livemode()).equals(subscription.getLivemode())
            && StripeHostingSubscriptionObserver.hasExactCorrelation(subscription, binding));
    return subscription;
  }

  /** Re-reads the exact original subscription for cancellation reconciliation. */
  public StripeHostingSubscriptionObserver.Result observeSubscription(
      StripeHostingSubscriptionObserver.ExpectedBinding binding) {
    outsideSql();
    return subscriptionObserver.observe(binding);
  }

  public Observation observe(AccountHostingFirstInvoicePayment expected) throws StripeException {
    outsideSql();
    return observeOriginal(expected, InvoiceReadPurpose.STRICT).observation();
  }

  /** Re-reads the original invoice when the caller already classified an exact signed success. */
  public SignedPaymentRead observeSignedPayment(AccountHostingFirstInvoicePayment expected)
      throws StripeException {
    outsideSql();
    var read = observeOriginal(expected, InvoiceReadPurpose.SIGNED_SUCCESS);
    return read.unpaidOpen()
        ? SignedPaymentRead.Pending.OPEN_INVOICE
        : new SignedPaymentRead.Paid(read.observation());
  }

  private InvoiceRead observeOriginal(
      AccountHostingFirstInvoicePayment expected, InvoiceReadPurpose purpose)
      throws StripeException {
    var read =
        readInvoice(
            expected.invoiceId(),
            expected.providerSubscriptionId(),
            expected.providerCustomerId(),
            expected.providerPaymentMethodId(),
            expected.livemode(),
            expected.providerPriceId(),
            expected.providerQuantity(),
            clock.instant(),
            expected.expiresAt(),
            purpose);
    var result = read.observation();
    require(
        expected.paymentIntentId().equals(result.paymentIntentId())
            && expected.amount() == result.amount()
            && expected.currency().equals(result.currency()));
    return read;
  }

  /**
   * Independently observes that the retained original invoice and its existing intent are
   * terminally unpaid. This is read-only evidence; it does not establish payment or entitlement.
   */
  public TerminalUnpaidObservation observeTerminalUnpaid(
      AccountHostingFirstInvoicePayment expected, boolean allowUnassignedIntent)
      throws StripeException {
    outsideSql();
    Objects.requireNonNull(expected);
    Instant started = clock.instant();
    Invoice invoice =
        stripe
            .invoices()
            .retrieve(
                expected.invoiceId(),
                InvoiceRetrieveParams.builder()
                    .addExpand("payments.data.payment.payment_intent")
                    .build(),
                options);
    if (invoice == null) throw refused();
    require(
        "invoice".equals(invoice.getObject())
            && expected.invoiceId().equals(invoice.getId())
            && expected.providerCustomerId().equals(invoice.getCustomer())
            && Boolean.valueOf(expected.livemode()).equals(invoice.getLivemode())
            && "subscription_create".equals(invoice.getBillingReason())
            && invoice.getParent() != null
            && invoice.getParent().getSubscriptionDetails() != null
            && expected
                .providerSubscriptionId()
                .equals(invoice.getParent().getSubscriptionDetails().getSubscription())
            && "void".equals(invoice.getStatus())
            && Long.valueOf(0).equals(invoice.getAmountPaid())
            // Stripe retains amount_due minus amount_paid when it voids an unpaid invoice.
            && Long.valueOf(expected.amount()).equals(invoice.getAmountRemaining())
            && Long.valueOf(0).equals(invoice.getStartingBalance())
            && Long.valueOf(expected.amount()).equals(invoice.getAmountDue())
            && Long.valueOf(expected.amount()).equals(invoice.getTotal())
            && expected.currency().equals(invoice.getCurrency())
            && invoice.getPayments() != null
            && Boolean.FALSE.equals(invoice.getPayments().getHasMore())
            && invoice.getPayments().getData() != null
            && invoice.getPayments().getData().size() == 1
            && invoice.getLines() != null
            && Boolean.FALSE.equals(invoice.getLines().getHasMore())
            && invoice.getLines().getData() != null
            && invoice.getLines().getData().size() == 1);
    var line = invoice.getLines().getData().getFirst();
    require(
        line != null
            && "line_item".equals(line.getObject())
            && Long.valueOf(expected.providerQuantity()).equals(line.getQuantity())
            && (line.getQuantityDecimal() == null
                || java.math.BigDecimal.valueOf(expected.providerQuantity())
                        .compareTo(line.getQuantityDecimal())
                    == 0)
            && Long.valueOf(expected.amount()).equals(line.getAmount())
            && expected.currency().equals(line.getCurrency())
            && line.getPricing() != null
            && "price_details".equals(line.getPricing().getType())
            && line.getPricing().getPriceDetails() != null
            && expected.providerPriceId().equals(line.getPricing().getPriceDetails().getPrice()));
    var payment = invoice.getPayments().getData().getFirst();
    if (payment == null) throw refused();
    require(
        Boolean.TRUE.equals(payment.getIsDefault())
            && !"paid".equals(payment.getStatus())
            && (payment.getAmountPaid() == null || payment.getAmountPaid() == 0L)
            && payment.getPayment() != null
            && "payment_intent".equals(payment.getPayment().getType())
            && expected.paymentIntentId().equals(payment.getPayment().getPaymentIntent()));
    PaymentIntent expandedIntent = payment.getPayment().getPaymentIntentObject();
    requireTerminalIntent(expandedIntent, expected, allowUnassignedIntent);

    PaymentIntent intent = stripe.paymentIntents().retrieve(expected.paymentIntentId(), options);
    requireTerminalIntent(intent, expected, allowUnassignedIntent);
    require(Objects.equals(expandedIntent.getPaymentMethod(), intent.getPaymentMethod()));

    Instant observed = clock.instant();
    require(
        !observed.isBefore(started)
            && Duration.between(started, observed).compareTo(Duration.ofSeconds(20)) < 0);
    return new TerminalUnpaidObservation(
        expected.invoiceId(),
        expected.paymentIntentId(),
        expected.digest(),
        intent.getPaymentMethod() == null,
        started,
        observed);
  }

  private static void requireTerminalIntent(
      PaymentIntent intent,
      AccountHostingFirstInvoicePayment expected,
      boolean allowUnassignedIntent) {
    require(
        intent != null
            && "payment_intent".equals(intent.getObject())
            && expected.paymentIntentId().equals(intent.getId())
            && expected.providerCustomerId().equals(intent.getCustomer())
            && (expected.providerPaymentMethodId().equals(intent.getPaymentMethod())
                || (allowUnassignedIntent && intent.getPaymentMethod() == null))
            && Boolean.valueOf(expected.livemode()).equals(intent.getLivemode())
            && "automatic".equals(intent.getConfirmationMethod())
            && "canceled".equals(intent.getStatus())
            && intent.getLatestCharge() == null
            && Long.valueOf(expected.amount()).equals(intent.getAmount())
            && Long.valueOf(0).equals(intent.getAmountReceived())
            && expected.currency().equals(intent.getCurrency()));
  }

  /**
   * Only the original durable authorization may issue one confirm; recovery observes the same
   * intent.
   */
  public Handoff confirm(
      ConfirmationDispatch dispatch,
      java.util.function.Supplier<CommandClaim> claimCommand,
      java.util.function.Function<CommandClaim, Instant> authorizeDispatch)
      throws StripeException {
    outsideSql();
    if (!dispatch.independentlyRead() || !clock.instant().isBefore(dispatch.validUntil())) {
      throw new ConsentRefusedBeforeProviderRead();
    }
    var read = observeOriginal(dispatch.invoice(), InvoiceReadPurpose.ALLOW_UNASSIGNED);
    PaymentIntent intent =
        stripe.paymentIntents().retrieve(read.observation().paymentIntentId(), options);
    validateIntent(
        intent,
        dispatch.invoice().providerCustomerId(),
        dispatch.invoice().providerPaymentMethodId(),
        dispatch.invoice().livemode(),
        true);
    require(read.unassigned() == (intent.getPaymentMethod() == null));
    require(
        dispatch.invoice().paymentIntentId().equals(intent.getId())
            && Long.valueOf(dispatch.invoice().amount()).equals(intent.getAmount())
            && dispatch.invoice().currency().equals(intent.getCurrency()));
    Instant bearerExpiresAt = null;
    if (preConfirmation(intent.getStatus())) {
      require(
          preConfirmation(read.observation().status())
              && Long.valueOf(0).equals(intent.getAmountReceived()));
      if (read.unassigned()) {
        requireUnassignedReplaySubscription(dispatch);
        return Handoff.authorizedNotConfirmed();
      }
      if (!claimWindowAvailable(clock.instant(), dispatch.validUntil())
          || !dispatch.initialCommandAvailable()
          || !dispatch.takeInitialCommandPermission()) {
        return Handoff.authorizedNotConfirmed();
      }
      CommandClaim claim = claimCommand.get();
      outsideSql();
      if (claim == null || !claim.takePermission(dispatch)) {
        return Handoff.authorizedNotConfirmed();
      }
      Instant beforePost = clock.instant();
      if (!beforePost.isBefore(dispatch.validUntil())) {
        throw new ExpiredBeforePost(dispatch.requestId(), beforePost);
      }
      if (!claimWindowAvailable(beforePost, dispatch.validUntil()))
        throw new TransportBudgetBeforePost(dispatch.requestId(), beforePost);
      var params =
          PaymentIntentConfirmParams.builder()
              .setAmountToConfirm(dispatch.invoice().amount())
              .setPaymentMethod(dispatch.invoice().providerPaymentMethodId())
              .setUseStripeSdk(true)
              .build();
      var confirmOptions =
          options
              .toBuilderFullCopy()
              .setIdempotencyKey(dispatch.providerIdempotencyId().toString())
              .build();
      try {
        bearerExpiresAt = Objects.requireNonNull(authorizeDispatch.apply(claim));
      } catch (ClaimBearerBudgetRefused refused) {
        refused.requireClaim(claim);
        return Handoff.authorizedNotConfirmed();
      } catch (ClaimTransportBudgetRefused refused) {
        Instant observedAt = refused.observedAtFor(claim);
        if (!observedAt.isBefore(dispatch.validUntil())) {
          throw new ExpiredBeforePost(dispatch.requestId(), observedAt);
        }
        throw new TransportBudgetBeforePost(dispatch.requestId(), observedAt);
      }
      outsideSql();
      beforePost = clock.instant();
      NoSendBeforePost billingNoSend = null;
      if (!beforePost.isBefore(dispatch.validUntil())) {
        billingNoSend = new ExpiredBeforePost(dispatch.requestId(), beforePost);
      } else if (!claimWindowAvailable(beforePost, dispatch.validUntil())) {
        billingNoSend = new TransportBudgetBeforePost(dispatch.requestId(), beforePost);
      }
      if (!beforePost.isBefore(bearerExpiresAt)) {
        throw new BearerExpiredBeforePost(billingNoSend);
      }
      if (billingNoSend != null) {
        throw billingNoSend;
      }
      if (!claimWindowAvailable(beforePost, bearerExpiresAt)) {
        return Handoff.authorizedNotConfirmed();
      }
      intent = stripe.paymentIntents().confirm(intent.getId(), params, confirmOptions);
    }
    try {
      validateIntent(
          intent,
          dispatch.invoice().providerCustomerId(),
          dispatch.invoice().providerPaymentMethodId(),
          dispatch.invoice().livemode(),
          false);
      require(
          dispatch.invoice().paymentIntentId().equals(intent.getId())
              && Long.valueOf(dispatch.invoice().amount()).equals(intent.getAmount())
              && dispatch.invoice().currency().equals(intent.getCurrency()));
      Instant observedAt = clock.instant();
      if (!observedAt.isBefore(dispatch.validUntil())
          || (bearerExpiresAt != null && !observedAt.isBefore(bearerExpiresAt))) {
        // A bound provider result exists; let the service prioritize bearer expiry
        // without creating a no-send witness or replaying confirmation.
        throw new ProviderResultExpired();
      }
      boolean requiresAction = "requires_action".equals(intent.getStatus());
      String secret = requiresAction ? intent.getClientSecret() : null;
      require(
          !requiresAction || (secret != null && secret.startsWith(intent.getId() + "_secret_")));
      return new Handoff(intent.getStatus(), secret);
    } catch (ProviderEvidenceRefused refused) {
      // A typed binding refusal from a returned POST is not evidence that no command ran.
      if (bearerExpiresAt != null && !clock.instant().isBefore(bearerExpiresAt)) {
        var expired = new ProviderResultExpired();
        expired.initCause(refused);
        throw expired;
      }
      throw refused;
    }
  }

  private InvoiceRead readInvoice(
      String invoiceId,
      String subscriptionId,
      String customerId,
      String methodId,
      boolean livemode,
      String priceId,
      long quantity,
      Instant started,
      Instant expiry,
      InvoiceReadPurpose purpose)
      throws StripeException {
    Invoice invoice =
        stripe
            .invoices()
            .retrieve(
                invoiceId,
                InvoiceRetrieveParams.builder()
                    .addExpand("payments.data.payment.payment_intent")
                    .build(),
                options);
    if (invoice == null) throw refused();
    require(
        "invoice".equals(invoice.getObject())
            && invoiceId.equals(invoice.getId())
            && customerId.equals(invoice.getCustomer())
            && Boolean.valueOf(livemode).equals(invoice.getLivemode())
            && "subscription_create".equals(invoice.getBillingReason())
            && invoice.getParent() != null
            && invoice.getParent().getSubscriptionDetails() != null
            && subscriptionId.equals(invoice.getParent().getSubscriptionDetails().getSubscription())
            && invoice.getPayments() != null
            && Boolean.FALSE.equals(invoice.getPayments().getHasMore())
            && invoice.getPayments().getData() != null
            && invoice.getPayments().getData().size() == 1);
    require(
        invoice.getLines() != null
            && Boolean.FALSE.equals(invoice.getLines().getHasMore())
            && invoice.getLines().getData() != null
            && invoice.getLines().getData().size() == 1);
    var line = invoice.getLines().getData().getFirst();
    require(
        line != null
            && "line_item".equals(line.getObject())
            && Long.valueOf(quantity).equals(line.getQuantity())
            && (line.getQuantityDecimal() == null
                || java.math.BigDecimal.valueOf(quantity).compareTo(line.getQuantityDecimal()) == 0)
            && line.getPricing() != null
            && "price_details".equals(line.getPricing().getType())
            && line.getPricing().getPriceDetails() != null
            && priceId.equals(line.getPricing().getPriceDetails().getPrice())
            && invoice.getAmountDue() != null
            && invoice.getAmountDue().equals(line.getAmount())
            && invoice.getCurrency() != null
            && invoice.getCurrency().equals(line.getCurrency()));
    var payment = invoice.getPayments().getData().getFirst();
    if (payment == null) throw refused();
    require(
        Boolean.TRUE.equals(payment.getIsDefault())
            && payment.getPayment() != null
            && "payment_intent".equals(payment.getPayment().getType()));
    PaymentIntent intent = payment.getPayment().getPaymentIntentObject();
    validateIntent(
        intent, customerId, methodId, livemode, purpose == InvoiceReadPurpose.ALLOW_UNASSIGNED);
    require(intent.getId().equals(payment.getPayment().getPaymentIntent()));
    require(
        invoice.getAmountDue() != null
            && invoice.getAmountDue() > 0
            && invoice.getAmountDue().equals(invoice.getTotal())
            && Long.valueOf(0).equals(invoice.getStartingBalance())
            && invoice.getAmountDue().equals(intent.getAmount())
            && invoice.getCurrency().equals(intent.getCurrency()));
    boolean unpaidOpen =
        "open".equals(invoice.getStatus())
            && Long.valueOf(0).equals(invoice.getAmountPaid())
            && invoice.getAmountDue().equals(invoice.getAmountRemaining());
    if ("succeeded".equals(intent.getStatus())) {
      boolean paid =
          "paid".equals(invoice.getStatus())
              && invoice.getAmountDue().equals(invoice.getAmountPaid())
              && Long.valueOf(0).equals(invoice.getAmountRemaining());
      require(
          invoice.getAmountDue().equals(intent.getAmountReceived())
              && (paid || (purpose == InvoiceReadPurpose.SIGNED_SUCCESS && unpaidOpen)));
      if (paid && payment.getAmountPaid() != null) {
        require(invoice.getAmountDue().equals(payment.getAmountPaid()));
      }
    } else {
      require(unpaidOpen);
      boolean confirming =
          purpose == InvoiceReadPurpose.ALLOW_UNASSIGNED && preConfirmation(intent.getStatus());
      if (purpose == InvoiceReadPurpose.CAPTURE || confirming) {
        require(
            !"paid".equals(payment.getStatus())
                && (payment.getAmountPaid() == null || payment.getAmountPaid() == 0L));
      }
      if (confirming) {
        require(!"canceled".equals(payment.getStatus()));
      }
      if (purpose == InvoiceReadPurpose.SIGNED_SUCCESS || confirming) {
        require(Long.valueOf(0).equals(intent.getAmountReceived()));
      }
    }
    Instant observed = clock.instant();
    require(
        !observed.isBefore(started)
            && Duration.between(started, observed).compareTo(Duration.ofSeconds(20)) < 0);
    return new InvoiceRead(
        new Observation(
            subscriptionId,
            customerId,
            methodId,
            livemode,
            priceId,
            quantity,
            invoiceId,
            intent.getId(),
            intent.getAmount(),
            intent.getCurrency(),
            intent.getStatus(),
            started,
            observed,
            expiry),
        intent.getPaymentMethod() == null,
        unpaidOpen);
  }

  private void requireUnassignedReplaySubscription(ConfirmationDispatch dispatch)
      throws StripeException {
    var expected = dispatch.invoice();
    var subscription =
        retrieveBoundSubscription(
            new StripeHostingSubscriptionObserver.ExpectedBinding(
                expected.providerSubscriptionId(),
                expected.subscriptionId(),
                expected.providerCustomerId(),
                expected.providerPaymentMethodId(),
                expected.providerPriceId(),
                expected.providerQuantity(),
                StripeHostingSubscriptionObserver.OperationType.SUBSCRIPTION_PROVISIONING,
                dispatch.provisioningOperationId(),
                expected.livemode()));
    require(
        "incomplete".equals(subscription.getStatus())
            && expected.invoiceId().equals(subscription.getLatestInvoice()));
  }

  private static boolean preConfirmation(String status) {
    return "requires_confirmation".equals(status) || "requires_payment_method".equals(status);
  }

  private enum InvoiceReadPurpose {
    STRICT,
    CAPTURE,
    ALLOW_UNASSIGNED,
    SIGNED_SUCCESS
  }

  private record InvoiceRead(Observation observation, boolean unassigned, boolean unpaidOpen) {}

  public sealed interface SignedPaymentRead {
    record Paid(Observation observation) implements SignedPaymentRead {}

    enum Pending implements SignedPaymentRead {
      OPEN_INVOICE
    }
  }

  private static void validateIntent(
      PaymentIntent intent, String customer, String method, boolean live, boolean allowUnassigned) {
    require(
        intent != null
            && "payment_intent".equals(intent.getObject())
            && intent.getId() != null
            && intent.getId().matches("pi_[A-Za-z0-9]{1,251}")
            && customer.equals(intent.getCustomer())
            && (method.equals(intent.getPaymentMethod())
                || (allowUnassigned
                    && intent.getPaymentMethod() == null
                    && "requires_payment_method".equals(intent.getStatus())
                    && Long.valueOf(0).equals(intent.getAmountReceived())
                    && intent.getLatestCharge() == null))
            && Boolean.valueOf(live).equals(intent.getLivemode())
            && "automatic".equals(intent.getConfirmationMethod())
            && intent.getStatus() != null
            && java.util.Set.of(
                    "requires_confirmation",
                    "requires_payment_method",
                    "requires_action",
                    "processing",
                    "succeeded")
                .contains(intent.getStatus()));
  }

  private static int timeout(Duration value) {
    if (value == null
        || value.isNegative()
        || value.isZero()
        || value.toMillis() > 10000
        || value.getNano() % 1000000 != 0) {
      throw new IllegalArgumentException("Bounded whole-millisecond provider timeout required");
    }
    return Math.toIntExact(value.toMillis());
  }

  public Duration confirmationTransportBudget() {
    return claimSafetyMargin;
  }

  private boolean claimWindowAvailable(Instant now, Instant validUntil) {
    try {
      return now.plus(claimSafetyMargin).isBefore(validUntil);
    } catch (DateTimeException | ArithmeticException expired) {
      return false;
    }
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("First-invoice provider IO refuses ambient SQL transaction");
    }
  }

  private static void require(boolean valid) {
    if (!valid) throw refused();
  }

  private static ProviderEvidenceRefused refused() {
    return new ProviderEvidenceRefused();
  }

  /** The provider returned a supported response shape that cannot establish the retained tuple. */
  public static final class ProviderEvidenceRefused extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public ProviderEvidenceRefused() {
      super("Exact existing first-invoice provider binding refused");
    }
  }

  /** The retained consent is no longer current before the first provider read. */
  public static final class ConsentRefusedBeforeProviderRead extends IllegalStateException {
    private ConsentRefusedBeforeProviderRead() {
      super("Committed current billing-owner consent required");
    }
  }

  /** The exact response no longer permits disclosure; it is never evidence that no POST ran. */
  public static final class ProviderResultExpired extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private ProviderResultExpired() {
      super("Exact existing first-invoice provider binding refused");
    }
  }

  /** A bearer expired before POST, with a billing witness only if independently refused. */
  public static final class BearerExpiredBeforePost extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    private final UUID billingRequestId;
    private final Instant billingObservedAt;
    private final boolean billingTransportBudgetExhausted;

    private BearerExpiredBeforePost(NoSendBeforePost billingNoSend) {
      super("Original Account bearer expired before confirmation");
      billingRequestId = billingNoSend == null ? null : billingNoSend.requestId();
      billingObservedAt = billingNoSend == null ? null : billingNoSend.observedAt();
      billingTransportBudgetExhausted =
          billingNoSend != null && billingNoSend.transportBudgetExhausted();
    }

    public NoSendBeforePost billingNoSend() {
      if (billingRequestId == null) return null;
      return billingTransportBudgetExhausted
          ? new TransportBudgetBeforePost(billingRequestId, billingObservedAt)
          : new ExpiredBeforePost(billingRequestId, billingObservedAt);
    }
  }

  /** The winning committed claim was consumed locally, before entry to the Stripe confirm call. */
  public static sealed class NoSendBeforePost extends IllegalStateException
      permits ExpiredBeforePost, TransportBudgetBeforePost {
    private static final long serialVersionUID = 1L;
    private final UUID requestId;
    private final Instant observedAt;

    private NoSendBeforePost(UUID requestId, Instant observedAt) {
      super("Exact existing first-invoice provider binding refused");
      this.requestId = requestId;
      this.observedAt = observedAt;
    }

    public UUID requestId() {
      return requestId;
    }

    public Instant observedAt() {
      return observedAt;
    }

    public boolean transportBudgetExhausted() {
      return this instanceof TransportBudgetBeforePost;
    }
  }

  public static final class ExpiredBeforePost extends NoSendBeforePost {
    private static final long serialVersionUID = 1L;

    private ExpiredBeforePost(UUID requestId, Instant observedAt) {
      super(requestId, observedAt);
    }
  }

  public static final class TransportBudgetBeforePost extends NoSendBeforePost {
    private static final long serialVersionUID = 1L;

    private TransportBudgetBeforePost(UUID requestId, Instant observedAt) {
      super(requestId, observedAt);
    }
  }

  /** An exact, canceled subscription needs independent lifecycle reconciliation. */
  public static final class ProviderSubscriptionCanceled extends IllegalStateException {
    private ProviderSubscriptionCanceled() {
      super("Exact existing subscription is canceled");
    }
  }

  /** Contains no client secret, and is not payment or entitlement authority. */
  public static final class Observation {
    private final String invoiceId, paymentIntentId, currency, status;
    private final String providerSubscriptionId,
        providerCustomerId,
        providerPaymentMethodId,
        providerPriceId;
    private final long providerQuantity;
    private final boolean livemode;
    private final long amount;
    private final Instant readStartedAt, observedAt, expiresAt;

    private Observation(
        String providerSubscriptionId,
        String providerCustomerId,
        String providerPaymentMethodId,
        boolean livemode,
        String providerPriceId,
        long providerQuantity,
        String invoiceId,
        String paymentIntentId,
        long amount,
        String currency,
        String status,
        Instant readStartedAt,
        Instant observedAt,
        Instant expiresAt) {
      this.providerSubscriptionId = providerSubscriptionId;
      this.providerCustomerId = providerCustomerId;
      this.providerPaymentMethodId = providerPaymentMethodId;
      this.livemode = livemode;
      this.providerPriceId = providerPriceId;
      this.providerQuantity = providerQuantity;
      this.invoiceId = invoiceId;
      this.paymentIntentId = paymentIntentId;
      this.amount = amount;
      this.currency = currency;
      this.status = status;
      this.readStartedAt = readStartedAt;
      this.observedAt = observedAt;
      this.expiresAt = expiresAt;
    }

    public String providerSubscriptionId() {
      return providerSubscriptionId;
    }

    public String providerCustomerId() {
      return providerCustomerId;
    }

    public String providerPaymentMethodId() {
      return providerPaymentMethodId;
    }

    public String providerPriceId() {
      return providerPriceId;
    }

    public long providerQuantity() {
      return providerQuantity;
    }

    public boolean livemode() {
      return livemode;
    }

    public String invoiceId() {
      return invoiceId;
    }

    public String paymentIntentId() {
      return paymentIntentId;
    }

    public long amount() {
      return amount;
    }

    public String currency() {
      return currency;
    }

    public String status() {
      return status;
    }

    public Instant readStartedAt() {
      return readStartedAt;
    }

    public Instant observedAt() {
      return observedAt;
    }

    public Instant expiresAt() {
      return expiresAt;
    }
  }

  /** Closed, read-only evidence for the exact unpaid original invoice/intent tuple. */
  public static final class TerminalUnpaidObservation {
    private final String invoiceId;
    private final String paymentIntentId;
    private final String tupleDigest;
    private final boolean intentMethodUnassigned;
    private final Instant readStartedAt;
    private final Instant observedAt;

    private TerminalUnpaidObservation(
        String invoiceId,
        String paymentIntentId,
        String tupleDigest,
        boolean intentMethodUnassigned,
        Instant readStartedAt,
        Instant observedAt) {
      this.invoiceId = invoiceId;
      this.paymentIntentId = paymentIntentId;
      this.tupleDigest = tupleDigest;
      this.intentMethodUnassigned = intentMethodUnassigned;
      this.readStartedAt = readStartedAt;
      this.observedAt = observedAt;
    }

    public String invoiceId() {
      return invoiceId;
    }

    public String paymentIntentId() {
      return paymentIntentId;
    }

    public String tupleDigest() {
      return tupleDigest;
    }

    public boolean intentMethodUnassigned() {
      return intentMethodUnassigned;
    }

    public Instant readStartedAt() {
      return readStartedAt;
    }

    public Instant observedAt() {
      return observedAt;
    }
  }

  /** The secret is released only to the authenticated HTTPS owner and never persisted or logged. */
  public static final class Handoff {
    private final String status;
    private final String clientSecret;

    private Handoff(String status, String secret) {
      this.status = status;
      this.clientSecret = secret;
    }

    public static Handoff authorizedNotConfirmed() {
      return new Handoff("AUTHORIZED_NOT_CONFIRMED", null);
    }

    public String status() {
      return status;
    }

    public String clientSecret() {
      return clientSecret;
    }

    @Override
    public String toString() {
      return "HostingFirstInvoiceHandoff[redacted]";
    }
  }
}
