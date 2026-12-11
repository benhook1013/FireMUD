package integration.net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import net.firedevops.firemud.accountservice.client.StripeHostingFirstInvoicePaymentClient.Observation;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePayment;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecyclePolicy;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecyclePolicy.RecoveryTiming;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.Disposition;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ProvisioningClaim;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository.ReconciliationLimits;
import net.firedevops.firemud.accountservice.repository.AccountSubscriptionIntentRepository.FenceRejectedException;
import net.firedevops.firemud.accountservice.repository.StripeEventInboxRecord;
import net.firedevops.firemud.accountservice.repository.StripeEventInboxRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.postgresql.util.PSQLException;

class AccountFirstInvoiceCheckoutCustodyPostgresIntegrationTest {
  private static final AccountPostgresIntegrationFixture POSTGRES =
      new AccountPostgresIntegrationFixture();

  @BeforeAll
  static void startPostgres() {
    POSTGRES.start();
  }

  @AfterAll
  static void stopPostgres() {
    POSTGRES.stop();
  }

  @Test
  void awaitingPaymentWithoutInvoiceRollsBack() {
    var fixture = fixture();
    var requestId = fixture.creation().requestId();
    fixture
        .transaction()
        .executeWithoutResult(
            status -> fixture.lifecycleRepository().claim(requestId, 1, UUID.randomUUID()));

    assertThatThrownBy(() ->
            fixture
                .transaction()
                .executeWithoutResult(status ->
                    assertThat(
                            fixture
                                .jdbc()
                                .update(
                                    "UPDATE subscription_provisioning_work SET phase = 'AWAITING_PAYMENT', row_version = row_version + 1 WHERE request_id = ? AND phase = 'CLAIMED'",
                                    requestId))
                        .isEqualTo(1)))
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getMessage())
                  .contains(
                      "First invoice and exact awaiting-payment custody must commit together");
            });
    assertClaimedWithoutInvoice(fixture);
  }

  @Test
  void invoiceWithoutAwaitingPaymentRollsBack(@TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    // Simulate an acknowledged write that leaves the work row unchanged.
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION preserve_claimed_work() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                RETURN OLD;
            END;
            $$;
            """);
    fixture
        .jdbc()
        .execute(
            """
            CREATE TRIGGER zz_preserve_claimed_work BEFORE UPDATE ON subscription_provisioning_work
            FOR EACH ROW WHEN (NEW.phase = 'AWAITING_PAYMENT')
            EXECUTE FUNCTION preserve_claimed_work();
            """);

    assertThatThrownBy(fixture::awaitFirstInvoice)
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("first_invoice_provider_link_custody");
            });
    assertClaimedWithoutInvoice(fixture);
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_provider_history", Integer.class))
        .isZero();
  }

  @Test
  void exactInvoiceAndAwaitingPaymentCommitTogether(@TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    requireCurrentCheckoutTransaction(fixture);
    var invoice = fixture.awaitFirstInvoice().invoice();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    """
                    SELECT work.phase = 'AWAITING_PAYMENT'
                        AND invoice.checkout_transaction_id = work.checkout_transaction_id
                    FROM subscription_first_invoices invoice
                    JOIN subscription_provisioning_work work ON work.request_id = invoice.creation_request_id
                    WHERE invoice.subscription_id = ?
                    """,
                    Boolean.class,
                    invoice.subscriptionId()))
        .isTrue();
  }

  @Test
  void preRowRenewalCanUseDistinctAuthorizationIdForVersionOne(@TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    requireCurrentCheckoutTransaction(fixture);
    var dispatch =
        fixture
            .awaitFirstInvoice()
            .authorizePreRowRenewal(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);

    assertThat(dispatch.authorizationVersion()).isEqualTo(1L);
    assertThat(dispatch.authorizationRequestId()).isNotEqualTo(dispatch.requestId());
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    """
                    SELECT consent.request_id = ?
                        AND consent.created_transaction_id = dispatch.created_transaction_id
                        AND auth.request_id = consent.request_id
                        AND auth.authorization_request_id = ?
                        AND auth.authorization_version = 1
                        AND auth.reauthentication_evidence_id = consent.reauthentication_evidence_id
                        AND auth.created_transaction_id = consent.created_transaction_id
                        AND dispatch.created_transaction_id = consent.created_transaction_id
                        AND EXISTS (SELECT 1 FROM account_recent_reauthentication_consumptions used
                            WHERE used.evidence_id = auth.reauthentication_evidence_id)
                        AND NOT EXISTS (SELECT 1 FROM account_recent_reauthentication_consumptions used
                            WHERE used.evidence_id = opening.reauthentication_evidence_id)
                    FROM subscription_first_invoice_confirmations consent
                    JOIN subscription_first_invoice_dispatches dispatch
                        USING (request_id, subscription_id)
                    JOIN subscription_first_invoice_authorizations auth
                        USING (request_id, subscription_id)
                    JOIN subscription_first_invoice_operation_fences opening USING (subscription_id)
                    WHERE consent.subscription_id = ?
                      AND opening.reauthentication_evidence_id <> auth.reauthentication_evidence_id
                    """,
                    Boolean.class,
                    dispatch.requestId(),
                    dispatch.authorizationRequestId(),
                    fixture.creation().subscriptionId()))
        .isTrue();
  }

  @Test
  void checkoutRefusesClaimThatExpiresBeforeDeferredCustodyCheck(@TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION wait_for_checkout_claim_expiry() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                IF OLD.lease_expires_at IS NULL OR OLD.lease_expires_at <= clock_timestamp() THEN
                    RAISE EXCEPTION 'Fixture did not reach checkout with a live claim';
                END IF;
                PERFORM pg_sleep_until(OLD.lease_expires_at);
                RETURN NULL;
            END;
            $$;
            CREATE TRIGGER wait_for_checkout_claim_expiry AFTER UPDATE ON subscription_provisioning_work
            FOR EACH ROW WHEN (OLD.phase = 'CLAIMED' AND NEW.phase = 'AWAITING_PAYMENT')
            EXECUTE FUNCTION wait_for_checkout_claim_expiry();
            """);

    assertThatThrownBy(fixture::awaitFirstInvoiceWithShortClaimLease)
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("provisioning_checkout_claim_live");
            });
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT phase FROM subscription_provisioning_work WHERE request_id = ?",
                    String.class,
                    fixture.creation().requestId()))
        .isEqualTo("CLAIMED");
    assertThat(
            fixture
                .jdbc()
                .queryForObject("SELECT count(*) FROM subscription_first_invoices", Integer.class))
        .isZero();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_provider_history", Integer.class))
        .isZero();
  }

  @Test
  void checkoutRefusesDigestOutsideTheExactCommercialPolicy(@TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION supply_wrong_commercial_digest() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                NEW.billing_policy_digest := 'sha256:' || repeat('0', 64);
                RETURN NEW;
            END;
            $$;
            CREATE TRIGGER aa_supply_wrong_commercial_digest
                BEFORE INSERT ON subscription_first_invoices
                FOR EACH ROW EXECUTE FUNCTION supply_wrong_commercial_digest();
            """);

    assertThatThrownBy(fixture::awaitFirstInvoice)
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("first_invoice_commercial_policy_digest");
            });
    assertClaimedWithoutInvoice(fixture);
    assertNoProviderLink(fixture);
  }

  @Test
  void checkoutRefusesInvoiceThatExpiresBeforeDeferredCustodyCheckWhileClaimIsLive() {
    var fixture = fixture();
    var creation = fixture.creation();
    fixture
        .jdbc()
        .update(
            """
            INSERT INTO account_hosting_billing_policy_values
                (provider_price_id, policy_version, quantity, amount, currency)
            VALUES (?, 1, ?, 2400, 'usd')
            """,
            creation.planQuote().providerPriceId(),
            creation.planQuote().providerQuantity());
    fixture
        .jdbc()
        .update(
            """
            INSERT INTO account_hosting_billing_policy_current (provider_price_id, policy_version)
            VALUES (?, 1)
            """,
            creation.planQuote().providerPriceId());
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION wait_for_first_invoice_expiry() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            DECLARE invoice_expiry TIMESTAMPTZ;
            BEGIN
                SELECT expires_at INTO STRICT invoice_expiry
                    FROM subscription_first_invoices WHERE subscription_id = NEW.subscription_id;
                IF invoice_expiry >= OLD.lease_expires_at THEN
                    RAISE EXCEPTION 'Fixture requires the invoice to expire before its claim';
                END IF;
                IF invoice_expiry > clock_timestamp() THEN
                    PERFORM pg_sleep_until(invoice_expiry);
                END IF;
                IF OLD.lease_expires_at <= clock_timestamp() THEN
                    RAISE EXCEPTION 'Fixture let the provisioning claim expire';
                END IF;
                RETURN NULL;
            END;
            $$;
            CREATE TRIGGER wait_for_first_invoice_expiry
                AFTER UPDATE ON subscription_provisioning_work
                FOR EACH ROW WHEN (OLD.phase = 'CLAIMED' AND NEW.phase = 'AWAITING_PAYMENT')
                EXECUTE FUNCTION wait_for_first_invoice_expiry();
            """);

    // This test isolates invoice expiry. Use an independent claim lease
    // with ample headroom rather than competing against the short invoice.
    var lifecycle =
        new AccountHostingSubscriptionLifecycleRepository(
            fixture.dsl(),
            fixture.intents(),
            fixture.clock(),
            new ReconciliationLimits(
                4, 3, Duration.ofMinutes(1), Duration.ofSeconds(1), Duration.ofHours(1)),
            new AccountHostingSubscriptionLifecyclePolicy(
                Duration.ofSeconds(15),
                new RecoveryTiming(Duration.ofSeconds(60), Duration.ofSeconds(120))),
            "prod",
            false);
    var claim =
        fixture
            .transaction()
            .execute(status -> lifecycle.claim(creation.requestId(), 1, UUID.randomUUID()).claim());
    assertThat(claim).isNotNull();
    var prepared =
        fixture
            .transaction()
            .execute(status -> lifecycle.prepareProviderDispatch(claim, UUID.randomUUID()));
    var dispatch =
        fixture.transaction().execute(status -> lifecycle.readProviderDispatch(prepared));
    assertThat(dispatch).isNotNull();
    var observedAt =
        java.util.Objects.requireNonNull(
                fixture.jdbc().queryForObject("SELECT clock_timestamp()", OffsetDateTime.class))
            .toInstant();
    String suffix = creation.subscriptionId().toString().replace("-", "");
    var observation = mock(Observation.class);
    when(observation.providerSubscriptionId()).thenReturn(fixture.providerId());
    when(observation.providerCustomerId()).thenReturn(creation.providerCustomerId());
    when(observation.providerPaymentMethodId())
        .thenReturn(fixture.instrument().providerPaymentMethodId());
    when(observation.providerPriceId()).thenReturn(creation.planQuote().providerPriceId());
    when(observation.providerQuantity()).thenReturn(creation.planQuote().providerQuantity());
    when(observation.invoiceId()).thenReturn("in_" + suffix);
    when(observation.paymentIntentId()).thenReturn("pi_" + suffix);
    when(observation.amount()).thenReturn(2400L);
    when(observation.currency()).thenReturn("usd");
    when(observation.readStartedAt()).thenReturn(observedAt);
    when(observation.observedAt()).thenReturn(observedAt);
    // Freeze one exact expiry once checkout asks for it under the owner locks,
    // after dispatcher setup and policy reads, before constructing its tuple.
    var invoiceExpiry = new AtomicReference<Instant>();
    when(observation.expiresAt())
        .thenAnswer(ignored -> {
          Instant retained = invoiceExpiry.get();
          if (retained == null) {
            OffsetDateTime checkoutTime =
                fixture.jdbc().queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
            // The expiry is live at the sampled DB instant. Do not resample here:
            // a delayed worker should still reach the deferred production check.
            retained = java.util.Objects.requireNonNull(checkoutTime).toInstant().plusSeconds(8);
            invoiceExpiry.set(retained);
          }
          return retained;
        });
    var payments =
        new AccountHostingFirstInvoicePaymentRepository(
            fixture.dsl(), fixture.intents(), Clock.fixed(observedAt, ZoneOffset.UTC));

    assertThatThrownBy(() ->
            fixture
                .transaction()
                .execute(status ->
                    payments.retainAwaitingPayment(dispatch, fixture.providerId(), observation)))
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("first_invoice_checkout_invoice_live");
            });
    assertClaimedWithoutInvoice(fixture);
    assertNoProviderLink(fixture);
  }

  @Test
  void retainedInvoiceKeepsItsCommercialPolicySnapshotAfterPolicyAdvances(
      @TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    var invoice = fixture.awaitFirstInvoice().invoice();
    assertThat(invoice.billingPolicyVersion()).isEqualTo(1);

    fixture
        .jdbc()
        .update(
            "INSERT INTO account_hosting_billing_policy_values"
                + " (provider_price_id, policy_version, quantity, amount, currency)"
                + " VALUES ('price_controlled', 2, 1, 2500, 'usd')");
    fixture
        .jdbc()
        .update(
            "UPDATE account_hosting_billing_policy_current SET policy_version = 2"
                + " WHERE provider_price_id = 'price_controlled'");

    assertThat(
            fixture
                .jdbc()
                .queryForMap(
                    "SELECT billing_policy_version, billing_policy_digest, amount, currency"
                        + " FROM subscription_first_invoices WHERE subscription_id = ?",
                    invoice.subscriptionId()))
        .containsEntry("billing_policy_version", 1L)
        .containsEntry("billing_policy_digest", invoice.billingPolicyDigest())
        .containsEntry("amount", 2400L)
        .containsEntry("currency", "usd");
  }

  @Test
  void checkoutRefusesCommercialPolicyAdvanceInTheSameTransaction(@TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    fixture
        .jdbc()
        .update(
            """
            INSERT INTO account_hosting_billing_policy_values
                (provider_price_id, policy_version, quantity, amount, currency)
            VALUES ('price_controlled', 2, 1, 2500, 'usd')
            """);
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION advance_policy_during_checkout() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE account_hosting_billing_policy_current SET policy_version = 2
                    WHERE provider_price_id = NEW.provider_price_id;
                RETURN NEW;
            END;
            $$;
            CREATE TRIGGER advance_policy_during_checkout AFTER INSERT ON subscription_first_invoices
                FOR EACH ROW EXECUTE FUNCTION advance_policy_during_checkout();
            """);

    assertThatThrownBy(fixture::awaitFirstInvoice)
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("first_invoice_current_commercial_policy");
            });
    assertClaimedWithoutInvoice(fixture);
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT policy_version FROM account_hosting_billing_policy_current WHERE provider_price_id = 'price_controlled'",
                    Long.class))
        .isEqualTo(1L);
  }

  @Test
  void checkoutRefusesWalletRefreshInSameTransaction(@TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION refresh_wallet_with_first_invoice() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE payment_instrument
                 SET row_version = row_version + 1, change_request_id = gen_random_uuid(),
                     display_last_four = '4444'
                 WHERE instrument_uuid = NEW.payment_instrument_id;
                RETURN NEW;
            END;
            $$;
            CREATE TRIGGER refresh_wallet_with_first_invoice AFTER INSERT ON subscription_first_invoices
                FOR EACH ROW EXECUTE FUNCTION refresh_wallet_with_first_invoice();
            """);

    assertThatThrownBy(fixture::awaitFirstInvoice)
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("first_invoice_current_wallet_version");
            });
    assertClaimedWithoutInvoice(fixture);
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT row_version FROM payment_instrument WHERE instrument_uuid = ?",
                    Long.class,
                    fixture.instrument().instrumentUuid()))
        .isEqualTo(fixture.instrument().rowVersion());
  }

  @Test
  void committedCheckoutAllowsLaterWalletRefresh(@TempDir Path custodyRoot) {
    var source = newSchema();
    var fixture = CanonicalHostingSubscriptionTestFixture.create(source);
    var lifecycle = spy(fixture.lifecycleRepository());
    var checkout =
        CanonicalHostingSubscriptionTestFixture.prepareFirstInvoice(
            custodyRoot,
            source,
            fixture.dsl(),
            fixture.transaction(),
            fixture.creation(),
            fixture.instrument(),
            fixture.providerId(),
            fixture.clock(),
            lifecycle);
    var originalClaim = ArgumentCaptor.forClass(ProvisioningClaim.class);
    verify(lifecycle).prepareProviderDispatch(originalClaim.capture(), any(UUID.class));
    var claim = originalClaim.getValue();
    var invoice = checkout.invoice();
    var payments = checkout.payments();
    var payableBeforeRefresh =
        fixture.transaction().execute(status -> payments.findPayableAwaitingPayment(claim));
    assertThat(payableBeforeRefresh).isEqualTo(invoice);
    assertThat(
            fixture
                .jdbc()
                .update(
                    """
                    UPDATE payment_instrument
                     SET row_version = row_version + 1, change_request_id = gen_random_uuid(),
                         display_last_four = '4444'
                     WHERE instrument_uuid = ?
                    """,
                    invoice.paymentInstrumentId()))
        .isOne();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT instrument_version FROM subscription_first_invoices WHERE subscription_id = ?",
                    Long.class,
                    invoice.subscriptionId()))
        .isEqualTo(invoice.instrumentVersion());
    var retained = fixture.transaction().execute(status -> payments.findAwaitingPayment(claim));
    assertThat(retained).isEqualTo(invoice);
    assertThatThrownBy(() ->
            fixture.transaction().execute(status -> payments.findPayableAwaitingPayment(claim)))
        .isExactlyInstanceOf(FenceRejectedException.class)
        .hasMessage("Exact retained awaiting-payment claim refused");
  }

  @Test
  void checkoutRejectsSharedStampsFromAnEarlierTransaction(@TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    stampCheckoutInEarlierTransaction(fixture);

    assertThatThrownBy(fixture::awaitFirstInvoice)
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("first_invoice_provider_link_custody");
            });
    assertClaimedWithoutInvoice(fixture);
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_provider_history", Integer.class))
        .isZero();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void provisioningProviderLinkRequiresTheExactAtomicInvoiceCheckout(
      boolean deferred, @TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    UUID attemptId = UUID.randomUUID();
    var claim =
        fixture
            .transaction()
            .execute(status ->
                fixture.lifecycleRepository().claim(fixture.creation().requestId(), 1, attemptId));
    assertThat(claim).isNotNull();
    assertThat(claim.disposition()).isEqualTo(Disposition.CLAIMED);
    var prepared =
        fixture
            .transaction()
            .execute(status ->
                fixture
                    .lifecycleRepository()
                    .prepareProviderDispatch(claim.claim(), UUID.randomUUID()));
    var dispatch =
        fixture
            .transaction()
            .execute(status -> fixture.lifecycleRepository().readProviderDispatch(prepared));
    assertThat(dispatch).isNotNull();
    assertThat(dispatch.initialCallAllowed()).isTrue();
    if (deferred) {
      Disposition disposition =
          fixture
              .transaction()
              .execute(status -> fixture.lifecycleRepository().deferUnresolved(dispatch.claim()));
      assertThat(disposition).isEqualTo(Disposition.WAITING);
    }

    String providerId = "sub_" + UUID.randomUUID().toString().replace("-", "");
    assertThatThrownBy(() ->
            fixture
                .transaction()
                .executeWithoutResult(status -> {
                  int inserted =
                      fixture
                          .jdbc()
                          .update(
                              """
                              INSERT INTO subscription_provider_history
                                  (provider_subscription_id, subscription_id, operation_kind,
                                   request_id, provider_operation_id, role, effective_at, evidence_digest)
                              VALUES (?, ?, 'SUBSCRIPTION_PROVISIONING', ?, ?, 'canonical',
                                      clock_timestamp(), ?)
                              """,
                              providerId,
                              fixture.creation().subscriptionId(),
                              fixture.creation().requestId(),
                              fixture.creation().subscriptionProvisioningRequestId(),
                              "sha256:" + "a".repeat(64));
                  assertThat(inserted).isOne();
                  int linked =
                      fixture
                          .jdbc()
                          .update(
                              "UPDATE subscription SET provider_subscription_id = ?, row_version = row_version + 1 WHERE subscription_id = ? AND provider_subscription_id IS NULL",
                              providerId,
                              fixture.creation().subscriptionId());
                  assertThat(linked).isOne();
                }))
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("first_invoice_provider_link_custody");
              assertThat(failure.getServerErrorMessage().getMessage())
                  .isEqualTo(
                      "Canonical provisioning provider linkage must commit with exact first-invoice checkout");
            });
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT provider_subscription_id FROM subscription WHERE subscription_id = ?",
                    String.class,
                    fixture.creation().subscriptionId()))
        .isNull();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_provider_history", Integer.class))
        .isZero();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT phase FROM subscription_provisioning_work WHERE request_id = ?",
                    String.class,
                    fixture.creation().requestId()))
        .isEqualTo(deferred ? "RECONCILING" : "CLAIMED");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void providerHistoryRequiresDispatchAndSubscriptionLink(boolean dispatchRetained) {
    var fixture = fixture();
    var creation = fixture.creation();
    var attemptId = UUID.randomUUID();
    var claim =
        fixture
            .transaction()
            .execute(
                status -> fixture.lifecycleRepository().claim(creation.requestId(), 1, attemptId));
    assertThat(claim).isNotNull();
    assertThat(claim.disposition()).isEqualTo(Disposition.CLAIMED);
    if (dispatchRetained) {
      fixture
          .transaction()
          .execute(status ->
              fixture
                  .lifecycleRepository()
                  .prepareProviderDispatch(claim.claim(), UUID.randomUUID()));
    }

    assertThatThrownBy(() ->
            fixture
                .transaction()
                .executeWithoutResult(status -> {
                  if (dispatchRetained) {
                    fixture
                        .jdbc()
                        .execute(
                            "SET CONSTRAINTS first_invoice_provider_history_custody IMMEDIATE");
                  }
                  fixture
                      .jdbc()
                      .update(
                          """
                          INSERT INTO subscription_provider_history
                              (provider_subscription_id, subscription_id, operation_kind,
                               request_id, provider_operation_id, role, effective_at, evidence_digest)
                          VALUES (?, ?, 'SUBSCRIPTION_PROVISIONING', ?, ?, 'canonical',
                                  clock_timestamp(), ?)
                          """,
                          "sub_" + UUID.randomUUID().toString().replace("-", ""),
                          creation.subscriptionId(),
                          creation.requestId(),
                          creation.subscriptionProvisioningRequestId(),
                          "sha256:" + "a".repeat(64));
                }))
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo(
                      dispatchRetained
                          ? "first_invoice_provider_link_custody"
                          : "canonical_provisioning_dispatch_claim_custody");
              assertThat(failure.getServerErrorMessage().getMessage())
                  .isEqualTo(
                      dispatchRetained
                          ? "Canonical provisioning provider linkage must commit with exact first-invoice checkout"
                          : "Canonical provisioning provider mapping requires the exact live dispatch claim");
            });
    assertClaimedWithoutInvoice(fixture);
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_provider_history", Integer.class))
        .isZero();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT provider_subscription_id FROM subscription WHERE subscription_id = ?",
                    String.class,
                    creation.subscriptionId()))
        .isNull();
  }

  @Test
  void subscriptionLinkTriggerRejectsLinkWithoutProviderHistory() {
    var fixture = fixture();
    var creation = fixture.creation();
    fixture
        .transaction()
        .execute(status ->
            fixture.lifecycleRepository().claim(creation.requestId(), 1, UUID.randomUUID()));
    String providerId = "sub_" + UUID.randomUUID().toString().replace("-", "");

    assertThatThrownBy(() ->
            fixture
                .transaction()
                .executeWithoutResult(status -> {
                  fixture
                      .jdbc()
                      .execute("SET CONSTRAINTS first_invoice_subscription_link_custody IMMEDIATE");
                  fixture
                      .jdbc()
                      .update(
                          "UPDATE subscription SET provider_subscription_id = ?, row_version = row_version + 1 WHERE subscription_id = ? AND provider_subscription_id IS NULL",
                          providerId,
                          creation.subscriptionId());
                }))
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("first_invoice_provider_link_custody");
            });
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT provider_subscription_id FROM subscription WHERE subscription_id = ?",
                    String.class,
                    creation.subscriptionId()))
        .isNull();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_provider_history", Integer.class))
        .isZero();
  }

  @Test
  void initialConsentRejectsDispatchOrVersionOneOutsideExactCommit(@TempDir Path custodyRoot) {
    var staleDispatch = fixture(custodyRoot);
    stampInitialDispatchInEarlierTransaction(staleDispatch);
    assertInitialConsentCustodyRejected(staleDispatch);

    var missingVersionOne = fixture(custodyRoot);
    rewriteInitialAuthorizationVersionForTest(missingVersionOne);
    assertInitialConsentCustodyRejected(missingVersionOne);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void firstAuthorizationMustMatchItsExactOriginalConsent(
      boolean shiftAuthorizationTimestamp, @TempDir Path custodyRoot) {
    var shortenedConsent = fixture(custodyRoot);
    if (shiftAuthorizationTimestamp) {
      shortenedConsent
          .jdbc()
          .execute(
              """
              CREATE FUNCTION shift_initial_authorization_consent_for_test()
              RETURNS TRIGGER LANGUAGE plpgsql AS $$
              BEGIN
                  NEW.consented_at := NEW.consented_at + INTERVAL '1 millisecond';
                  RETURN NEW;
              END;
              $$;
              CREATE TRIGGER a_shift_initial_authorization_consent
              BEFORE INSERT ON subscription_first_invoice_authorizations
              FOR EACH ROW WHEN (NEW.authorization_version = 1)
              EXECUTE FUNCTION shift_initial_authorization_consent_for_test();
              """);
    } else {
      // The owner computes the authorization deadline before the stored consent is shortened.
      shortenOriginalConsentForTest(shortenedConsent);
    }

    assertThatThrownBy(() ->
            shortenedConsent
                .awaitFirstInvoice()
                .prepareConfirmationDispatch(
                    CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD))
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("first_invoice_initial_authorization_deadline");
            });
    assertThat(
            shortenedConsent
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_first_invoice_confirmations", Integer.class))
        .isZero();
    assertThat(
            shortenedConsent
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_first_invoice_dispatches", Integer.class))
        .isZero();
    assertThat(
            shortenedConsent
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_first_invoice_authorizations",
                    Integer.class))
        .isZero();
    assertThat(
            shortenedConsent
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_first_invoice_command_claims",
                    Integer.class))
        .isZero();
    assertThat(shortenedConsent.awaitFirstInvoice().confirmations()).isZero();

    var nominal = fixture(custodyRoot);
    var dispatch =
        nominal
            .awaitFirstInvoice()
            .prepareConfirmationDispatch(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    assertThat(
            nominal
                .jdbc()
                .queryForObject(
                    """
                    SELECT auth.authorization_version = 1
                        AND auth.consented_at = consent.consented_at
                        AND auth.valid_until = consent.valid_until
                    FROM subscription_first_invoice_authorizations auth
                    JOIN subscription_first_invoice_confirmations consent
                        ON consent.request_id = auth.request_id
                        AND consent.subscription_id = auth.subscription_id
                    WHERE auth.request_id = ?
                    """,
                    Boolean.class,
                    dispatch.requestId()))
        .isTrue();
    assertThat(nominal.awaitFirstInvoice().confirmations()).isZero();
  }

  @Test
  void checkoutRefusesVersionBeyondTheExactClaimSuccessor(@TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION advance_checkout_version() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE subscription SET row_version = row_version + 1
                WHERE subscription_id = NEW.subscription_id;
                RETURN NULL;
            END;
            $$;
            """);
    fixture
        .jdbc()
        .execute(
            """
            CREATE TRIGGER advance_checkout_version AFTER UPDATE ON subscription_provisioning_work
            FOR EACH ROW WHEN (OLD.phase = 'CLAIMED' AND NEW.phase = 'AWAITING_PAYMENT')
            EXECUTE FUNCTION advance_checkout_version();
            """);
    assertThatThrownBy(fixture::awaitFirstInvoice)
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getMessage())
                  .contains("First invoice checkout requires the exact claim successor version");
            });
    assertThat(
            fixture
                .jdbc()
                .queryForObject("SELECT count(*) FROM subscription_first_invoices", Integer.class))
        .isZero();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_provisioning_work WHERE phase = 'AWAITING_PAYMENT'",
                    Integer.class))
        .isZero();
  }

  @Test
  void signedPaymentMustFollowExactCheckoutConsent(@TempDir Path custodyRoot)
      throws com.stripe.exception.SignatureVerificationException {
    var fixture = fixture(custodyRoot);
    var checkout = fixture.awaitFirstInvoice();
    fixture.clock().advance(Duration.ofSeconds(-30));
    var early = checkout.unconfirmedSignedSuccess();
    fixture.clock().advance(Duration.ofSeconds(30));
    var verified = checkout.verifier().verify(early.payload(), early.signature());
    assertThat(verified.eventCreatedAtEpochSeconds())
        .isLessThan(fixture.clock().instant().getEpochSecond());
    var dispatch = checkout.authorize(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);
    fixture
        .transaction()
        .executeWithoutResult(
            status -> new StripeEventInboxRepository(fixture.dsl()).retainOrReplay(verified));
    assertThatThrownBy(() ->
            fixture
                .jdbc()
                .update(
                    """
                    INSERT INTO subscription_first_invoice_success_evidence
                        (request_id, subscription_id, provider_event_id, event_payload_digest, tuple_digest, observed_at)
                    VALUES (?, ?, ?, ?, ?, clock_timestamp())
                    """,
                    dispatch.requestId(),
                    checkout.invoice().subscriptionId(),
                    verified.providerEventId(),
                    verified.payloadSha256(),
                    checkout.invoice().digest()))
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("first_invoice_success_chronology");
            });
    checkout.retainSignedSuccess();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_first_invoice_success_evidence",
                    Integer.class))
        .isEqualTo(1);
  }

  @Test
  void operatorRecoveryFindsRetainedIntakeOnlyAfterExactInvoiceMapping(@TempDir Path custodyRoot)
      throws com.stripe.exception.SignatureVerificationException {
    var fixture = fixture(custodyRoot);
    var early =
        CanonicalHostingSubscriptionTestFixture.verifiedFirstInvoiceSuccessBeforeCapture(
            fixture, true);
    var unrelated =
        CanonicalHostingSubscriptionTestFixture.verifiedFirstInvoiceSuccessBeforeCapture(
            fixture, false);
    var inbox = new StripeEventInboxRepository(fixture.dsl());
    var original = fixture.transaction().execute(status -> inbox.retainOrReplay(early));
    fixture.transaction().executeWithoutResult(status -> inbox.retainOrReplay(unrelated));

    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    """
                    SELECT count(*)
                    FROM pg_proc p
                    CROSS JOIN LATERAL aclexplode(coalesce(p.proacl, acldefault('f', p.proowner))) a
                    WHERE p.oid = 'account_first_invoice_operator_recovery(text,integer)'::regprocedure
                      AND a.grantee = 0 AND a.privilege_type = 'EXECUTE'
                    """,
                    Integer.class))
        .isZero();
    assertThatThrownBy(() -> operatorRecoveryEventIds(fixture, null, 65))
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class, failure -> assertThat(failure.getSQLState()).isEqualTo("22023"));
    assertThatThrownBy(() -> operatorRecoveryEventIds(fixture, "", 1))
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class, failure -> assertThat(failure.getSQLState()).isEqualTo("22023"));
    // The opaque TEXT position is valid independently of whether it names a retained row.
    assertThat(operatorRecoveryEventIds(fixture, "evt_" + "z".repeat(252), 1)).isEmpty();
    assertThat(operatorRecoveryEventIds(fixture, null, 2)).isEmpty();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT next_event_id FROM account_first_invoice_operator_recovery(NULL, 1)",
                    String.class))
        .isEqualTo(early.providerEventId());

    var invoice = fixture.awaitFirstInvoice().invoice();
    fixture.transaction().executeWithoutResult(status -> inbox.retainOrReplay(early));
    assertThat(operatorRecoveryEventIds(fixture, null, 2)).containsExactly(early.providerEventId());
    assertThat(operatorRecoveryEventIds(fixture, early.providerEventId(), 1)).isEmpty();
    assertOperatorRecoveryBinding(fixture, invoice, original);
  }

  @Test
  void operatorRecoveryPreservesFirstReceiptThatPredatesConsent(@TempDir Path custodyRoot)
      throws com.stripe.exception.SignatureVerificationException {
    var fixture = fixture(custodyRoot);
    var checkout = fixture.awaitFirstInvoice();
    fixture.clock().advance(Duration.ofSeconds(-30));
    var early = checkout.unconfirmedSignedSuccess();
    var first = checkout.verifier().verify(early.payload(), early.signature());
    fixture.clock().advance(Duration.ofSeconds(30));
    checkout.authorize(CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD);

    var inbox = new StripeEventInboxRepository(fixture.dsl());
    var retained = fixture.transaction().execute(status -> inbox.retainOrReplay(first));
    var redelivery = checkout.signWebhookPayload(early.payload());
    var verifiedAgain = checkout.verifier().verify(redelivery.payload(), redelivery.signature());
    assertThat(verifiedAgain.receivedAt()).isAfter(first.receivedAt());
    fixture.transaction().executeWithoutResult(status -> inbox.retainOrReplay(verifiedAgain));

    assertThat(operatorRecoveryEventIds(fixture, null, 2)).containsExactly(first.providerEventId());
    assertOperatorRecoveryBinding(fixture, checkout.invoice(), retained);
  }

  private static List<String> operatorRecoveryEventIds(
      CanonicalHostingSubscriptionTestFixture.Fixture fixture, String after, int pageSize) {
    return fixture
        .jdbc()
        .queryForList(
            """
            SELECT item->>'providerEventId'
            FROM account_first_invoice_operator_recovery(?, ?) page
            CROSS JOIN LATERAL jsonb_array_elements(page.items) item
            """,
            String.class,
            after,
            pageSize);
  }

  private static void assertOperatorRecoveryBinding(
      CanonicalHostingSubscriptionTestFixture.Fixture fixture,
      AccountHostingFirstInvoicePayment invoice,
      StripeEventInboxRecord original) {
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    """
                    SELECT item->>'eventPayloadDigest' = ?
                        AND (item->>'receivedAt')::timestamptz = ?
                        AND (item->>'subscriptionId')::uuid = ?
                        AND (item->>'creationRequestId')::uuid = ?
                        AND item->>'tupleDigest' = ?
                        AND item->>'disposition' = 'RECONCILIATION_REQUIRED'
                    FROM account_first_invoice_operator_recovery(NULL, 64) page
                    CROSS JOIN LATERAL jsonb_array_elements(page.items) item
                    WHERE item->>'providerEventId' = ?
                    """,
                    Boolean.class,
                    original.payloadSha256(),
                    OffsetDateTime.ofInstant(original.receivedAt(), ZoneOffset.UTC),
                    invoice.subscriptionId(),
                    invoice.creationRequestId(),
                    invoice.digest(),
                    original.providerEventId()))
        .isTrue();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_first_invoice_success_evidence",
                    Integer.class))
        .isZero();
  }

  private static void assertClaimedWithoutInvoice(
      CanonicalHostingSubscriptionTestFixture.Fixture fixture) {
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT phase FROM subscription_provisioning_work WHERE request_id = ?",
                    String.class,
                    fixture.creation().requestId()))
        .isEqualTo("CLAIMED");
    assertThat(
            fixture
                .jdbc()
                .queryForObject("SELECT count(*) FROM subscription_first_invoices", Integer.class))
        .isZero();
  }

  private static void assertNoProviderLink(
      CanonicalHostingSubscriptionTestFixture.Fixture fixture) {
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT provider_subscription_id FROM subscription WHERE subscription_id = ?",
                    String.class,
                    fixture.creation().subscriptionId()))
        .isNull();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_provider_history", Integer.class))
        .isZero();
  }

  private static void requireCurrentCheckoutTransaction(
      CanonicalHostingSubscriptionTestFixture.Fixture fixture) {
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION require_current_checkout_transaction() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.checkout_transaction_id IS DISTINCT FROM txid_current() THEN
                    RAISE EXCEPTION 'Checkout transaction stamp must equal the writing transaction';
                END IF;
                RETURN NEW;
            END;
            $$;
            """);
    fixture
        .jdbc()
        .execute(
            """
            CREATE TRIGGER zz_require_invoice_checkout_transaction
            BEFORE INSERT ON subscription_first_invoices
            FOR EACH ROW EXECUTE FUNCTION require_current_checkout_transaction();
            """);
    fixture
        .jdbc()
        .execute(
            """
            CREATE TRIGGER zz_require_work_checkout_transaction
            BEFORE UPDATE ON subscription_provisioning_work
            FOR EACH ROW WHEN (OLD.phase = 'CLAIMED' AND NEW.phase = 'AWAITING_PAYMENT')
            EXECUTE FUNCTION require_current_checkout_transaction();
            """);
  }

  private static void stampCheckoutInEarlierTransaction(
      CanonicalHostingSubscriptionTestFixture.Fixture fixture) {
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION stamp_checkout_in_earlier_transaction() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                NEW.checkout_transaction_id := txid_current() - 1;
                RETURN NEW;
            END;
            $$;
            """);
    fixture
        .jdbc()
        .execute(
            """
            CREATE TRIGGER zz_earlier_invoice_checkout_transaction
            BEFORE INSERT ON subscription_first_invoices
            FOR EACH ROW EXECUTE FUNCTION stamp_checkout_in_earlier_transaction();
            """);
    fixture
        .jdbc()
        .execute(
            """
            CREATE TRIGGER zz_earlier_work_checkout_transaction
            BEFORE UPDATE ON subscription_provisioning_work
            FOR EACH ROW WHEN (OLD.phase = 'CLAIMED' AND NEW.phase = 'AWAITING_PAYMENT')
            EXECUTE FUNCTION stamp_checkout_in_earlier_transaction();
            """);
  }

  private static void shortenOriginalConsentForTest(
      CanonicalHostingSubscriptionTestFixture.Fixture fixture) {
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION shorten_original_consent_for_test() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                NEW.valid_until := NEW.consented_at + INTERVAL '60 seconds';
                RETURN NEW;
            END;
            $$;
            """);
    fixture
        .jdbc()
        .execute(
            """
            CREATE TRIGGER a_shorten_original_consent_for_test
            BEFORE INSERT ON subscription_first_invoice_confirmations
            FOR EACH ROW EXECUTE FUNCTION shorten_original_consent_for_test();
            """);
  }

  private static void assertInitialConsentCustodyRejected(
      CanonicalHostingSubscriptionTestFixture.Fixture fixture) {
    assertThatThrownBy(() ->
            fixture
                .awaitFirstInvoice()
                .prepareConfirmationDispatch(
                    CanonicalHostingSubscriptionTestFixture.BILLING_PASSWORD))
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("first_invoice_initial_checkout_complete");
            });
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_first_invoice_confirmations", Integer.class))
        .isZero();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_first_invoice_dispatches", Integer.class))
        .isZero();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM subscription_first_invoice_authorizations",
                    Integer.class))
        .isZero();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM account_recent_reauthentication_evidence", Integer.class))
        .isEqualTo(1);
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT count(*) FROM account_recent_reauthentication_consumptions",
                    Integer.class))
        .isZero();
    assertThat(fixture.awaitFirstInvoice().confirmations()).isZero();
  }

  private static void stampInitialDispatchInEarlierTransaction(
      CanonicalHostingSubscriptionTestFixture.Fixture fixture) {
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION stamp_initial_dispatch_in_earlier_transaction() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                NEW.created_transaction_id := txid_current() - 1;
                RETURN NEW;
            END;
            $$;
            """);
    fixture
        .jdbc()
        .execute(
            """
            CREATE TRIGGER zz_stamp_initial_dispatch_in_earlier_transaction
            BEFORE INSERT ON subscription_first_invoice_dispatches
            FOR EACH ROW EXECUTE FUNCTION stamp_initial_dispatch_in_earlier_transaction();
            """);
  }

  private static void rewriteInitialAuthorizationVersionForTest(
      CanonicalHostingSubscriptionTestFixture.Fixture fixture) {
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION rewrite_initial_authorization_version_for_test() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                NEW.authorization_version := 2;
                RETURN NEW;
            END;
            $$;
            """);
    fixture
        .jdbc()
        .execute(
            """
            CREATE TRIGGER zz_rewrite_initial_authorization_version_for_test
            BEFORE INSERT ON subscription_first_invoice_authorizations
            FOR EACH ROW EXECUTE FUNCTION rewrite_initial_authorization_version_for_test();
            """);
  }

  private static CanonicalHostingSubscriptionTestFixture.Fixture fixture() {
    return CanonicalHostingSubscriptionTestFixture.create(newSchema());
  }

  private static CanonicalHostingSubscriptionTestFixture.Fixture fixture(Path custodyRoot) {
    return CanonicalHostingSubscriptionTestFixture.create(newSchema())
        .withCheckoutDirectory(custodyRoot);
  }

  private static DataSource newSchema() {
    String schema = "first_invoice_custody_" + UUID.randomUUID().toString().replace("-", "");
    var source = POSTGRES.dataSource(schema);
    Flyway.configure()
        .dataSource(source)
        .schemas(schema)
        .defaultSchema(schema)
        .placeholders(Map.of("serviceSchema", schema))
        .locations("classpath:db/migration", "classpath:db/migration/saga")
        .load()
        .migrate();
    return source;
  }
}
