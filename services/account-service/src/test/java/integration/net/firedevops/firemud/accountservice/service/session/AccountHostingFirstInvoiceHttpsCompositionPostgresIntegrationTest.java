package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import de.mkammerer.argon2.Argon2;
import de.mkammerer.argon2.Argon2Factory;
import integration.net.firedevops.firemud.accountservice.repository.CanonicalHostingSubscriptionTestFixture;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLContext;
import net.firedevops.firemud.accountservice.controller.AccountHostingFirstInvoiceController;
import net.firedevops.firemud.accountservice.controller.AccountHostingFirstInvoiceWebhookController;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.StripeEventInboxRepository;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseCacheFixture;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.TestContainerImages;
import org.apache.catalina.startup.Tomcat;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.jooq.Record;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurationSupport;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Actual HTTPS/MVC to genuine Account control-ui/current primary authentication and PostgreSQL.
 * Test signer/policy/custody and Stripe SDK transport are controlled. No live charge, registration
 * or installed custody is established. This definition requires physical Docker execution.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class AccountHostingFirstInvoiceHttpsCompositionPostgresIntegrationTest {
  private static final String PASSWORD = "test-only-first-invoice-password";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Network NETWORK = Network.newNetwork();

  @Container
  static final PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static final GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .withNetworkAliases("first-invoice-primary")
          .withExposedPorts(6379)
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--protected-mode",
              "no",
              "--appendonly",
              "yes",
              "--appendfsync",
              "always");

  @Container
  static final GenericContainer<?> replica =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .dependsOn(redis)
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--protected-mode",
              "no",
              "--appendonly",
              "yes",
              "--appendfsync",
              "always",
              "--replicaof",
              "first-invoice-primary",
              "6379");

  // Dedicated run-owned Cache/Rate-Limit instance, never the Coordination Redis endpoint.
  @Container
  static final AccountCredentialAbuseCacheFixture.CacheContainer credentialCache =
      AccountCredentialAbuseCacheFixture.container();

  @TempDir Path temporary;

  @Test
  void billingReauthenticationDoesNotHoldIssuerSourceAcrossOtpVerificationAndRollsBackBindFailure()
      throws Exception {
    try (var owners =
        new AccountControlUiOriginalOrderFixture(
            postgres.getJdbcUrl(),
            postgres.getUsername(),
            postgres.getPassword(),
            redis.getHost(),
            redis.getMappedPort(6379),
            temporary)) {
      var first = owners.issueCertifiedAccount(PASSWORD);
      var second = owners.issueCertifiedAccount(PASSWORD);
      var dataSource = Objects.requireNonNull(first.sources().manager.getDataSource());
      var firstHosting =
          CanonicalHostingSubscriptionTestFixture.createAwaitingPayment(
              dataSource, first.account(), temporary);
      var secondHosting =
          CanonicalHostingSubscriptionTestFixture.createAwaitingPayment(
              dataSource, second.account(), temporary);
      var reauthentication =
          new AccountRecentReauthenticationService(
              first.sources().primary,
              first.sources().accounts,
              new AccountAuthorityGenerationRepository(firstHosting.dsl()),
              new AccountRecentReauthenticationRepository(firstHosting.dsl()),
              new AccountRecentReauthenticationPolicyRepository(firstHosting.dsl()),
              first.sources().manager,
              firstHosting.clock(),
              new AccountControlUiResponseCryptography(
                  new AccountControlUiKeyring(temporary.resolve("custody")), firstHosting.clock()));
      var payments =
          new AccountHostingFirstInvoicePaymentService(
              first.actors(),
              reauthentication,
              firstHosting.firstInvoiceRepository(),
              new StripeEventInboxRepository(firstHosting.dsl()),
              firstHosting.firstInvoiceProvider(),
              firstHosting.webhookVerifier(),
              firstHosting.service(),
              first.sources().manager);

      // The second issuance must not make the first Account actor stale; both are current inputs
      // to the same billing owner and share the Account ISSUER producer source.
      assertThat(first.actors().authenticateAccount(first.compact()).accountId())
          .isEqualTo(first.account().getAccountUuid());
      assertThat(second.actors().authenticateAccount(second.compact()).accountId())
          .isEqualTo(second.account().getAccountUuid());
      first.sources().installGlobalOtp(first.account(), "test-only-paused-billing-otp");
      var firstTuple =
          payments.describeOwner(first.compact(), firstHosting.creation().subscriptionId());
      var secondTuple =
          payments.describeOwner(second.compact(), secondHosting.creation().subscriptionId());
      UUID firstReauthenticationRequest = UUID.randomUUID();
      UUID firstAuthorizationRequest = UUID.randomUUID();
      UUID secondReauthenticationRequest = UUID.randomUUID();
      UUID secondAuthorizationRequest = UUID.randomUUID();
      String otpBefore = otpRowImage(firstHosting, first.account().getId());
      Map<String, String> firstBillingBefore =
          firstInvoiceRowImages(firstHosting, firstTuple.subscriptionId());

      firstHosting
          .dsl()
          .execute(
              "CREATE FUNCTION fixture_refuse_paused_reauthentication_binding() RETURNS trigger "
                  + "LANGUAGE plpgsql AS $$ BEGIN IF NEW.subscription_id = '"
                  + firstTuple.subscriptionId()
                  + "'::uuid THEN RAISE EXCEPTION 'controlled paused billing reauthentication bind"
                  + " rollback' USING ERRCODE = '23514'; END IF; RETURN NEW; END; $$");
      firstHosting
          .dsl()
          .execute(
              "CREATE TRIGGER fixture_refuse_paused_reauthentication_binding BEFORE INSERT "
                  + "ON subscription_first_invoice_operation_fences FOR EACH ROW "
                  + "EXECUTE FUNCTION fixture_refuse_paused_reauthentication_binding()");
      CountDownLatch verificationPaused = new CountDownLatch(1);
      CountDownLatch releaseVerification = new CountDownLatch(1);
      try (var requestExecutor = new TestRequestExecutor()) {
        var firstAttempt =
            requestExecutor
                .executor()
                .submit(() ->
                    reauthenticateWithPausedFirstVerification(
                        payments,
                        first,
                        firstTuple,
                        firstReauthenticationRequest,
                        firstAuthorizationRequest,
                        "test-only-paused-billing-otp",
                        verificationPaused,
                        releaseVerification));
        try {
          assertThat(verificationPaused.await(30, TimeUnit.SECONDS)).isTrue();

          // The existing HTTPS test exercises the registered controller route. This direct owner
          // call gives deterministic control over the KDF worker: Account 2 must finish while
          // Account 1's primary-auth path is stopped inside Argon2. Under the old order, Account 1
          // retains the shared ISSUER lock and this call refuses at NOWAIT.
          UUID secondEvidence =
              reauthenticateInitialInvoice(
                  payments,
                  second,
                  secondTuple,
                  secondReauthenticationRequest,
                  secondAuthorizationRequest,
                  PASSWORD);
          assertThat(secondEvidence).isNotNull();
          assertThat(
                  firstHosting
                      .dsl()
                      .fetchSingle(
                          "SELECT account_uuid, reauthentication_evidence_id FROM"
                              + " subscription_first_invoice_operation_fences WHERE subscription_id"
                              + " = ?",
                          secondTuple.subscriptionId())
                      .get("account_uuid", UUID.class))
              .isEqualTo(second.account().getAccountUuid());
          assertThat(
                  firstHosting
                      .dsl()
                      .fetchSingle(
                          "SELECT reauthentication_evidence_id FROM"
                              + " subscription_first_invoice_operation_fences WHERE subscription_id"
                              + " = ?",
                          secondTuple.subscriptionId())
                      .get("reauthentication_evidence_id", UUID.class))
              .isEqualTo(secondEvidence);
        } finally {
          releaseVerification.countDown();
        }

        assertThatThrownBy(() -> firstAttempt.get(60, TimeUnit.SECONDS))
            .isInstanceOf(ExecutionException.class)
            .satisfies(failure ->
                assertThat(throwableMessages(failure))
                    .contains("controlled paused billing reauthentication bind rollback"));
      } finally {
        firstHosting
            .dsl()
            .execute(
                "DROP TRIGGER fixture_refuse_paused_reauthentication_binding "
                    + "ON subscription_first_invoice_operation_fences");
        firstHosting
            .dsl()
            .execute("DROP FUNCTION fixture_refuse_paused_reauthentication_binding()");
      }

      assertThat(otpRowImage(firstHosting, first.account().getId())).isEqualTo(otpBefore);
      assertThat(firstInvoiceRowImages(firstHosting, firstTuple.subscriptionId()))
          .isEqualTo(firstBillingBefore);
      assertThat(
              firstHosting
                  .dsl()
                  .fetchSingle(
                      "SELECT count(*) FROM account_recent_reauthentication_evidence WHERE"
                          + " request_id = ?",
                      firstReauthenticationRequest)
                  .get(0, Long.class))
          .isZero();
      assertThat(
              firstHosting
                  .dsl()
                  .fetchSingle(
                      "SELECT count(*) FROM account_recent_reauthentication_replay_credentials "
                          + "WHERE request_id = ?",
                      firstReauthenticationRequest)
                  .get(0, Long.class))
          .isZero();
      assertThat(
              firstHosting
                  .dsl()
                  .fetchSingle(
                      "SELECT count(*) FROM account_recent_reauthentication_consumptions "
                          + "WHERE creation_operation_id = ?",
                      firstAuthorizationRequest)
                  .get(0, Long.class))
          .isZero();
      assertThat(
              firstHosting
                  .dsl()
                  .fetchSingle(
                      "SELECT count(*) FROM subscription_first_invoice_operation_fences "
                          + "WHERE subscription_id = ?",
                      firstTuple.subscriptionId())
                  .get(0, Long.class))
          .isZero();
      assertThat(
              firstHosting
                  .dsl()
                  .fetchSingle(
                      "SELECT evidence.xmin::text AS evidence_xmin, proof.xmin::text AS proof_xmin,"
                          + " fence.xmin::text AS fence_xmin, evidence.billing_context_digest,"
                          + " fence.binding_digest FROM account_recent_reauthentication_evidence"
                          + " evidence JOIN account_recent_reauthentication_replay_credentials"
                          + " proof ON proof.evidence_id = evidence.evidence_id JOIN"
                          + " subscription_first_invoice_operation_fences fence ON"
                          + " fence.reauthentication_evidence_id = evidence.evidence_id WHERE"
                          + " evidence.evidence_id = ?",
                      firstHosting
                          .dsl()
                          .fetchSingle(
                              "SELECT reauthentication_evidence_id FROM"
                                  + " subscription_first_invoice_operation_fences WHERE"
                                  + " subscription_id = ?",
                              secondTuple.subscriptionId())
                          .get("reauthentication_evidence_id", UUID.class)))
          .satisfies(row -> {
            assertThat(row.get("evidence_xmin", String.class))
                .isEqualTo(row.get("proof_xmin", String.class))
                .isEqualTo(row.get("fence_xmin", String.class));
            assertThat(row.get("billing_context_digest", String.class))
                .isEqualTo(row.get("binding_digest", String.class));
          });
      assertThat(
              firstHosting
                  .dsl()
                  .fetchSingle(
                      "SELECT count(*) FROM account_recent_reauthentication_evidence WHERE"
                          + " request_id = ?",
                      secondReauthenticationRequest)
                  .get(0, Long.class))
          .isOne();

      UUID firstEvidence =
          reauthenticateInitialInvoice(
              payments,
              first,
              firstTuple,
              firstReauthenticationRequest,
              firstAuthorizationRequest,
              "test-only-paused-billing-otp");
      assertThat(firstEvidence).isNotNull();
      assertThat(otpRowImage(firstHosting, first.account().getId())).isEqualTo("<absent>");
      assertThat(
              firstHosting
                  .dsl()
                  .fetchSingle(
                      "SELECT evidence.request_id, evidence.billing_context_digest,"
                          + " fence.binding_digest, fence.account_uuid FROM"
                          + " account_recent_reauthentication_evidence evidence JOIN"
                          + " subscription_first_invoice_operation_fences fence ON"
                          + " fence.reauthentication_evidence_id = evidence.evidence_id"
                          + " WHERE evidence.evidence_id = ? AND fence.subscription_id = ?",
                      firstEvidence,
                      firstTuple.subscriptionId()))
          .satisfies(row -> {
            assertThat(row.get("request_id", UUID.class)).isEqualTo(firstReauthenticationRequest);
            assertThat(row.get("account_uuid", UUID.class))
                .isEqualTo(first.account().getAccountUuid());
            assertThat(row.get("billing_context_digest", String.class))
                .isEqualTo(row.get("binding_digest", String.class));
          });
    }
  }

  @Test
  void actualHttpsOwnerConsentScaAndExactSignedCompletionGrantAuthorityOnlyAfterReadback()
      throws Exception {
    try (var abuse = new AccountCredentialAbuseCacheFixture(credentialCache);
        var owners =
            new AccountControlUiOriginalOrderFixture(
                postgres.getJdbcUrl(),
                postgres.getUsername(),
                postgres.getPassword(),
                redis.getHost(),
                redis.getMappedPort(6379),
                temporary,
                abuse.service())) {
      var issued = owners.issueCertifiedAccount(PASSWORD);
      var hosting =
          CanonicalHostingSubscriptionTestFixture.createAwaitingPayment(
              Objects.requireNonNull(issued.sources().manager.getDataSource()),
              issued.account(),
              temporary);
      var reauthentication =
          new AccountRecentReauthenticationService(
              issued.sources().primary,
              issued.sources().accounts,
              new AccountAuthorityGenerationRepository(hosting.dsl()),
              new AccountRecentReauthenticationRepository(hosting.dsl()),
              new AccountRecentReauthenticationPolicyRepository(hosting.dsl()),
              issued.sources().manager,
              hosting.clock(),
              new AccountControlUiResponseCryptography(
                  new AccountControlUiKeyring(temporary.resolve("custody")), hosting.clock()));
      var payments =
          new AccountHostingFirstInvoicePaymentService(
              issued.actors(),
              reauthentication,
              hosting.firstInvoiceRepository(),
              new StripeEventInboxRepository(hosting.dsl()),
              hosting.firstInvoiceProvider(),
              hosting.webhookVerifier(),
              hosting.service(),
              issued.sources().manager);
      var renewalGate = new OwnerEntryGate("/first-invoice/renew");
      var exactRetryGate = new OwnerEntryGate("/first-invoice/confirm", 2, false);
      try (var https =
              new HttpsReceiver(
                  temporary,
                  new AccountHostingFirstInvoiceController(payments),
                  renewalGate,
                  exactRetryGate);
          var requestExecutor = new TestRequestExecutor();
          var releaseRenewalGate = renewalGate;
          var releaseExactRetryGate = exactRetryGate) {
        String path =
            "/billing/hosting/subscriptions/"
                + hosting.creation().subscriptionId()
                + "/first-invoice";
        var unauthenticated = https.request("GET", path, null, null);
        assertThat(unauthenticated.statusCode()).isEqualTo(401);
        assertThat(unauthenticated.body()).doesNotContain("secret_", PASSWORD);
        var owner = https.request("GET", path, issued.compact(), null);
        assertThat(owner.statusCode()).isEqualTo(200);
        assertThat(owner.headers().firstValue("cache-control")).contains("no-store");
        JsonNode tuple = JSON.readTree(owner.body());
        assertThat(tuple.path("state").asText()).isEqualTo("AWAITING_PAYMENT");
        assertThat(tuple.path("amount").asText()).isEqualTo("2400");
        assertThat(tuple.path("currency").asText()).isEqualTo("usd");
        assertThat(tuple.path("confirmationRequestId").isNull()).isTrue();
        assertNoReceipt(hosting);

        UUID confirmation = UUID.randomUUID();
        var unboundProof =
            https.request(
                "POST",
                path + "/reauthenticate",
                issued.compact(),
                Map.of(
                    "requestId",
                    UUID.randomUUID(),
                    "confirmationRequestId",
                    confirmation,
                    "email",
                    issued.account().getEmail(),
                    "secret",
                    PASSWORD));
        assertThat(unboundProof.statusCode()).isEqualTo(400);
        var wrongCredential =
            new java.util.HashMap<>(
                billingReauthenticationRequest(
                    tuple,
                    UUID.randomUUID(),
                    confirmation,
                    confirmation,
                    0L,
                    "INITIAL_CONFIRMATION",
                    issued.account().getEmail()));
        wrongCredential.put("secret", "incorrect-billing-secret");
        var deniedProof =
            https.request("POST", path + "/reauthenticate", issued.compact(), wrongCredential);
        assertThat(deniedProof.statusCode()).isEqualTo(401);
        assertThat(deniedProof.headers().firstValue("cache-control")).contains("no-store");
        var credentialDenial = JSON.readTree(deniedProof.body());
        assertThat(credentialDenial.path("status").asText()).isEqualTo("ERROR");
        assertThat(credentialDenial.path("data").isNull()).isTrue();
        assertThat(credentialDenial.path("error").path("code").asText())
            .isIn("AUTH_INVALID_CREDENTIALS", "INVALID_CREDENTIALS");
        assertThat(https.request("GET", path, issued.compact(), null).statusCode()).isEqualTo(200);
        assertThat(count(hosting, "SELECT count(*) FROM account_recent_reauthentication_evidence"))
            .isZero();
        assertThat(
                count(hosting, "SELECT count(*) FROM subscription_first_invoice_operation_fences"))
            .isZero();
        var proof =
            https.request(
                "POST",
                path + "/reauthenticate",
                issued.compact(),
                billingReauthenticationRequest(
                    tuple,
                    UUID.randomUUID(),
                    confirmation,
                    confirmation,
                    0L,
                    "INITIAL_CONFIRMATION",
                    issued.account().getEmail()));
        assertThat(proof.statusCode()).isEqualTo(200);
        UUID evidence = UUID.fromString(JSON.readTree(proof.body()).path("evidenceId").asText());
        assertThat(
                hosting
                    .dsl()
                    .fetchSingle(
                        "SELECT purpose FROM account_recent_reauthentication_evidence WHERE"
                            + " evidence_id = ?",
                        evidence)
                    .get(0, String.class))
            .isEqualTo(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
        UUID competingAuthorization = UUID.randomUUID();
        var competingProof =
            https.request(
                "POST",
                path + "/reauthenticate",
                issued.compact(),
                billingReauthenticationRequest(
                    tuple,
                    UUID.randomUUID(),
                    competingAuthorization,
                    confirmation,
                    0L,
                    "PRE_ROW_RENEWAL",
                    issued.account().getEmail()));
        assertThat(competingProof.statusCode()).isEqualTo(200);
        UUID competingEvidence =
            UUID.fromString(JSON.readTree(competingProof.body()).path("evidenceId").asText());
        Map<String, Object> consent =
            Map.of(
                "requestId",
                confirmation,
                "expectedRowVersion",
                tuple.path("expectedRowVersion").asLong(),
                "reauthenticationEvidenceId",
                evidence,
                "acceptedTupleDigest",
                tuple.path("tupleDigest").asText(),
                "acceptCharge",
                true);
        Map<String, Object> stalePreRowRenewal =
            Map.of(
                "requestId",
                confirmation,
                "authorizationRequestId",
                competingAuthorization,
                "expectedRowVersion",
                tuple.path("expectedRowVersion").asLong(),
                "expectedAuthorizationVersion",
                0L,
                "reauthenticationEvidenceId",
                competingEvidence,
                "acceptedTupleDigest",
                tuple.path("tupleDigest").asText(),
                "acceptCharge",
                true);
        var delayedPreRowRenewal =
            asyncRequest(
                https,
                "POST",
                path + "/renew",
                issued.compact(),
                stalePreRowRenewal,
                null,
                requestExecutor);
        assertThat(renewalGate.arrived.await(30, TimeUnit.SECONDS)).isTrue();
        hosting.firstInvoiceConfirmationStatus("requires_action");
        var openingEvidenceBefore =
            hosting
                .dsl()
                .fetchSingle(
                    "SELECT encode(request_payload, 'hex') AS request_payload_hex, request_digest, "
                        + "billing_context_digest, xmin::text AS row_xmin "
                        + "FROM account_recent_reauthentication_evidence WHERE evidence_id = ?",
                    evidence);
        hosting.dsl().execute("CREATE SEQUENCE fixture_authorization_rollback_observed");
        hosting
            .dsl()
            .execute(
                "CREATE FUNCTION reject_first_invoice_authorization() RETURNS TRIGGER LANGUAGE"
                    + " plpgsql AS $$ BEGIN"
                    + " PERFORM nextval('fixture_authorization_rollback_observed');"
                    + " RAISE EXCEPTION 'controlled first-invoice authorization"
                    + " rollback' USING ERRCODE='23514'; END; $$");
        hosting
            .dsl()
            .execute(
                "CREATE TRIGGER reject_first_invoice_authorization BEFORE INSERT ON "
                    + "subscription_first_invoice_authorizations FOR EACH ROW "
                    + "EXECUTE FUNCTION reject_first_invoice_authorization()");
        try {
          assertThat(
                  https.request("POST", path + "/confirm", issued.compact(), consent).statusCode())
              .isEqualTo(500);
          assertThat(
                  hosting
                      .dsl()
                      .fetchSingle("SELECT is_called FROM fixture_authorization_rollback_observed")
                      .get(0, Boolean.class))
              .isTrue();
          assertThat(consumptionCount(hosting, evidence)).isZero();
          assertThat(
                  count(hosting, "SELECT count(*) FROM subscription_first_invoice_confirmations"))
              .isZero();
          assertThat(count(hosting, "SELECT count(*) FROM subscription_first_invoice_dispatches"))
              .isZero();
          assertThat(
                  count(hosting, "SELECT count(*) FROM subscription_first_invoice_authorizations"))
              .isZero();
          assertThat(
                  count(
                      hosting, "SELECT count(*) FROM subscription_first_invoice_operation_fences"))
              .isOne();
          assertNoReceipt(hosting);
          assertThat(
                  hosting
                      .dsl()
                      .fetchSingle(
                          "SELECT encode(request_payload, 'hex') AS request_payload_hex,"
                              + " request_digest, billing_context_digest, xmin::text AS row_xmin"
                              + " FROM account_recent_reauthentication_evidence WHERE evidence_id ="
                              + " ?",
                          evidence))
              .isEqualTo(openingEvidenceBefore);
        } finally {
          hosting
              .dsl()
              .execute(
                  "DROP TRIGGER reject_first_invoice_authorization ON"
                      + " subscription_first_invoice_authorizations");
          hosting.dsl().execute("DROP FUNCTION reject_first_invoice_authorization()");
          hosting.dsl().execute("DROP SEQUENCE fixture_authorization_rollback_observed");
        }
        hosting.loseNextFirstInvoiceConfirmationResponse();
        var uncertain = https.request("POST", path + "/confirm", issued.compact(), consent);
        assertThat(uncertain.statusCode()).isEqualTo(502);
        assertThat(uncertain.body()).contains("FIRST_INVOICE_PROVIDER_UNCERTAIN");
        assertThat(hosting.firstInvoiceConfirmations()).isEqualTo(1);
        assertThat(count(hosting, "SELECT count(*) FROM subscription_first_invoice_command_claims"))
            .isOne();
        var providerReadArrivals = new CountDownLatch(2);
        var releaseProviderReads = new CountDownLatch(1);
        hosting.duringFirstInvoiceRead(() -> {
          providerReadArrivals.countDown();
          try {
            if (!releaseProviderReads.await(60, TimeUnit.SECONDS)) {
              throw new IllegalStateException("Test provider-read gate did not release");
            }
          } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted test provider-read gate", failure);
          }
        });
        exactRetryGate.arm();
        var exactRetryOne =
            asyncRequest(
                https, "POST", path + "/confirm", issued.compact(), consent, null, requestExecutor);
        var exactRetryTwo =
            asyncRequest(
                https, "POST", path + "/confirm", issued.compact(), consent, null, requestExecutor);
        try {
          assertThat(exactRetryGate.arrived.await(30, TimeUnit.SECONDS))
              .as("both exact retries reached the Account owner while still in flight")
              .isTrue();
          assertThat(exactRetryOne.isDone()).isFalse();
          assertThat(exactRetryTwo.isDone()).isFalse();
          releaseExactRetryGate.releaseNow();
          assertThat(providerReadArrivals.await(30, TimeUnit.SECONDS))
              .as("both exact retries reached the same controlled provider invoice read")
              .isTrue();
          assertThat(exactRetryOne.isDone()).isFalse();
          assertThat(exactRetryTwo.isDone()).isFalse();
        } finally {
          releaseProviderReads.countDown();
          hosting.duringFirstInvoiceRead(null);
          releaseExactRetryGate.releaseNow();
        }
        var handoff = exactRetryOne.get(60, TimeUnit.SECONDS);
        var duplicateHandoff = exactRetryTwo.get(60, TimeUnit.SECONDS);
        for (var retryHandoff : List.of(handoff, duplicateHandoff)) {
          assertThat(retryHandoff.statusCode()).isEqualTo(200);
          assertThat(retryHandoff.headers().firstValue("cache-control")).contains("no-store");
          var body = JSON.readTree(retryHandoff.body());
          assertThat(body.path("status").asText()).isEqualTo("requires_action");
          assertThat(body.path("clientSecret").asText())
              .isEqualTo(hosting.firstInvoice().paymentIntentId() + "_secret_testOnly");
        }
        assertThat(hosting.firstInvoiceConfirmations()).isEqualTo(1);
        assertThat(
                hosting
                    .dsl()
                    .fetchSingle(
                        "SELECT provider_idempotency_id FROM"
                            + " subscription_first_invoice_confirmations WHERE request_id = ?",
                        confirmation)
                    .get("provider_idempotency_id", UUID.class)
                    .toString())
            .isEqualTo(hosting.lastFirstInvoiceConfirmationIdempotencyKey());
        assertNoReceipt(hosting);
        releaseRenewalGate.releaseNow();
        assertThat(delayedPreRowRenewal.get(60, TimeUnit.SECONDS).statusCode()).isEqualTo(409);
        assertThat(consumptionCount(hosting, competingEvidence)).isZero();
        assertThat(consumptionCount(hosting, evidence)).isOne();
        UUID authorization = UUID.randomUUID();
        var renewedProof =
            https.request(
                "POST",
                path + "/reauthenticate",
                issued.compact(),
                billingReauthenticationRequest(
                    tuple,
                    UUID.randomUUID(),
                    authorization,
                    confirmation,
                    1L,
                    "FOLLOWUP_RENEWAL",
                    issued.account().getEmail()));
        assertThat(renewedProof.statusCode()).isEqualTo(200);
        Map<String, Object> renewal = new java.util.HashMap<>(consent);
        renewal.put("authorizationRequestId", authorization);
        renewal.put("expectedAuthorizationVersion", 1);
        renewal.put(
            "reauthenticationEvidenceId",
            JSON.readTree(renewedProof.body()).path("evidenceId").asText());
        var changed = new java.util.HashMap<>(renewal);
        changed.put("acceptedTupleDigest", "sha256:" + "c".repeat(64));
        assertThat(https.request("POST", path + "/renew", issued.compact(), changed).statusCode())
            .isEqualTo(409);
        var renewed = https.request("POST", path + "/renew", issued.compact(), renewal);
        assertThat(renewed.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(renewed.body()).path("status").asText())
            .isEqualTo("requires_action");
        assertThat(JSON.readTree(renewed.body()).path("clientSecret").asText())
            .isEqualTo(hosting.firstInvoice().paymentIntentId() + "_secret_testOnly");
        assertThat(renewed.headers().firstValue("cache-control")).contains("no-store");
        assertThat(https.request("POST", path + "/renew", issued.compact(), renewal).statusCode())
            .isEqualTo(200);
        assertThat(hosting.firstInvoiceConfirmations()).isEqualTo(1);
        assertThat(
                hosting
                    .dsl()
                    .fetchSingle("SELECT count(*) FROM subscription_first_invoice_command_claims")
                    .get(0, Long.class))
            .isOne();
        assertThat(
                hosting
                    .dsl()
                    .fetchSingle("SELECT count(*) FROM subscription_first_invoice_authorizations")
                    .get(0, Long.class))
            .isEqualTo(2);
        // A newer explicit authorization invalidates older disclosure/command permissions.
        assertThat(https.request("POST", path + "/confirm", issued.compact(), consent).statusCode())
            .isEqualTo(409);
        assertThat(
                JSON.readTree(https.request("GET", path, issued.compact(), null).body())
                    .path("state")
                    .asText())
            .isEqualTo("AWAITING_PAYMENT");
        // An already-expired renewal refuses disclosure. Restore the clock for
        // the later paid provider readback.
        var beforeExpiryCheck = hosting.clock().instant();
        try {
          hosting.clock().advance(Duration.ofMinutes(6));
          var expired = https.request("POST", path + "/renew", issued.compact(), renewal);
          assertThat(expired.statusCode()).isEqualTo(409);
          assertThat(expired.body()).doesNotContain("clientSecret", "secret_");
          assertThat(hosting.firstInvoiceConfirmations()).isEqualTo(1);
        } finally {
          hosting.clock().advance(Duration.between(hosting.clock().instant(), beforeExpiryCheck));
        }
        // Even provider success/browser return remains pending until exact signed completion.
        hosting.firstInvoiceStatus("succeeded");
        hosting.providerStatus("active");
        assertThat(
                JSON.readTree(https.request("GET", path, issued.compact(), null).body())
                    .path("state")
                    .asText())
            .isEqualTo("AWAITING_PAYMENT");
        assertNoReceipt(hosting);
        var consentAt =
            hosting
                .dsl()
                .fetchSingle(
                    "SELECT consented_at FROM subscription_first_invoice_confirmations WHERE"
                        + " request_id = ?",
                    confirmation)
                .get(0, OffsetDateTime.class)
                .toInstant();
        var databaseTime = billingFixtureDatabaseTime(hosting.dsl());
        long providerSecondDeadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (databaseTime.getEpochSecond() <= consentAt.getEpochSecond()) {
          if (System.nanoTime() >= providerSecondDeadline)
            throw new AssertionError("Provider observation did not advance past consent");
          Thread.sleep(25);
          databaseTime = billingFixtureDatabaseTime(hosting.dsl());
        }
        hosting.clock().advance(Duration.between(hosting.clock().instant(), databaseTime));
        var signedSuccess = hosting.syntheticSignedSuccessAt(databaseTime);
        String signedPayload = signedSuccess.payload();
        String signedHeader = signedSuccess.signature();
        long auditBefore =
            hosting
                .dsl()
                .fetchSingle("SELECT count(*) FROM account_audit_outbox")
                .get(0, Long.class);
        hosting
            .dsl()
            .execute(
                "CREATE FUNCTION reject_first_invoice_billing() RETURNS TRIGGER LANGUAGE plpgsql AS"
                    + " $$ BEGIN RAISE EXCEPTION 'controlled first-invoice billing rollback' USING"
                    + " ERRCODE='23514'; END; $$");
        hosting
            .dsl()
            .execute(
                "CREATE TRIGGER reject_first_invoice_billing BEFORE INSERT ON"
                    + " account_tenant_entitlement_outbox_events FOR EACH ROW EXECUTE FUNCTION"
                    + " reject_first_invoice_billing()");
        try {
          assertThatThrownBy(() -> payments.completeSigned(signedPayload, signedHeader))
              .hasStackTraceContaining("controlled first-invoice billing rollback");
          assertNoReceipt(hosting);
          assertThat(
                  hosting
                      .dsl()
                      .fetchSingle("SELECT count(*) FROM subscription_first_invoice_completions")
                      .get(0, Long.class))
              .isZero();
          assertThat(
                  hosting
                      .dsl()
                      .fetchSingle("SELECT count(*) FROM account_audit_outbox")
                      .get(0, Long.class))
              .isEqualTo(auditBefore);
          assertThat(
                  hosting
                      .dsl()
                      .fetchSingle("SELECT count(*) FROM stripe_event_inbox")
                      .get(0, Long.class))
              .isOne();
          assertThat(
                  hosting
                      .dsl()
                      .fetchSingle(
                          "SELECT count(*) FROM subscription_first_invoice_success_evidence")
                      .get(0, Long.class))
              .isOne();
        } finally {
          hosting
              .dsl()
              .execute(
                  "DROP TRIGGER reject_first_invoice_billing ON"
                      + " account_tenant_entitlement_outbox_events");
          hosting.dsl().execute("DROP FUNCTION reject_first_invoice_billing()");
        }
        var immutableIntake =
            hosting
                .dsl()
                .fetchSingle(
                    "SELECT provider_event_id, verified_payment_intent::text AS payment_evidence, payload_sha256, xmin::text AS retained_xmin FROM"
                        + " stripe_event_inbox");
        assertThat(immutableIntake.get("payment_evidence", String.class)).isNotBlank();
        var retryAt =
            hosting
                .dsl()
                .fetchSingle(
                    """
                    SELECT operation.retry_at
                    FROM subscription_lifecycle_operations operation
                    JOIN subscription_first_invoice_confirmations consent
                      ON (consent.lifecycle_request_id, consent.subscription_id) =
                         (operation.request_id, operation.subscription_id)
                    WHERE consent.request_id = ?
                    """,
                    confirmation)
                .get(0, OffsetDateTime.class)
                .toInstant();
        hosting.clock().advanceToAtLeast(retryAt);
        assertThat(payments.completeSigned(signedPayload, signedHeader).state())
            .isEqualTo("COMMITTED");
        assertThat(
                hosting
                    .dsl()
                    .fetchSingle(
                        "SELECT provider_event_id, verified_payment_intent::text AS payment_evidence, payload_sha256, xmin::text AS retained_xmin FROM"
                            + " stripe_event_inbox"))
            .isEqualTo(immutableIntake);
        assertThat(hosting.firstInvoiceConfirmations()).isEqualTo(1);
        var complete = https.request("GET", path, issued.compact(), null);
        assertThat(JSON.readTree(complete.body()).path("state").asText()).isEqualTo("COMMITTED");
        assertThat(complete.body()).doesNotContain("clientSecret", "secret_", PASSWORD);
        var atomic =
            hosting
                .dsl()
                .fetchSingle(
                    "SELECT c.committed_transaction_id AS completion_tx, r.committed_transaction_id"
                        + " AS receipt_tx FROM subscription_first_invoice_completions c JOIN"
                        + " subscription_lifecycle_receipts r ON"
                        + " r.request_id=c.lifecycle_request_id WHERE c.subscription_id=?",
                    hosting.creation().subscriptionId());
        assertThat(atomic.get("completion_tx", Long.class))
            .isEqualTo(atomic.get("receipt_tx", Long.class));
      }
    }
  }

  @Test
  void signedHttpsRedeliveryResumesTheRetainedLifecycleAfterBackoff() throws Exception {
    try (var owners =
        new AccountControlUiOriginalOrderFixture(
            postgres.getJdbcUrl(),
            postgres.getUsername(),
            postgres.getPassword(),
            redis.getHost(),
            redis.getMappedPort(6379),
            temporary)) {
      var issued = owners.issueCertifiedAccount(PASSWORD);
      var hosting =
          CanonicalHostingSubscriptionTestFixture.createAwaitingPayment(
              Objects.requireNonNull(issued.sources().manager.getDataSource()),
              issued.account(),
              temporary);
      var confirmation = hosting.awaitFirstInvoice().authorize(PASSWORD);
      var payments =
          new AccountHostingFirstInvoicePaymentService(
              issued.actors(),
              mock(AccountRecentReauthenticationService.class),
              hosting.firstInvoiceRepository(),
              new StripeEventInboxRepository(hosting.dsl()),
              hosting.firstInvoiceProvider(),
              hosting.webhookVerifier(),
              hosting.service(),
              issued.sources().manager);
      var signed = hosting.signedSuccess();
      UUID lifecycleRequestId = confirmation.lifecycleRequestId();
      var dsl = hosting.dsl();
      try (var https =
          new HttpsReceiver(temporary, new AccountHostingFirstInvoiceWebhookController(payments))) {
        var retry = https.deliverSignedEvent(signed.payload(), signed.signature());
        assertThat(retry.statusCode()).isEqualTo(503);
        assertThat(retry.headers().firstValue("cache-control")).contains("no-store");
        var pending = JSON.readTree(retry.body());
        assertThat(pending.path("state").asText()).isEqualTo("RECONCILING");
        assertThat(pending.path("requestId").asText())
            .isEqualTo(confirmation.requestId().toString());
        assertNoReceipt(hosting);
        assertThat(count(hosting, "SELECT count(*) FROM subscription_first_invoice_completions"))
            .isZero();

        var retainedEvent =
            dsl.fetchSingle(
                "SELECT provider_event_id, verified_payment_intent::text AS payment_evidence, payload_sha256, xmin::text AS retained_xmin"
                    + " FROM stripe_event_inbox");
        assertThat(retainedEvent.get("payment_evidence", String.class)).isNotBlank();
        var retainedEvidence =
            dsl.fetchSingle(
                "SELECT request_id, provider_event_id, event_payload_digest, xmin::text AS"
                    + " retained_xmin FROM subscription_first_invoice_success_evidence");
        assertThat(retainedEvidence.get("request_id", UUID.class))
            .isEqualTo(confirmation.requestId());
        assertThat(retainedEvidence.get("provider_event_id"))
            .isEqualTo(retainedEvent.get("provider_event_id"));
        assertThat(retainedEvidence.get("event_payload_digest"))
            .isEqualTo(retainedEvent.get("payload_sha256"));
        var operation =
            dsl.fetchSingle(
                "SELECT request_id, retry_at, attempt_count FROM subscription_lifecycle_operations "
                    + "WHERE request_id = ?",
                lifecycleRequestId);
        assertThat(operation.get("attempt_count", Integer.class)).isOne();
        var retryAt = operation.get("retry_at", OffsetDateTime.class).toInstant();
        assertThat(retryAt).isAfter(hosting.clock().instant());

        hosting.providerStatus("active");
        assertThat(https.deliverSignedEvent(signed.payload(), signed.signature()).statusCode())
            .isEqualTo(503);
        assertThat(
                dsl.fetchSingle(
                        "SELECT attempt_count FROM subscription_lifecycle_operations WHERE"
                            + " request_id = ?",
                        lifecycleRequestId)
                    .get(0, Integer.class))
            .isOne();
        assertNoReceipt(hosting);

        hosting.clock().advanceToAtLeast(retryAt);
        var completed = https.deliverSignedEvent(signed.payload(), signed.signature());
        assertThat(completed.statusCode()).isEqualTo(200);
        var completion = JSON.readTree(completed.body());
        assertThat(completion.path("state").asText()).isEqualTo("COMMITTED");
        assertThat(completion.path("requestId").asText())
            .isEqualTo(confirmation.requestId().toString());
        assertThat(hosting.service().readCurrent(hosting.tenantId()).receiptRequestId())
            .isEqualTo(lifecycleRequestId);
        assertThat(
                dsl.fetchSingle(
                        "SELECT attempt_count FROM subscription_lifecycle_operations WHERE"
                            + " request_id = ?",
                        lifecycleRequestId)
                    .get(0, Integer.class))
            .isEqualTo(2);
        assertThat(
                dsl.fetchSingle(
                    "SELECT provider_event_id, verified_payment_intent::text AS payment_evidence, payload_sha256, xmin::text AS"
                        + " retained_xmin FROM stripe_event_inbox"))
            .isEqualTo(retainedEvent);
        assertThat(
                dsl.fetchSingle(
                    "SELECT request_id, provider_event_id, event_payload_digest, xmin::text AS"
                        + " retained_xmin FROM subscription_first_invoice_success_evidence"))
            .isEqualTo(retainedEvidence);
        assertThat(hosting.firstInvoiceConfirmations()).isOne();
        assertThat(hosting.lastFirstInvoiceConfirmationIdempotencyKey())
            .isEqualTo(confirmation.providerIdempotencyId().toString());
      }
    }
  }

  @Test
  void delayedOriginalConfirmationLosesToExplicitPreRowRenewalWithoutConsumingItsProof()
      throws Exception {
    try (var abuse = new AccountCredentialAbuseCacheFixture(credentialCache);
        var owners =
            new AccountControlUiOriginalOrderFixture(
                postgres.getJdbcUrl(),
                postgres.getUsername(),
                postgres.getPassword(),
                redis.getHost(),
                redis.getMappedPort(6379),
                temporary,
                abuse.service())) {
      var issued = owners.issueCertifiedAccount(PASSWORD);
      var hosting =
          CanonicalHostingSubscriptionTestFixture.createAwaitingPayment(
              Objects.requireNonNull(issued.sources().manager.getDataSource()),
              issued.account(),
              temporary);
      var reauthentication =
          new AccountRecentReauthenticationService(
              issued.sources().primary,
              issued.sources().accounts,
              new AccountAuthorityGenerationRepository(hosting.dsl()),
              new AccountRecentReauthenticationRepository(hosting.dsl()),
              new AccountRecentReauthenticationPolicyRepository(hosting.dsl()),
              issued.sources().manager,
              hosting.clock(),
              new AccountControlUiResponseCryptography(
                  new AccountControlUiKeyring(temporary.resolve("custody")), hosting.clock()));
      var payments =
          new AccountHostingFirstInvoicePaymentService(
              issued.actors(),
              reauthentication,
              hosting.firstInvoiceRepository(),
              new StripeEventInboxRepository(hosting.dsl()),
              hosting.firstInvoiceProvider(),
              hosting.webhookVerifier(),
              hosting.service(),
              issued.sources().manager);
      var gate = new OwnerEntryGate("/first-invoice/confirm");
      var renewalGate = new OwnerEntryGate("/first-invoice/renew", 2, false);
      try (var https =
              new HttpsReceiver(
                  temporary,
                  new AccountHostingFirstInvoiceController(payments),
                  gate,
                  renewalGate);
          var requestExecutor = new TestRequestExecutor();
          var releaseConfirmationGate = gate;
          var releaseRenewalGate = renewalGate) {
        String path =
            "/billing/hosting/subscriptions/"
                + hosting.creation().subscriptionId()
                + "/first-invoice";
        JsonNode tuple = JSON.readTree(https.request("GET", path, issued.compact(), null).body());
        UUID originalRequestId = UUID.randomUUID();
        UUID openingProofRequestId = UUID.randomUUID();
        var openingRequest =
            billingReauthenticationRequest(
                tuple,
                openingProofRequestId,
                originalRequestId,
                originalRequestId,
                0L,
                "INITIAL_CONFIRMATION",
                issued.account().getEmail());
        hosting.dsl().execute("CREATE SEQUENCE fixture_fence_rollback_observed");
        hosting
            .dsl()
            .execute(
                """
                CREATE FUNCTION fixture_refuse_opening_fence() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  PERFORM nextval('fixture_fence_rollback_observed');
                  RAISE EXCEPTION 'controlled first-invoice fence rollback' USING ERRCODE = '23514';
                END;
                $$
                """);
        hosting
            .dsl()
            .execute(
                "CREATE TRIGGER fixture_refuse_opening_fence BEFORE INSERT"
                    + " ON subscription_first_invoice_operation_fences FOR EACH ROW"
                    + " EXECUTE FUNCTION fixture_refuse_opening_fence()");
        try {
          assertThat(
                  https
                      .request("POST", path + "/reauthenticate", issued.compact(), openingRequest)
                      .statusCode())
              .isGreaterThanOrEqualTo(400);
          assertThat(
                  hosting
                      .dsl()
                      .fetchSingle("SELECT is_called FROM fixture_fence_rollback_observed")
                      .get(0, Boolean.class))
              .isTrue();
          assertThat(
                  hosting
                      .dsl()
                      .fetchSingle(
                          "SELECT count(*) FROM account_recent_reauthentication_evidence WHERE"
                              + " request_id = ?",
                          openingProofRequestId)
                      .get(0, Long.class))
              .isZero();
          assertThat(
                  count(
                      hosting, "SELECT count(*) FROM subscription_first_invoice_operation_fences"))
              .isZero();
        } finally {
          hosting
              .dsl()
              .execute(
                  "DROP TRIGGER fixture_refuse_opening_fence ON"
                      + " subscription_first_invoice_operation_fences");
          hosting.dsl().execute("DROP FUNCTION fixture_refuse_opening_fence()");
          hosting.dsl().execute("DROP SEQUENCE fixture_fence_rollback_observed");
        }
        var openingProof =
            https.request("POST", path + "/reauthenticate", issued.compact(), openingRequest);
        assertThat(openingProof.statusCode()).isEqualTo(200);
        UUID openingEvidence =
            UUID.fromString(JSON.readTree(openingProof.body()).path("evidenceId").asText());
        Map<String, Object> originalConsent =
            Map.of(
                "requestId",
                originalRequestId,
                "expectedRowVersion",
                tuple.path("expectedRowVersion").asLong(),
                "reauthenticationEvidenceId",
                openingEvidence,
                "acceptedTupleDigest",
                tuple.path("tupleDigest").asText(),
                "acceptCharge",
                true);
        hosting.firstInvoiceConfirmationStatus("requires_action");
        var delayedOriginal =
            asyncRequest(
                https,
                "POST",
                path + "/confirm",
                issued.compact(),
                originalConsent,
                null,
                requestExecutor);
        assertThat(gate.arrived.await(30, TimeUnit.SECONDS)).isTrue();

        JsonNode whileDelayed =
            JSON.readTree(https.request("GET", path, issued.compact(), null).body());
        assertThat(whileDelayed.path("confirmationRequestId").isNull()).isTrue();
        assertThat(whileDelayed.path("authorizationVersion").isIntegralNumber()).isTrue();
        assertThat(whileDelayed.path("authorizationVersion").asLong()).isZero();
        UUID recoveredOriginalRequestId =
            UUID.fromString(whileDelayed.path("preRowOriginalRequestId").asText());
        assertThat(recoveredOriginalRequestId).isEqualTo(originalRequestId);
        assertThat(whileDelayed.has("reauthenticationEvidenceId")).isFalse();
        assertThat(whileDelayed.has("clientSecret")).isFalse();
        assertThat(count(hosting, "SELECT count(*) FROM subscription_first_invoice_confirmations"))
            .isZero();
        assertThat(count(hosting, "SELECT count(*) FROM subscription_first_invoice_authorizations"))
            .isZero();
        assertThat(consumptionCount(hosting, openingEvidence)).isZero();
        assertNoReceipt(hosting);

        UUID winningAuthorization = UUID.randomUUID();
        var winningProof =
            https.request(
                "POST",
                path + "/reauthenticate",
                issued.compact(),
                billingReauthenticationRequest(
                    tuple,
                    UUID.randomUUID(),
                    winningAuthorization,
                    recoveredOriginalRequestId,
                    0L,
                    "PRE_ROW_RENEWAL",
                    issued.account().getEmail()));
        assertThat(winningProof.statusCode()).isEqualTo(200);
        UUID winningEvidence =
            UUID.fromString(JSON.readTree(winningProof.body()).path("evidenceId").asText());
        UUID competingAuthorization = UUID.randomUUID();
        var competingProof =
            https.request(
                "POST",
                path + "/reauthenticate",
                issued.compact(),
                billingReauthenticationRequest(
                    tuple,
                    UUID.randomUUID(),
                    competingAuthorization,
                    originalRequestId,
                    0L,
                    "PRE_ROW_RENEWAL",
                    issued.account().getEmail()));
        assertThat(competingProof.statusCode()).isEqualTo(200);
        UUID competingEvidence =
            UUID.fromString(JSON.readTree(competingProof.body()).path("evidenceId").asText());
        Map<String, Object> renewal =
            Map.of(
                "requestId",
                recoveredOriginalRequestId,
                "authorizationRequestId",
                winningAuthorization,
                "expectedRowVersion",
                tuple.path("expectedRowVersion").asLong(),
                "expectedAuthorizationVersion",
                0L,
                "reauthenticationEvidenceId",
                winningEvidence,
                "acceptedTupleDigest",
                tuple.path("tupleDigest").asText(),
                "acceptCharge",
                true);
        var changedRenewal = new java.util.HashMap<>(renewal);
        changedRenewal.put("acceptedTupleDigest", "sha256:" + "c".repeat(64));
        assertThat(
                https
                    .request("POST", path + "/renew", issued.compact(), changedRenewal)
                    .statusCode())
            .isEqualTo(409);
        assertThat(consumptionCount(hosting, winningEvidence)).isZero();
        assertThat(consumptionCount(hosting, openingEvidence)).isZero();
        assertThat(count(hosting, "SELECT count(*) FROM subscription_first_invoice_confirmations"))
            .isZero();

        Map<String, Object> competingRenewal =
            Map.of(
                "requestId",
                originalRequestId,
                "authorizationRequestId",
                competingAuthorization,
                "expectedRowVersion",
                tuple.path("expectedRowVersion").asLong(),
                "expectedAuthorizationVersion",
                0L,
                "reauthenticationEvidenceId",
                competingEvidence,
                "acceptedTupleDigest",
                tuple.path("tupleDigest").asText(),
                "acceptCharge",
                true);
        var renewalStart = new CountDownLatch(1);
        renewalGate.arm();
        var firstRenewal =
            asyncRequest(
                https,
                "POST",
                path + "/renew",
                issued.compact(),
                renewal,
                renewalStart,
                requestExecutor);
        var secondRenewal =
            asyncRequest(
                https,
                "POST",
                path + "/renew",
                issued.compact(),
                competingRenewal,
                renewalStart,
                requestExecutor);
        renewalStart.countDown();
        assertThat(renewalGate.arrived.await(30, TimeUnit.SECONDS)).isTrue();
        releaseRenewalGate.releaseNow();
        var firstRenewalResponse = firstRenewal.get(60, TimeUnit.SECONDS);
        var secondRenewalResponse = secondRenewal.get(60, TimeUnit.SECONDS);
        boolean firstRenewalWon = firstRenewalResponse.statusCode() == 200;
        assertThat(firstRenewalResponse.statusCode()).isIn(200, 409);
        assertThat(secondRenewalResponse.statusCode()).isEqualTo(firstRenewalWon ? 409 : 200);
        var renewalWinner = firstRenewalWon ? firstRenewalResponse : secondRenewalResponse;
        Map<String, Object> winningRenewal = firstRenewalWon ? renewal : competingRenewal;
        Map<String, Object> losingRenewal = firstRenewalWon ? competingRenewal : renewal;
        UUID winnerAuthorizationId =
            firstRenewalWon ? winningAuthorization : competingAuthorization;
        UUID winnerEvidenceId = firstRenewalWon ? winningEvidence : competingEvidence;
        UUID losingEvidenceId = firstRenewalWon ? competingEvidence : winningEvidence;
        assertThat(renewalWinner.statusCode()).isEqualTo(200);
        JsonNode afterRenewal =
            JSON.readTree(https.request("GET", path, issued.compact(), null).body());
        assertThat(afterRenewal.path("confirmationRequestId").asText())
            .isEqualTo(recoveredOriginalRequestId.toString());
        assertThat(afterRenewal.path("preRowOriginalRequestId").isNull()).isTrue();
        assertThat(JSON.readTree(renewalWinner.body()).path("status").asText())
            .isEqualTo("requires_action");
        assertThat(JSON.readTree(renewalWinner.body()).path("clientSecret").asText())
            .isEqualTo(hosting.firstInvoice().paymentIntentId() + "_secret_testOnly");
        assertThat(hosting.firstInvoiceConfirmations()).isEqualTo(1);
        assertThat(count(hosting, "SELECT count(*) FROM subscription_first_invoice_authorizations"))
            .isOne();
        assertThat(count(hosting, "SELECT count(*) FROM subscription_first_invoice_command_claims"))
            .isOne();
        assertThat(
                hosting
                    .dsl()
                    .fetchSingle(
                        "SELECT request_id, authorization_request_id, reauthentication_evidence_id"
                            + " FROM subscription_first_invoice_authorizations")
                    .get("request_id", UUID.class))
            .isEqualTo(originalRequestId);
        assertThat(
                hosting
                    .dsl()
                    .fetchSingle(
                        "SELECT authorization_request_id FROM "
                            + "subscription_first_invoice_authorizations")
                    .get("authorization_request_id", UUID.class))
            .isEqualTo(winnerAuthorizationId);
        assertThat(
                hosting
                    .dsl()
                    .fetchSingle(
                        "SELECT reauthentication_evidence_id FROM "
                            + "subscription_first_invoice_authorizations")
                    .get("reauthentication_evidence_id", UUID.class))
            .isEqualTo(winnerEvidenceId);
        var evidenceBefore =
            hosting
                .dsl()
                .fetchSingle(
                    "SELECT encode(request_payload, 'hex') AS request_payload_hex, request_digest, "
                        + "billing_context_digest, xmin::text AS row_xmin "
                        + "FROM account_recent_reauthentication_evidence WHERE evidence_id = ?",
                    openingEvidence);
        var originalFence =
            hosting
                .dsl()
                .fetchSingle(
                    "SELECT request_id, reauthentication_evidence_id, binding_digest "
                        + "FROM subscription_first_invoice_operation_fences");
        assertThat(originalFence.get("request_id", UUID.class)).isEqualTo(originalRequestId);
        assertThat(originalFence.get("reauthentication_evidence_id", UUID.class))
            .isEqualTo(openingEvidence);
        assertThat(originalFence.get("binding_digest", String.class))
            .isEqualTo(evidenceBefore.get("billing_context_digest", String.class));
        assertThat(consumptionCount(hosting, winnerEvidenceId)).isOne();
        assertThat(consumptionCount(hosting, openingEvidence)).isZero();
        assertThat(hosting.firstInvoiceConfirmations()).isEqualTo(1);
        assertThat(
                hosting
                    .dsl()
                    .fetchSingle(
                        "SELECT provider_idempotency_id FROM"
                            + " subscription_first_invoice_confirmations WHERE request_id = ?",
                        originalRequestId)
                    .get("provider_idempotency_id", UUID.class)
                    .toString())
            .isEqualTo(hosting.lastFirstInvoiceConfirmationIdempotencyKey());

        assertThat(
                https
                    .request("POST", path + "/renew", issued.compact(), losingRenewal)
                    .statusCode())
            .isEqualTo(409);
        assertThat(consumptionCount(hosting, losingEvidenceId)).isZero();

        assertThat(
                https
                    .request("POST", path + "/renew", issued.compact(), winningRenewal)
                    .statusCode())
            .isEqualTo(200);
        assertThat(hosting.firstInvoiceConfirmations()).isEqualTo(1);
        assertThat(count(hosting, "SELECT count(*) FROM subscription_first_invoice_authorizations"))
            .isOne();

        releaseConfirmationGate.releaseNow();
        assertThat(delayedOriginal.get(60, TimeUnit.SECONDS).statusCode()).isEqualTo(409);
        assertThat(consumptionCount(hosting, openingEvidence)).isZero();
        assertThat(consumptionCount(hosting, winnerEvidenceId)).isOne();
        assertThat(
                hosting
                    .dsl()
                    .fetchSingle(
                        "SELECT encode(request_payload, 'hex') AS request_payload_hex,"
                            + " request_digest, billing_context_digest, xmin::text AS row_xmin FROM"
                            + " account_recent_reauthentication_evidence WHERE evidence_id = ?",
                        openingEvidence))
            .isEqualTo(evidenceBefore);
        JsonNode after = JSON.readTree(https.request("GET", path, issued.compact(), null).body());
        assertThat(after.path("confirmationRequestId").asText())
            .isEqualTo(originalRequestId.toString());
        assertThat(after.path("authorizationVersion").asLong()).isEqualTo(1L);
        assertThat(hosting.firstInvoiceConfirmations()).isEqualTo(1);
        var latestAuthorization =
            hosting
                .dsl()
                .fetchSingle(
                    "SELECT request_id, authorization_request_id, authorization_version "
                        + "FROM subscription_first_invoice_authorizations");
        assertThat(latestAuthorization.get("request_id", UUID.class)).isEqualTo(originalRequestId);
        assertThat(latestAuthorization.get("authorization_request_id", UUID.class))
            .isEqualTo(winnerAuthorizationId);
        assertThat(latestAuthorization.get("authorization_version", Long.class)).isEqualTo(1L);

        // The provider still requires action under the latest retained authorization. The next
        // fresh proof is bound to that current version, then allowed to expire before renewal.
        hosting
            .dsl()
            .transaction(configuration -> {
              var fixture = org.jooq.impl.DSL.using(configuration);
              fixture.execute(
                  "INSERT INTO account_billing_reauthentication_policy_values (policy_scope,"
                      + " policy_version, recent_age_seconds, max_clock_skew_seconds) VALUES"
                      + " ('DEPLOYMENT', 2, 4, 0)");
              fixture.execute(
                  "UPDATE account_billing_reauthentication_policy_current "
                      + "SET policy_version = 2 WHERE policy_scope = 'DEPLOYMENT'");
            });
        UUID expiredAuthorization = UUID.randomUUID();
        var expiredProof =
            https.request(
                "POST",
                path + "/reauthenticate",
                issued.compact(),
                billingReauthenticationRequest(
                    tuple,
                    UUID.randomUUID(),
                    expiredAuthorization,
                    originalRequestId,
                    1L,
                    "FOLLOWUP_RENEWAL",
                    issued.account().getEmail()));
        assertThat(expiredProof.statusCode()).isEqualTo(200);
        UUID expiredEvidence =
            UUID.fromString(JSON.readTree(expiredProof.body()).path("evidenceId").asText());
        var expiredEvidenceBefore =
            hosting
                .dsl()
                .fetchSingle(
                    "SELECT encode(request_payload, 'hex') AS request_payload_hex, request_digest, "
                        + "billing_context_digest, xmin::text AS row_xmin "
                        + "FROM account_recent_reauthentication_evidence WHERE evidence_id = ?",
                    expiredEvidence);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!Boolean.TRUE.equals(
            hosting
                .dsl()
                .fetchSingle(
                    "SELECT clock_timestamp() >= issued_at + recent_age_seconds * interval '1"
                        + " second' FROM account_recent_reauthentication_evidence WHERE evidence_id"
                        + " = ?",
                    expiredEvidence)
                .get(0, Boolean.class))) {
          if (System.nanoTime() >= deadline)
            throw new AssertionError("Billing proof did not expire");
          Thread.sleep(25);
        }
        Map<String, Object> expiredRenewal =
            Map.of(
                "requestId",
                originalRequestId,
                "authorizationRequestId",
                expiredAuthorization,
                "expectedRowVersion",
                tuple.path("expectedRowVersion").asLong(),
                "expectedAuthorizationVersion",
                1L,
                "reauthenticationEvidenceId",
                expiredEvidence,
                "acceptedTupleDigest",
                tuple.path("tupleDigest").asText(),
                "acceptCharge",
                true);
        assertThat(
                https
                    .request("POST", path + "/renew", issued.compact(), expiredRenewal)
                    .statusCode())
            .isEqualTo(409);
        assertThat(consumptionCount(hosting, expiredEvidence)).isZero();
        assertThat(count(hosting, "SELECT count(*) FROM subscription_first_invoice_authorizations"))
            .isOne();
        assertThat(
                hosting
                    .dsl()
                    .fetchSingle(
                        "SELECT encode(request_payload, 'hex') AS request_payload_hex,"
                            + " request_digest, billing_context_digest, xmin::text AS row_xmin FROM"
                            + " account_recent_reauthentication_evidence WHERE evidence_id = ?",
                        expiredEvidence))
            .isEqualTo(expiredEvidenceBefore);
        assertNoReceipt(hosting);
      }
      assertFreshProofRenewsSeparateInvoice(issued, reauthentication);
    }
  }

  private void assertFreshProofRenewsSeparateInvoice(
      AccountControlUiOriginalOrderFixture.IssuedAccount issued,
      AccountRecentReauthenticationService reauthentication)
      throws Exception {
    var control =
        CanonicalHostingSubscriptionTestFixture.createAwaitingPayment(
            Objects.requireNonNull(issued.sources().manager.getDataSource()),
            issued.account(),
            Files.createDirectory(temporary.resolve("fresh-renewal")));
    // The negative case used four seconds and proved expiry against the
    // database clock. The separate positive invoice gets a normal window.
    control
        .dsl()
        .transaction(configuration -> {
          var fixture = org.jooq.impl.DSL.using(configuration);
          fixture.execute(
              "INSERT INTO account_billing_reauthentication_policy_values (policy_scope,"
                  + " policy_version, recent_age_seconds, max_clock_skew_seconds) VALUES"
                  + " ('DEPLOYMENT', 3, 60, 0)");
          fixture.execute(
              "UPDATE account_billing_reauthentication_policy_current "
                  + "SET policy_version = 3 WHERE policy_scope = 'DEPLOYMENT'");
        });
    var payments =
        new AccountHostingFirstInvoicePaymentService(
            issued.actors(),
            reauthentication,
            control.firstInvoiceRepository(),
            new StripeEventInboxRepository(control.dsl()),
            control.firstInvoiceProvider(),
            control.webhookVerifier(),
            control.service(),
            issued.sources().manager);
    var subscription = control.creation().subscriptionId();
    var tuple = payments.describeOwner(issued.compact(), subscription);
    UUID original = UUID.randomUUID();
    UUID openingProof =
        reauthenticateInitialInvoice(
            payments, issued, tuple, UUID.randomUUID(), original, PASSWORD);
    control.firstInvoiceConfirmationStatus("requires_action");
    assertThat(
            payments
                .confirm(
                    issued.compact(),
                    subscription,
                    original,
                    tuple.expectedRowVersion(),
                    openingProof,
                    tuple.tupleDigest())
                .status())
        .isEqualTo("requires_action");

    var current = payments.describeOwner(issued.compact(), subscription);
    UUID authorization = UUID.randomUUID();
    UUID proof =
        payments.reauthenticate(
            issued.compact(),
            subscription,
            UUID.randomUUID(),
            authorization,
            original,
            current.expectedRowVersion(),
            current.authorizationVersion(),
            current.tupleDigest(),
            current.expiresAt(),
            AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose.FOLLOWUP_RENEWAL,
            issued.account().getEmail(),
            PASSWORD);
    var renewed =
        payments.renew(
            issued.compact(),
            subscription,
            original,
            authorization,
            current.expectedRowVersion(),
            current.authorizationVersion(),
            proof,
            current.tupleDigest());
    assertThat(renewed.status()).isEqualTo("requires_action");
    assertThat(renewed.clientSecret())
        .isEqualTo(control.firstInvoice().paymentIntentId() + "_secret_testOnly");
    assertThat(consumptionCount(control, proof)).isOne();
    assertThat(control.firstInvoiceConfirmations()).isEqualTo(1);
    assertThat(
            control
                .dsl()
                .fetchSingle(
                    "SELECT recent_age_seconds FROM account_recent_reauthentication_evidence"
                        + " WHERE evidence_id = ?",
                    proof)
                .get(0, Long.class))
        .isEqualTo(60L);
  }

  private static java.time.Instant billingFixtureDatabaseTime(org.jooq.DSLContext dsl) {
    return dsl.fetchSingle("SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant();
  }

  private static UUID reauthenticateInitialInvoice(
      AccountHostingFirstInvoicePaymentService payments,
      AccountControlUiOriginalOrderFixture.IssuedAccount issued,
      AccountHostingFirstInvoicePaymentService.OwnerView tuple,
      UUID reauthenticationRequestId,
      UUID authorizationRequestId,
      String secret) {
    return payments.reauthenticate(
        issued.compact(),
        tuple.subscriptionId(),
        reauthenticationRequestId,
        authorizationRequestId,
        authorizationRequestId,
        tuple.expectedRowVersion(),
        tuple.authorizationVersion(),
        tuple.tupleDigest(),
        tuple.expiresAt(),
        AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose.INITIAL_CONFIRMATION,
        issued.account().getEmail(),
        secret);
  }

  /** Runs the real service call on one controlled worker with a thread-local Argon2 pause. */
  private static UUID reauthenticateWithPausedFirstVerification(
      AccountHostingFirstInvoicePaymentService payments,
      AccountControlUiOriginalOrderFixture.IssuedAccount issued,
      AccountHostingFirstInvoicePaymentService.OwnerView tuple,
      UUID reauthenticationRequestId,
      UUID authorizationRequestId,
      String secret,
      CountDownLatch verificationPaused,
      CountDownLatch releaseVerification) {
    Argon2 delegate = Argon2Factory.create();
    Argon2 controlled = mock(Argon2.class);
    AtomicBoolean pauseFirstVerification = new AtomicBoolean(true);
    when(controlled.verify(anyString(), any(char[].class)))
        .thenAnswer(invocation -> {
          if (pauseFirstVerification.compareAndSet(true, false)) {
            verificationPaused.countDown();
            if (!releaseVerification.await(60, TimeUnit.SECONDS)) {
              throw new IllegalStateException(
                  "Paused Account Argon2 verification was not released");
            }
          }
          return delegate.verify(invocation.getArgument(0), invocation.<char[]>getArgument(1));
        });
    doAnswer(
            invocation -> {
              delegate.wipeArray(invocation.<char[]>getArgument(0));
              return null;
            })
        .when(controlled)
        .wipeArray(any(char[].class));
    try (MockedStatic<Argon2Factory> factory = mockStatic(Argon2Factory.class)) {
      factory.when(Argon2Factory::create).thenReturn(controlled);
      return reauthenticateInitialInvoice(
          payments, issued, tuple, reauthenticationRequestId, authorizationRequestId, secret);
    }
  }

  private static String otpRowImage(
      CanonicalHostingSubscriptionTestFixture.Fixture hosting, Long accountId) {
    Record row =
        hosting
            .dsl()
            .fetchOne(
                "SELECT to_jsonb(challenge)::text AS row_image, challenge.xmin::text AS row_xmin "
                    + "FROM account_email_login_challenge challenge WHERE account_id = ?",
                accountId);
    return row == null
        ? "<absent>"
        : row.get("row_image", String.class) + "\n" + row.get("row_xmin", String.class);
  }

  private static Map<String, String> firstInvoiceRowImages(
      CanonicalHostingSubscriptionTestFixture.Fixture hosting, UUID subscriptionId) {
    Map<String, String> images = new LinkedHashMap<>();
    for (String table :
        List.of(
            "subscription_first_invoices",
            "subscription_first_invoice_operation_fences",
            "subscription_first_invoice_confirmations",
            "subscription_first_invoice_authorizations",
            "subscription_first_invoice_dispatches",
            "subscription_first_invoice_command_claims")) {
      Record row =
          hosting
              .dsl()
              .fetchOne(
                  "SELECT to_jsonb(billing_row)::text AS row_image, billing_row.xmin::text AS"
                      + " row_xmin FROM "
                      + table
                      + " billing_row WHERE subscription_id = ?",
                  subscriptionId);
      images.put(
          table,
          row == null
              ? "<absent>"
              : row.get("row_image", String.class) + "\n" + row.get("row_xmin", String.class));
    }
    return Map.copyOf(images);
  }

  private static String throwableMessages(Throwable failure) {
    StringBuilder messages = new StringBuilder();
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current.getMessage() != null) messages.append(current.getMessage()).append('\n');
    }
    return messages.toString();
  }

  private static long consumptionCount(
      CanonicalHostingSubscriptionTestFixture.Fixture hosting, UUID evidenceId) {
    return hosting
        .dsl()
        .fetchSingle(
            "SELECT count(*) FROM account_recent_reauthentication_consumptions WHERE evidence_id ="
                + " ?",
            evidenceId)
        .get(0, Long.class);
  }

  private static long count(CanonicalHostingSubscriptionTestFixture.Fixture hosting, String sql) {
    return hosting.dsl().fetchSingle(sql).get(0, Long.class);
  }

  private static CompletableFuture<HttpResponse<String>> asyncRequest(
      HttpsReceiver https,
      String method,
      String path,
      String bearer,
      Object body,
      CountDownLatch start,
      TestRequestExecutor requestExecutor) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            if (start != null && !start.await(30, TimeUnit.SECONDS)) {
              throw new IllegalStateException("Concurrent HTTP request barrier did not release");
            }
            return https.request(method, path, bearer, body);
          } catch (Exception failure) {
            throw new java.util.concurrent.CompletionException(failure);
          }
        },
        requestExecutor.executor());
  }

  private static void assertNoReceipt(CanonicalHostingSubscriptionTestFixture.Fixture hosting) {
    assertThat(
            hosting
                .dsl()
                .fetchSingle("SELECT count(*) FROM subscription_lifecycle_receipts")
                .get(0, Long.class))
        .isZero();
    assertThat(hosting.intents().findCurrentByTenant(hosting.tenantId()).orElseThrow().status())
        .isEqualTo("provisioning");
  }

  private static Map<String, Object> billingReauthenticationRequest(
      JsonNode tuple,
      UUID requestId,
      UUID authorizationRequestId,
      UUID originalRequestId,
      long expectedAuthorizationVersion,
      String authorizationPurpose,
      String email) {
    return Map.of(
        "requestId",
        requestId,
        "confirmationRequestId",
        authorizationRequestId,
        "billingBinding",
        Map.of(
            "originalRequestId",
            originalRequestId,
            "expectedRowVersion",
            tuple.path("expectedRowVersion").asLong(),
            "expectedAuthorizationVersion",
            expectedAuthorizationVersion,
            "acceptedTupleDigest",
            tuple.path("tupleDigest").asText(),
            "invoiceExpiresAt",
            tuple.path("expiresAt").asText(),
            "authorizationPurpose",
            authorizationPurpose),
        "email",
        email,
        "secret",
        PASSWORD);
  }

  /** Explicit test-only mount for the deliberately unregistered production owner. */
  private static final class HttpsReceiver implements AutoCloseable {
    private final Tomcat tomcat;
    private final GenericWebApplicationContext web;
    private final HttpClient client;
    private final URI origin;

    private HttpsReceiver(Path directory, AccountHostingFirstInvoiceController controller)
        throws Exception {
      this(directory, controller, new OwnerEntryGate[0]);
    }

    private HttpsReceiver(
        Path directory, AccountHostingFirstInvoiceController controller, OwnerEntryGate... gates)
        throws Exception {
      this(directory, controller, null, gates);
    }

    private HttpsReceiver(Path directory, AccountHostingFirstInvoiceWebhookController webhook)
        throws Exception {
      this(directory, null, webhook);
    }

    private HttpsReceiver(
        Path directory,
        AccountHostingFirstInvoiceController controller,
        AccountHostingFirstInvoiceWebhookController webhook,
        OwnerEntryGate... gates)
        throws Exception {
      Path tls = Files.createDirectory(directory.resolve("https"));
      var pki =
          LoopbackMtlsTestPki.create(
              tls,
              "checkout-test-ca",
              new LoopbackMtlsTestPki.IdentitySpec(
                  "checkout", "spiffe://test-only/account-checkout", true));
      var identity = pki.identity("checkout");
      var material = pki.clientProperties(tls, identity);
      tomcat = new Tomcat();
      web = new GenericWebApplicationContext();
      try {
        tomcat.setBaseDir(Files.createDirectory(directory.resolve("tomcat")).toString());
        tomcat.setPort(0);
        var connector = tomcat.getConnector();
        connector.setScheme("https");
        connector.setSecure(true);
        connector.setProperty("address", "127.0.0.1");
        var protocol = (AbstractHttp11Protocol<?>) connector.getProtocolHandler();
        protocol.setSSLEnabled(true);
        var ssl = new SSLHostConfig();
        var certificate = new SSLHostConfigCertificate(ssl, SSLHostConfigCertificate.Type.RSA);
        certificate.setCertificateFile(material.getCertChain());
        certificate.setCertificateKeyFile(material.getPrivateKey());
        certificate.setCertificateChainFile(material.getCaCert());
        ssl.addCertificate(certificate);
        protocol.addSslHostConfig(ssl);
        var context =
            tomcat.addContext("", Files.createDirectory(directory.resolve("web-root")).toString());
        web.setServletContext(context.getServletContext());
        org.springframework.context.annotation.AnnotationConfigUtils
            .registerAnnotationConfigProcessors(web);
        if (controller != null) {
          web.registerBean(AccountHostingFirstInvoiceController.class, () -> controller);
        }
        if (webhook != null) {
          web.registerBean(AccountHostingFirstInvoiceWebhookController.class, () -> webhook);
        }
        web.registerBean(ExplicitOwnerMvc.class, () -> new ExplicitOwnerMvc(gates));
        web.refresh();
        Tomcat.addServlet(context, "checkout", new DispatcherServlet(web));
        context.addServletMappingDecoded("/", "checkout");
        tomcat.start();
        origin = URI.create("https://localhost:" + connector.getLocalPort());
        SSLContext trust = SSLContext.getInstance("TLS");
        trust.init(null, pki.trustManagerFactory().getTrustManagers(), null);
        client =
            HttpClient.newBuilder().sslContext(trust).connectTimeout(Duration.ofSeconds(3)).build();
      } catch (Exception | Error startupFailure) {
        try {
          closeServer();
        } catch (Exception | Error cleanupFailure) {
          startupFailure.addSuppressed(cleanupFailure);
        }
        throw startupFailure;
      }
    }

    private HttpResponse<String> request(String method, String path, String bearer, Object body)
        throws Exception {
      var request = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(90));
      if (bearer != null) request.header("Authorization", "Bearer " + bearer);
      if (body != null) request.header("Content-Type", "application/json");
      request.method(
          method,
          body == null
              ? HttpRequest.BodyPublishers.noBody()
              : HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> deliverSignedEvent(String payload, String signature)
        throws Exception {
      var request =
          HttpRequest.newBuilder(origin.resolve("/billing/hosting/webhook"))
              .timeout(Duration.ofSeconds(90))
              .header("Content-Type", "application/json")
              .header("Stripe-Signature", signature)
              .POST(HttpRequest.BodyPublishers.ofString(payload));
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Override
    public void close() throws Exception {
      try (AutoCloseable closeServer = this::closeServer) {
        client.close();
      }
    }

    private void closeServer() throws Exception {
      try (AutoCloseable closeContext = web::close;
          AutoCloseable destroyTomcat = tomcat::destroy) {
        tomcat.stop();
      }
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class ExplicitOwnerMvc extends WebMvcConfigurationSupport {
    private final OwnerEntryGate[] gates;

    ExplicitOwnerMvc(OwnerEntryGate... gates) {
      this.gates = gates;
    }

    @Override
    protected void addInterceptors(InterceptorRegistry registry) {
      if (gates.length == 0) return;
      registry.addInterceptor(
          new HandlerInterceptor() {
            @Override
            public boolean preHandle(
                jakarta.servlet.http.HttpServletRequest request,
                jakarta.servlet.http.HttpServletResponse response,
                Object handler)
                throws Exception {
              if ("POST".equals(request.getMethod())) {
                for (OwnerEntryGate gate : gates) {
                  if (gate.armed && request.getRequestURI().endsWith(gate.endpointSuffix)) {
                    gate.arrived.countDown();
                    if (!gate.release.await(60, TimeUnit.SECONDS)) {
                      throw new IllegalStateException("Test owner-entry gate did not release");
                    }
                    break;
                  }
                }
              }
              return true;
            }
          });
    }

    @Override
    protected RequestMappingHandlerMapping createRequestMappingHandlerMapping() {
      return new RequestMappingHandlerMapping() {
        @Override
        protected boolean isHandler(Class<?> beanType) {
          return beanType == AccountHostingFirstInvoiceController.class
              || beanType == AccountHostingFirstInvoiceWebhookController.class;
        }
      };
    }
  }

  private static final class OwnerEntryGate implements AutoCloseable {
    private final String endpointSuffix;
    private final CountDownLatch arrived;
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean armed;

    private OwnerEntryGate(String endpointSuffix) {
      this(endpointSuffix, 1, true);
    }

    private OwnerEntryGate(String endpointSuffix, int arrivals) {
      this(endpointSuffix, arrivals, true);
    }

    private OwnerEntryGate(String endpointSuffix, int arrivals, boolean armed) {
      this.endpointSuffix = endpointSuffix;
      this.arrived = new CountDownLatch(arrivals);
      this.armed = armed;
    }

    private void arm() {
      armed = true;
    }

    private void releaseNow() {
      release.countDown();
    }

    @Override
    public void close() {
      releaseNow();
    }
  }

  private static final class TestRequestExecutor implements AutoCloseable {
    private final ExecutorService executor = Executors.newFixedThreadPool(4);

    private ExecutorService executor() {
      return executor;
    }

    @Override
    public void close() {
      executor.shutdown();
      boolean interrupted = false;
      try {
        try {
          if (executor.awaitTermination(10, TimeUnit.SECONDS)) return;
        } catch (InterruptedException duringGracePeriod) {
          interrupted = true;
        }
        executor.shutdownNow();
        try {
          if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
            throw new AssertionError(
                "HTTPS request workers did not terminate after forced shutdown");
          }
        } catch (InterruptedException duringForcedShutdown) {
          interrupted = true;
          throw new AssertionError(
              "Interrupted while joining HTTPS request workers", duringForcedShutdown);
        }
      } finally {
        if (interrupted) Thread.currentThread().interrupt();
      }
    }
  }
}
