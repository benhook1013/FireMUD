package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

import integration.net.firedevops.firemud.accountservice.repository.CanonicalHostingSubscriptionTestFixture;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import net.firedevops.firemud.account.v1.AccountControlUiCredentialTransportClass;
import net.firedevops.firemud.account.v1.AuthLoginRequest;
import net.firedevops.firemud.accountservice.config.AccountCheckoutReceivingConfiguration;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.config.PaymentProperties;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountHostingPlanCatalog;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecyclePolicy;
import net.firedevops.firemud.accountservice.repository.AccountHostingSubscriptionLifecycleRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtJwksPublicationRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseCacheFixture;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.impl.AccountControlUiAuthenticationGrpcService;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.common.config.CommonSecurityServletAutoConfiguration;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.HttpAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.springcloudgateway.config.GatewayHeaderTrustProperties;
import net.firedevops.firemud.springcloudgateway.config.GatewayTcpProxyListenerProperties;
import net.firedevops.firemud.springcloudgateway.filter.HeaderTrustFilter;
import net.firedevops.firemud.springcloudgateway.filter.TcpProxyTrustPolicy;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.TestContainerImages;
import org.apache.catalina.startup.Tomcat;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.jooq.DSLContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.AnnotationConfigUtils;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Flux;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Registered Gateway HTTPS -> actual mTLS login -> registered Account HTTPS/owners -> physical
 * PostgreSQL/Coordination. Signer platform sources, custody, policy and SDK transport are
 * explicitly controlled upstream inputs. This supplies no live payment, privacy, PKI or deployment
 * qualification.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class AccountCheckoutRegisteredReceivingPostgresIntegrationTest {
  private static final String NAMESPACE = "firemud-prod";
  private static final String PASSWORD = "test-only-registered-checkout-password";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Network NETWORK = Network.newNetwork();

  @Container
  static final PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static final GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .withNetworkAliases("checkout-receiving-primary")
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
              "checkout-receiving-primary",
              "6379");

  @Container
  static final AccountCredentialAbuseCacheFixture.CacheContainer credentialCache =
      AccountCredentialAbuseCacheFixture.container();

  @TempDir Path temporary;

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void registeredChainAuthenticatesRealOwnerAndCommitsOnlyExactSignedProviderSuccess(
      boolean preRowRenewal) throws Exception {
    try (var upstream =
        new AccountControlUiOriginalOrderFixture(
            postgres.getJdbcUrl(),
            postgres.getUsername(),
            postgres.getPassword(),
            redis.getHost(),
            redis.getMappedPort(6379),
            temporary)) {
      var account = upstream.prepareReceivingAccount(PASSWORD);
      var otherAccount = upstream.prepareReceivingAccount(PASSWORD);
      var source = upstream.receivingSources();
      var hosting =
          CanonicalHostingSubscriptionTestFixture.createAwaitingPayment(
              Objects.requireNonNull(source.manager.getDataSource()),
              account,
              NAMESPACE,
              temporary);
      assertThat(
              source
                  .dsl
                  .fetchSingle(
                      "SELECT count(*) FROM account_control_ui_issuance_operations WHERE"
                          + " account_uuid = ?",
                      account.getAccountUuid())
                  .get(0, Long.class))
          .isZero();
      var cacheDecisions = new CopyOnWriteArrayList<AccountCredentialAbuseService.Outcome>();
      try (var abuse = new AccountCredentialAbuseCacheFixture(credentialCache);
          var receiving =
              new RegisteredChain(
                  temporary,
                  upstream,
                  hosting,
                  observeCacheDecisions(abuse.pinAndService(source.dsl), cacheDecisions))) {
        var login =
            Map.of(
                "requestId",
                UUID.randomUUID(),
                "callerContextId",
                UUID.randomUUID(),
                "email",
                account.getEmail(),
                "secret",
                PASSWORD);
        var denied = new HashMap<String, Object>(login);
        denied.put("requestId", UUID.randomUUID());
        // Keep this early wrong-credential observation out of the later account-candidate
        // throttle phase. The shared source bucket is still exercised by both phases.
        denied.put("email", otherAccount.getEmail());
        denied.put("secret", "wrong-secret");
        abuse.awaitAdmissionWindowHeadroom();
        assertThat(receiving.request("POST", "/api/account/auth/login", null, denied).statusCode())
            .isEqualTo(401);
        // Sample after the request: it may have completed in a different Redis window.
        awaitFreshAdmissionWindow(abuse);
        receiving.resetIngressObservations();
        var signedIn =
            receiving.request(
                "POST",
                "/api/account/auth/login",
                null,
                login,
                Map.of(
                    "Forwarded", "for=198.51.100.10;proto=https",
                    "X-Forwarded-For", "198.51.100.20, 198.51.100.30",
                    "X-Real-IP", "198.51.100.40",
                    "X-Client-IP", "198.51.100.50"));
        assertThat(signedIn.statusCode()).isEqualTo(200);
        var observedLogin = receiving.observedAuthLogin.get();
        assertThat(observedLogin).isNotNull();
        assertThat(observedLogin.getCanonicalClientAddressList()).containsExactly("127.0.0.1");
        assertThat(observedLogin.getTransportClassList())
            .containsExactly(
                AccountControlUiCredentialTransportClass
                    .ACCOUNT_CONTROL_UI_CREDENTIAL_TRANSPORT_CLASS_HTTP);
        assertThat(receiving.rateLimitKeys)
            .containsExactly(
                List.of(
                    "request_rate_limiter.{account-checkout-receiving.127.0.0.1}.tokens",
                    "request_rate_limiter.{account-checkout-receiving.127.0.0.1}.timestamp"));
        assertThat(observedLogin.getCanonicalClientAddressList())
            .doesNotContain("198.51.100.10", "198.51.100.20", "198.51.100.40", "198.51.100.50");
        assertThat(signedIn.headers().firstValue("cache-control")).contains("no-store");
        var data = JSON.readTree(signedIn.body()).path("data");
        assertThat(data.path("accountId").asText()).isEqualTo(account.getAccountUuid().toString());
        String bearer = data.path("authToken").asText();
        var loginReplay = receiving.request("POST", "/api/account/auth/login", null, login);
        assertThat(loginReplay.statusCode()).isEqualTo(200);
        assertThat(loginReplay.headers().firstValue("cache-control")).contains("no-store");
        assertThat(JSON.readTree(loginReplay.body()).path("data").path("authToken").asText())
            .isEqualTo(bearer);
        assertThat(
                source
                    .dsl
                    .fetchSingle(
                        "SELECT count(*) FROM account_tenant_membership WHERE account_id = ?",
                        account.getId())
                    .get(0, Long.class))
            .isZero();
        String path =
            "/api/account/billing/hosting/subscriptions/"
                + hosting.creation().subscriptionId()
                + "/first-invoice";
        assertThat(receiving.request("GET", path, null, null).statusCode()).isEqualTo(401);
        assertThat(receiving.request("GET", path, "forged.hmac.token", null).statusCode())
            .isEqualTo(401);
        var owner = receiving.request("GET", path, bearer, null);
        assertThat(owner.statusCode()).isEqualTo(200);
        JsonNode tuple = JSON.readTree(owner.body());
        assertThat(tuple.path("amount").asText()).isEqualTo("2400");
        assertThat(tuple.path("confirmationRequestId").isNull()).isTrue();
        assertThat(tuple.path("preRowOriginalRequestId").isNull()).isTrue();
        abuse.awaitAdmissionWindowHeadroom();
        var otherLoginRequest =
            Map.of(
                "requestId",
                UUID.randomUUID(),
                "callerContextId",
                UUID.randomUUID(),
                "email",
                otherAccount.getEmail(),
                "secret",
                PASSWORD);
        var otherLogin =
            receiving.request("POST", "/api/account/auth/login", null, otherLoginRequest);
        assertThat(otherLogin.statusCode()).isEqualTo(200);
        String otherBearer =
            JSON.readTree(otherLogin.body()).path("data").path("authToken").asText();
        var wrongOwner = receiving.request("GET", path, otherBearer, null);
        assertThat(wrongOwner.statusCode()).isEqualTo(409);
        assertThat(wrongOwner.body())
            .doesNotContain(tuple.path("invoiceId").asText(), "clientSecret", PASSWORD);

        // Prove one throttle phase in a single Redis window. A single observed rollover
        // can restart the fixture phase, never an unexplained unavailable response.
        denied.put("email", account.getEmail());
        HttpResponse<String> throttled = null;
        long window = abuse.awaitAdmissionWindowHeadroom();
        for (int phase = 0; phase < 2 && throttled == null; phase++) {
          long failurePhaseDeadline = System.nanoTime() + Duration.ofSeconds(50).toNanos();
          boolean rolledOver = false;
          // Admission precedes failure accounting: the first three requests fail credentials
          // and the following new request is throttled within the same Redis window.
          for (int attempt = 0; attempt < 4; attempt++) {
            if (abuse.admissionWindow() != window) {
              rolledOver = true;
              break;
            }
            assertThat(System.nanoTime()).isLessThan(failurePhaseDeadline);
            denied.put("requestId", UUID.randomUUID());
            cacheDecisions.clear();
            var response = receiving.request("POST", "/api/account/auth/login", null, denied);
            rolledOver = abuse.admissionWindow() != window;
            assertThat(System.nanoTime()).isLessThan(failurePhaseDeadline);
            if (rolledOver) {
              assertThat(response.statusCode()).isIn(401, 429, 503);
              if (response.statusCode() == 503) {
                assertThat(JSON.readTree(response.body()).path("status").asText())
                    .isEqualTo("AUTH_ABUSE_CONTROL_UNAVAILABLE");
              }
              break;
            }
            assertThat(response.statusCode()).isEqualTo(attempt < 3 ? 401 : 429);
            if (attempt == 3) {
              assertThat(cacheDecisions)
                  .containsExactly(AccountCredentialAbuseService.Outcome.RETRY_LATER);
              throttled = response;
            }
          }
          if (!rolledOver) break;
          if (phase == 0) {
            // The last request may already have charged the new window. Headroom alone
            // does not make it clean, so wait for a later one before repeating the counts.
            window = awaitFreshAdmissionWindow(abuse);
          }
        }
        assertThat(throttled)
            .as("Shared Cache throttles within the bounded retry phase")
            .isNotNull();
        assertThat(throttled.headers().firstValue("retry-after")).contains("1");
        assertThat(throttled.body()).contains("AUTH_RETRY_LATER");

        // Retain a fresh original just before the outage; checkout's original replay is above.
        // This other candidate did not participate in the throttle phase.
        abuse.awaitAdmissionWindowHeadroom();
        var outageOriginal = new HashMap<String, Object>(otherLoginRequest);
        outageOriginal.put("requestId", UUID.randomUUID());
        var outageLogin =
            receiving.request("POST", "/api/account/auth/login", null, outageOriginal);
        assertThat(outageLogin.statusCode()).isEqualTo(200);
        String outageBearer =
            JSON.readTree(outageLogin.body()).path("data").path("authToken").asText();
        abuse.makeApplicationUnavailable();
        var replay = receiving.request("POST", "/api/account/auth/login", null, outageOriginal);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(replay.body()).path("data").path("authToken").asText())
            .isEqualTo(outageBearer);
        assertThat(abuse.admissionWindow()).isPositive();
        var freshRequestId = UUID.randomUUID();
        var fresh = new HashMap<String, Object>(login);
        fresh.put("requestId", freshRequestId);
        var unavailable = receiving.request("POST", "/api/account/auth/login", null, fresh);
        assertThat(unavailable.statusCode()).isEqualTo(503);
        assertThat(unavailable.body()).contains("AUTH_ABUSE_CONTROL_UNAVAILABLE");
        assertThat(
                source
                    .dsl
                    .fetchSingle(
                        "SELECT count(*) FROM account_control_ui_issuance_operations WHERE"
                            + " request_id = ?",
                        freshRequestId)
                    .get(0, Long.class))
            .isZero();
        assertThat(receiving.request("GET", path, bearer, null).statusCode()).isEqualTo(200);

        assertThat(hosting.firstInvoiceConfirmations()).isZero();
        UUID confirmation = UUID.randomUUID();
        var proof =
            receiving.request(
                "POST",
                path + "/reauthenticate",
                bearer,
                billingReauthentication(
                    tuple, confirmation, confirmation, "INITIAL_CONFIRMATION", account.getEmail()));
        assertThat(proof.statusCode()).isEqualTo(200);
        var consent = new HashMap<String, Object>();
        consent.put("requestId", confirmation);
        consent.put("expectedRowVersion", tuple.path("expectedRowVersion").asLong());
        consent.put(
            "reauthenticationEvidenceId", JSON.readTree(proof.body()).path("evidenceId").asText());
        consent.put("acceptedTupleDigest", tuple.path("tupleDigest").asText());
        consent.put("acceptCharge", false);
        assertThat(receiving.request("POST", path + "/confirm", bearer, consent).statusCode())
            .isEqualTo(400);
        assertThat(hosting.firstInvoiceConfirmations()).isZero();
        consent.put("acceptCharge", true);
        String authorizationPath = path + "/confirm";
        Map<String, Object> authorization = consent;
        if (preRowRenewal) {
          var recoveredResponse = receiving.request("GET", path, bearer, null);
          assertThat(recoveredResponse.statusCode()).isEqualTo(200);
          JsonNode recovered = JSON.readTree(recoveredResponse.body());
          assertThat(recovered.path("confirmationRequestId").isNull()).isTrue();
          UUID recoveredOriginal =
              UUID.fromString(recovered.path("preRowOriginalRequestId").asText());
          assertThat(recoveredOriginal).isEqualTo(confirmation);
          UUID renewal = UUID.randomUUID();
          var renewalProof =
              receiving.request(
                  "POST",
                  path + "/reauthenticate",
                  bearer,
                  billingReauthentication(
                      tuple, recoveredOriginal, renewal, "PRE_ROW_RENEWAL", account.getEmail()));
          assertThat(renewalProof.statusCode()).isEqualTo(200);
          authorizationPath = path + "/renew";
          authorization = new HashMap<>(consent);
          authorization.put("requestId", recoveredOriginal);
          authorization.put("authorizationRequestId", renewal);
          authorization.put("expectedAuthorizationVersion", 0L);
          authorization.put(
              "reauthenticationEvidenceId",
              JSON.readTree(renewalProof.body()).path("evidenceId").asText());
        }
        hosting.firstInvoiceConfirmationStatus("requires_action");
        org.mockito.Mockito.clearInvocations(receiving.rateLimitRedis);
        receiving.rateLimitAllows = false;
        try {
          assertThat(
                  receiving.request("POST", authorizationPath, bearer, authorization).statusCode())
              .isEqualTo(429);
          var bucket = "request_rate_limiter.{account-checkout-receiving.127.0.0.1}.";
          org.mockito.Mockito.verify(receiving.rateLimitRedis)
              .execute(
                  org.mockito.ArgumentMatchers.same(receiving.rateLimitScript),
                  org.mockito.ArgumentMatchers.eq(List.of(bucket + "tokens", bucket + "timestamp")),
                  org.mockito.ArgumentMatchers.<String>anyList());
          assertThat(hosting.firstInvoiceConfirmations()).isZero();
          for (String table :
              List.of(
                  "subscription_first_invoice_confirmations",
                  "subscription_first_invoice_authorizations",
                  "subscription_first_invoice_command_claims")) {
            assertThat(hosting.dsl().fetchCount(org.jooq.impl.DSL.table(table))).isZero();
          }
        } finally {
          receiving.rateLimitAllows = true;
        }
        var handoff = receiving.request("POST", authorizationPath, bearer, authorization);
        var sameOwnerRetry = receiving.request("POST", authorizationPath, bearer, authorization);
        for (var response : List.of(handoff, sameOwnerRetry)) {
          assertThat(response.statusCode()).isEqualTo(200);
          assertThat(response.headers().firstValue("cache-control")).contains("no-store");
          var action = JSON.readTree(response.body());
          assertThat(action.path("status").asText()).isEqualTo("requires_action");
          assertThat(action.path("clientSecret").asText())
              .isEqualTo(tuple.path("paymentIntentId").asText() + "_secret_testOnly");
        }
        if (preRowRenewal) {
          assertThat(receiving.request("POST", path + "/confirm", bearer, consent).statusCode())
              .isEqualTo(409);
        }
        assertThat(hosting.firstInvoiceConfirmations()).isOne();
        assertThat(
                JSON.readTree(receiving.request("GET", path, bearer, null).body())
                    .path("state")
                    .asText())
            .isEqualTo("AWAITING_PAYMENT");
        hosting.firstInvoiceStatus("succeeded");
        hosting.providerStatus("active");
        assertThat(
                JSON.readTree(receiving.request("GET", path, bearer, null).body())
                    .path("state")
                    .asText())
            .isEqualTo("AWAITING_PAYMENT");
        assertThat(receiving.rawWebhook(hosting.signedSuccessPayload(), null).statusCode())
            .isEqualTo(400);
        var consentedAt =
            source
                .dsl
                .fetchSingle(
                    "SELECT consented_at FROM subscription_first_invoice_confirmations WHERE"
                        + " request_id = ?",
                    confirmation)
                .get(0, OffsetDateTime.class);
        // The provider-created second must be strictly later than the committed consent second.
        long providerSecondDeadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        Instant databaseTime;
        do {
          databaseTime =
              source
                  .dsl
                  .fetchSingle("SELECT clock_timestamp()")
                  .get(0, OffsetDateTime.class)
                  .toInstant();
          if (databaseTime.getEpochSecond() > consentedAt.toEpochSecond()) break;
          if (System.nanoTime() >= providerSecondDeadline)
            throw new AssertionError("Provider observation did not advance past consent");
          Thread.sleep(25);
        } while (true);
        hosting.clock().advanceToAtLeast(databaseTime);
        var checkout = hosting.awaitFirstInvoice();
        var unsignedBytes = checkout.syntheticSignedSuccessAt(databaseTime).payload();
        var success = checkout.signWebhookPayload(unsignedBytes + "\n");
        var successEvent = JSON.readTree(success.payload());
        assertThat(successEvent.path("created").asLong())
            .isGreaterThan(consentedAt.toEpochSecond());
        String eventId = successEvent.path("id").asText();
        String inboxSql = "SELECT 1 FROM stripe_event_inbox WHERE provider_event_id = ?";
        assertThat(receiving.rawWebhook(unsignedBytes, success.signature()).statusCode())
            .isEqualTo(400);
        assertThat(source.dsl.fetchOne(inboxSql, eventId)).isNull();

        // The signed intent alone must not replace independent paid invoice readback.
        hosting.firstInvoiceStatus("requires_action");
        var reconciling = receiving.rawWebhook(success.payload(), success.signature());
        assertThat(reconciling.statusCode()).isEqualTo(503);
        assertThat(source.dsl.fetchOne(inboxSql, eventId)).isNotNull();
        assertThat(
                source.dsl.fetchOne(
                    "SELECT 1 FROM subscription_first_invoice_completions WHERE subscription_id = ?",
                    hosting.creation().subscriptionId()))
            .isNull();
        assertThat(hosting.firstInvoiceConfirmations()).isOne();
        var retryAt =
            source
                .dsl
                .fetchSingle(
                    "SELECT operation.retry_at FROM subscription_lifecycle_operations operation"
                        + " JOIN subscription_first_invoice_confirmations confirmation"
                        + " ON operation.request_id = confirmation.lifecycle_request_id"
                        + " WHERE confirmation.request_id = ?",
                    confirmation)
                .get(0, OffsetDateTime.class)
                .toInstant();
        hosting.firstInvoiceStatus("succeeded");
        hosting.clock().advanceToAtLeast(retryAt);
        var completion = receiving.rawWebhook(success.payload(), success.signature());
        assertThat(completion.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(completion.body()))
            .isEqualTo(JSON.readTree("{\"state\":\"COMMITTED\"}"));
        assertThat(hosting.firstInvoiceConfirmations()).isOne();
        assertThat(
                JSON.readTree(receiving.request("GET", path, bearer, null).body())
                    .path("state")
                    .asText())
            .isEqualTo("COMMITTED");
        // Gateway intentionally returns only terminal state, never the internal request ID.
        String receiptSql =
            "SELECT request_id, xmin::text AS row_xmin FROM subscription_first_invoice_completions"
                + " WHERE subscription_id = ?";
        var exactCompletion =
            source.dsl.fetchSingle(receiptSql, hosting.creation().subscriptionId());
        assertThat(exactCompletion.get("request_id", UUID.class)).isEqualTo(confirmation);
        var replayCompletion = receiving.rawWebhook(success.payload(), success.signature());
        assertThat(replayCompletion.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(replayCompletion.body()))
            .isEqualTo(JSON.readTree("{\"state\":\"COMMITTED\"}"));
        assertThat(source.dsl.fetchSingle(receiptSql, hosting.creation().subscriptionId()))
            .isEqualTo(exactCompletion);
        assertThat(
                source
                    .dsl
                    .fetchSingle(
                        "SELECT count(*) FROM subscription_first_invoice_completions WHERE"
                            + " subscription_id = ?",
                        hosting.creation().subscriptionId())
                    .get(0, Long.class))
            .isOne();
        var admin =
            io.lettuce.core.RedisClient.create(
                io.lettuce.core.RedisURI.Builder.redis(redis.getHost(), redis.getMappedPort(6379))
                    .build());
        try (var connection = admin.connect(io.lettuce.core.codec.ByteArrayCodec.INSTANCE)) {
          String tokenHash =
              AccountControlUiIssuanceRepository.hash(
                  bearer.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
          assertThat(
                  connection
                      .sync()
                      .del(
                          ("session:auth:token:" + tokenHash)
                              .getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
              .isOne();
        } finally {
          admin.shutdown();
        }
        var revoked = receiving.request("GET", path, bearer, null);
        assertThat(revoked.statusCode()).isEqualTo(401);
        // The MVC interceptor gives an empty 401; the service fallback returns a typed error.
        assertThat(revoked.body()).isEmpty();
        assertThat(hosting.firstInvoiceConfirmations()).isOne();
        org.mockito.Mockito.verify(receiving.rateLimitRedis, org.mockito.Mockito.atLeastOnce())
            .execute(
                org.mockito.ArgumentMatchers.same(receiving.rateLimitScript),
                org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.eq(List.of("20", "40", "", "1")));
      }
    }
  }

  private static long awaitFreshAdmissionWindow(AccountCredentialAbuseCacheFixture abuse)
      throws InterruptedException {
    long completedWindow = abuse.admissionWindow();
    long stop = System.nanoTime() + Duration.ofSeconds(65).toNanos();
    while (abuse.admissionWindow() <= completedWindow) {
      assertThat(System.nanoTime()).isLessThan(stop);
      Thread.sleep(25);
    }
    return abuse.awaitAdmissionWindowHeadroom();
  }

  private static AccountCredentialAbuseService observeCacheDecisions(
      AccountCredentialAbuseService service,
      List<AccountCredentialAbuseService.Outcome> decisions) {
    var observed = org.mockito.Mockito.spy(service);
    org.mockito.Mockito.doAnswer(
            call -> {
              var result = (AccountCredentialAbuseService.Decision) call.callRealMethod();
              decisions.add(result.outcome());
              return result;
            })
        .when(observed)
        .admitPrepared(org.mockito.ArgumentMatchers.any());
    return observed;
  }

  private static Map<String, Object> billingReauthentication(
      JsonNode tuple, UUID original, UUID authorization, String purpose, String email) {
    return Map.of(
        "requestId", UUID.randomUUID(),
        "confirmationRequestId", authorization,
        "billingBinding",
            Map.of(
                "originalRequestId", original,
                "expectedRowVersion", tuple.path("expectedRowVersion").asLong(),
                "expectedAuthorizationVersion", tuple.path("authorizationVersion").asLong(),
                "acceptedTupleDigest", tuple.path("tupleDigest").asText(),
                "invoiceExpiresAt", tuple.path("expiresAt").asText(),
                "authorizationPurpose", purpose),
        "email", email,
        "secret", PASSWORD);
  }

  private static final class RegisteredChain implements AutoCloseable {
    private GenericWebApplicationContext account;
    private Tomcat tomcat;
    private Server grpc;
    private AnnotationConfigApplicationContext gateway;
    private DisposableServer gatewayHttps;
    private HttpClient browser;
    private URI origin;
    private ReactiveStringRedisTemplate rateLimitRedis;
    private volatile boolean rateLimitAllows = true;
    private RedisScript<List<Long>> rateLimitScript;
    private final AtomicReference<AuthLoginRequest> observedAuthLogin = new AtomicReference<>();
    private final List<List<String>> rateLimitKeys = new CopyOnWriteArrayList<>();

    RegisteredChain(
        Path directory,
        AccountControlUiOriginalOrderFixture upstream,
        CanonicalHostingSubscriptionTestFixture.Fixture hosting,
        AccountCredentialAbuseService credentialAbuse)
        throws Exception {
      var f = upstream.receivingSources();
      var signer = upstream.signerFixture;
      try {
        Path tls = Files.createDirectory(directory.resolve("registered-tls"));
        var pki =
            LoopbackMtlsTestPki.create(
                tls,
                "registered-checkout-ca",
                new LoopbackMtlsTestPki.IdentitySpec(
                    "account", "spiffe://firemud/ns/" + NAMESPACE + "/sa/account-service", true),
                new LoopbackMtlsTestPki.IdentitySpec(
                    "gateway-client",
                    "spiffe://firemud/ns/" + NAMESPACE + "/sa/spring-cloud-gateway",
                    false),
                new LoopbackMtlsTestPki.IdentitySpec(
                    "gateway-https",
                    "spiffe://firemud/ns/" + NAMESPACE + "/sa/spring-cloud-gateway",
                    true));
        var accountTls = pki.clientProperties(tls, pki.identity("account"));
        var gatewayTls = pki.clientProperties(tls, pki.identity("gateway-client"));
        var gatewayHttpsTls = pki.clientProperties(tls, pki.identity("gateway-https"));
        tomcat = new Tomcat();
        tomcat.setBaseDir(Files.createDirectory(directory.resolve("registered-tomcat")).toString());
        tomcat.setPort(0);
        var connector = tomcat.getConnector();
        connector.setScheme("https");
        connector.setSecure(true);
        connector.setProperty("address", "127.0.0.1");
        var protocol = (AbstractHttp11Protocol<?>) connector.getProtocolHandler();
        protocol.setSSLEnabled(true);
        var ssl = new SSLHostConfig();
        var certificate = new SSLHostConfigCertificate(ssl, SSLHostConfigCertificate.Type.RSA);
        certificate.setCertificateFile(accountTls.getCertChain());
        certificate.setCertificateKeyFile(accountTls.getPrivateKey());
        certificate.setCertificateChainFile(accountTls.getCaCert());
        ssl.addCertificate(certificate);
        protocol.addSslHostConfig(ssl);
        var servlet =
            tomcat.addContext(
                "", Files.createDirectory(directory.resolve("registered-web")).toString());
        account = new GenericWebApplicationContext();
        account.setServletContext(servlet.getServletContext());
        account.getEnvironment().setActiveProfiles("isolated-checkout-receiving");
        account
            .getEnvironment()
            .getPropertySources()
            .addFirst(
                new MapPropertySource(
                    "explicit-isolated-inputs",
                    Map.of(
                        "firemud.account.checkout-receiving.enabled",
                        "true",
                        "firemud.grpc.workload-namespace",
                        NAMESPACE,
                        "firemud.account.public-jwks.api-binding-path",
                        "/etc/firemud/account-jwt-api/binding.json",
                        "firemud.account.checkout-receiving.private-signer-root",
                        signer.privateRoot.toString(),
                        "firemud.account.checkout-receiving.public-signer-root",
                        signer.publicRoot.toString(),
                        "firemud.account.checkout-receiving.control-ui-keyring-root",
                        directory.resolve("custody").toString(),
                        "firemud.auth.http.enabled",
                        "true")));
        AnnotationConfigUtils.registerAnnotationConfigProcessors(account);
        account.registerBean(DSLContext.class, () -> f.dsl);
        account.registerBean(
            "transactionManager", PlatformTransactionManager.class, () -> f.manager);
        account.registerBean(AccountRepository.class, () -> f.accounts);
        var generations = new AccountAuthorityGenerationRepository(f.dsl);
        account.registerBean(AccountAuthorityGenerationRepository.class, () -> generations);
        account.registerBean(
            AccountAuthoritySourceEvidenceRepository.class,
            () ->
                new AccountAuthoritySourceEvidenceRepository(
                    f.dsl, generations, new AccountAuthorityOutboxRepository(f.dsl)));
        account.registerBean(
            AccountPlatformRestrictionOperationRepository.class, () -> f.restrictionOperations);
        account.registerBean(AccountServiceImpl.class, () -> f.primary);
        account.registerBean(AccountCredentialAbuseService.class, () -> credentialAbuse);
        account.registerBean(AccountJwtSignerDesiredStateRepository.class, () -> signer.desired);
        account.registerBean(AccountJwtJwksPublicationRepository.class, () -> signer.publication);
        account.registerBean(AccountJwtSignerMaterializerTrustBinding.class, () -> signer.trust);
        account.registerBean(
            AccountCheckoutReceivingConfiguration.COORDINATION_URI,
            io.lettuce.core.RedisURI.class,
            upstream::receivingCoordinationUri);
        account.registerBean(
            AccountCheckoutReceivingConfiguration.ACKNOWLEDGEMENTS,
            AccountCoordinationPinnedConnectionProvider.AcknowledgementRequirements.class,
            () ->
                new AccountCoordinationPinnedConnectionProvider.AcknowledgementRequirements(
                    1, 1, 5000));
        account.registerBean(
            AccountCheckoutReceivingConfiguration.STRIPE,
            com.stripe.StripeClient.class,
            hosting::receivingClient);
        account.registerBean(
            AccountHostingPlanCatalog.class, () -> new AccountHostingPlanCatalog(List.of()));
        account.registerBean(
            AccountHostingSubscriptionLifecycleRepository.ReconciliationLimits.class,
            () ->
                new AccountHostingSubscriptionLifecycleRepository.ReconciliationLimits(
                    4, 3, Duration.ofSeconds(10), Duration.ofSeconds(1), Duration.ofHours(1)));
        account.registerBean(
            AccountHostingSubscriptionLifecyclePolicy.class,
            () ->
                new AccountHostingSubscriptionLifecyclePolicy(
                    Duration.ofSeconds(15),
                    new AccountHostingSubscriptionLifecyclePolicy.RecoveryTiming(
                        Duration.ofSeconds(60), Duration.ofSeconds(120))));
        var paymentProperties = new PaymentProperties();
        paymentProperties.setHostingWebhookSecret(hosting.receivingWebhookSecret());
        account.registerBean(PaymentProperties.class, () -> paymentProperties);
        account.registerBean(
            "jwtUtil",
            JwtUtil.class,
            () -> new JwtUtil("test-only-legacy-secret-at-least-thirty-two-bytes", 300_000L));
        var http = new HttpAuthProperties();
        http.setEnabled(true);
        http.setIncludePathPatterns(java.util.List.of("/accounts/**"));
        account.registerBean(HttpAuthProperties.class, () -> http);
        account.registerBean(GrpcAuthProperties.class, GrpcAuthProperties::new);
        account.registerBean(ReceiverMvc.class);
        account.registerBean(AccountCheckoutReceivingConfiguration.class);
        // Only the external platform API/configmap inputs are controlled. Production source
        // factories,
        // trusted-source verification, signer receipts and all authentication/billing owners are
        // real.
        try (var api =
                mockConstruction(
                    AccountJwtJwksApiBinding.class,
                    (mock, ignored) ->
                        when(mock.current()).thenAnswer(call -> signer.api.current()));
            var client =
                mockConstruction(
                    AccountJwtJwksConfigMapClient.class,
                    (mock, ignored) -> {
                      when(mock.identity()).thenAnswer(call -> signer.client.identity());
                      when(mock.observe()).thenAnswer(call -> signer.client.observe());
                    })) {
          account.refresh();
        }
        assertThat(account.getBeansOfType(AccountJwtJwksTrustedSource.class)).hasSize(1);
        assertThat(
                account.getBean(
                    net.firedevops.firemud.common.security.HttpJwtAuthInterceptor.class))
            .isInstanceOf(
                net.firedevops.firemud.accountservice.security.AccountCheckoutHttpAuthInterceptor
                    .class);
        assertThat(
                account.getBean(
                    net.firedevops.firemud.accountservice.authordraft
                        .AccountControlUiAccountAuthority.class))
            .isNotInstanceOf(
                net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority.class);
        Tomcat.addServlet(servlet, "account", new DispatcherServlet(account));
        servlet.addServletMappingDecoded("/", "account");
        tomcat.start();
        var grpcTls =
            GrpcSslContexts.forServer(
                    Path.of(accountTls.getCertChain()).toFile(),
                    Path.of(accountTls.getPrivateKey()).toFile())
                .trustManager(Path.of(accountTls.getCaCert()).toFile())
                .clientAuth(ClientAuth.REQUIRE)
                .build();
        grpc =
            NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .sslContext(grpcTls)
                // The gateway channel pings every 30s without calls; the test idles across a
                // rate-limit window, so admit those pings instead of answering too_many_pings.
                .permitKeepAliveTime(30, TimeUnit.SECONDS)
                .permitKeepAliveWithoutCalls(true)
                .addService(
                    ServerInterceptors.intercept(
                        account.getBean(AccountControlUiAuthenticationGrpcService.class),
                        new GrpcPeerIdentityInterceptor(),
                        account.getBean(AuthTokenInterceptor.class),
                        new AuthLoginRequestCapture(observedAuthLogin)))
                .build()
                .start();
        gateway = new AnnotationConfigApplicationContext();
        gateway.getEnvironment().setActiveProfiles("isolated-checkout-receiving");
        gateway
            .getEnvironment()
            .getPropertySources()
            .addFirst(
                new MapPropertySource(
                    "isolated-gateway-inputs",
                    Map.of(
                        "firemud.account.checkout-receiving.enabled",
                        "true",
                        "firemud.account.checkout-receiving.workload-namespace",
                        NAMESPACE,
                        "firemud.account.checkout-receiving.account-https-base-url",
                        "https://localhost:" + connector.getLocalPort(),
                        "firemud.account.checkout-receiving.account-ca-cert-path",
                        accountTls.getCaCert())));
        var endpoints = new ServiceEndpointsProperties();
        endpoints.setAccountService("localhost:" + grpc.getPort());
        gateway.registerBean(ServiceEndpointsProperties.class, () -> endpoints);
        gateway.registerBean(CommonGrpcClientProperties.class, () -> gatewayTls);
        gateway.registerBean(GrpcChannelFactory.class, GrpcChannelFactory::new);
        var gatewayProperties = new org.springframework.cloud.gateway.config.GatewayProperties();
        var rateFilter = new org.springframework.cloud.gateway.filter.FilterDefinition();
        rateFilter.setName("RequestRateLimiter");
        rateFilter.setArgs(
            Map.of(
                "redis-rate-limiter.replenishRate",
                "20",
                "redis-rate-limiter.burstCapacity",
                "40"));
        gatewayProperties.setDefaultFilters(List.of(rateFilter));
        gateway.registerBean(
            org.springframework.cloud.gateway.config.GatewayProperties.class,
            () -> gatewayProperties);
        rateLimitScript = canonicalRateLimitScript();
        rateLimitRedis = org.mockito.Mockito.mock(ReactiveStringRedisTemplate.class);
        when(rateLimitRedis.execute(
                same(rateLimitScript), anyList(), eq(List.of("20", "40", "", "1"))))
            .thenAnswer(invocation -> {
              @SuppressWarnings("unchecked")
              List<String> keys = invocation.getArgument(1);
              rateLimitKeys.add(List.copyOf(keys));
              return Flux.just(rateLimitAllows ? List.of(1L, 39L) : List.of(0L, 0L));
            });
        gateway.registerBean(ReactiveStringRedisTemplate.class, () -> rateLimitRedis);
        gateway.registerBean(
            RedisRateLimiter.REDIS_SCRIPT_NAME, RedisScript.class, () -> rateLimitScript);
        var headerTrust = new GatewayHeaderTrustProperties();
        headerTrust.getForwardedClientIp().setTrustedProxyCidrs(List.of("127.0.0.1/32"));
        gateway.registerBean(
            HeaderTrustFilter.class,
            () ->
                new HeaderTrustFilter(
                    headerTrust,
                    new TcpProxyTrustPolicy(
                        new GatewayTcpProxyListenerProperties(),
                        headerTrust,
                        8080,
                        java.time.Clock.systemUTC(),
                        java.util.Set.of("test")),
                    gateway.getEnvironment()));
        gateway.register(
            GatewayWebFlux.class,
            net.firedevops.firemud.springcloudgateway.config.AccountCheckoutReceivingConfiguration
                .class);
        // This non-Boot fixture supplies the same script resource/name as
        // GatewayRedisAutoConfiguration.
        // Only Redis execution is stipulated; the real configured adapter and exact-path filter
        // run.
        gateway.refresh();
        assertThat(gateway.getBean(RedisRateLimiter.REDIS_SCRIPT_NAME)).isSameAs(rateLimitScript);
        var httpHandler =
            new ReactorHttpHandlerAdapter(
                WebHttpHandlerBuilder.applicationContext(gateway).build());
        var gatewayServerTls =
            io.netty.handler.ssl.SslContextBuilder.forServer(
                    Path.of(gatewayHttpsTls.getCertChain()).toFile(),
                    Path.of(gatewayHttpsTls.getPrivateKey()).toFile())
                .build();
        gatewayHttps =
            HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .secure(spec -> spec.sslContext(gatewayServerTls))
                .handle(httpHandler)
                .bindNow(Duration.ofSeconds(10));
        origin = URI.create("https://localhost:" + gatewayHttps.port());
        var trust = SSLContext.getInstance("TLS");
        trust.init(null, pki.trustManagerFactory().getTrustManagers(), null);
        browser =
            HttpClient.newBuilder().sslContext(trust).connectTimeout(Duration.ofSeconds(3)).build();
      } catch (Exception | Error failure) {
        try {
          close();
        } catch (Exception | Error cleanup) {
          if (cleanup != failure) failure.addSuppressed(cleanup);
        }
        throw failure;
      }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static RedisScript<List<Long>> canonicalRateLimitScript() {
      var script = new DefaultRedisScript<List<Long>>();
      script.setLocation(new ClassPathResource("META-INF/scripts/request_rate_limiter.lua"));
      script.setResultType((Class) List.class);
      return script;
    }

    HttpResponse<String> request(String method, String path, String bearer, Object body)
        throws Exception {
      return request(method, path, bearer, body, Map.of());
    }

    HttpResponse<String> request(
        String method, String path, String bearer, Object body, Map<String, String> headers)
        throws Exception {
      var request = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(20));
      if (bearer != null) request.header("Authorization", "Bearer " + bearer);
      if (body != null) request.header("Content-Type", "application/json");
      headers.forEach((name, value) -> request.header(name, value));
      request.method(
          method,
          body == null
              ? HttpRequest.BodyPublishers.noBody()
              : HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
      return browser.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    void resetIngressObservations() {
      observedAuthLogin.set(null);
      rateLimitKeys.clear();
    }

    HttpResponse<String> rawWebhook(String payload, String signature) throws Exception {
      var request =
          HttpRequest.newBuilder(origin.resolve("/api/account/billing/hosting/webhook"))
              .timeout(Duration.ofSeconds(20))
              .header("Content-Type", "application/json");
      if (signature != null) request.header("Stripe-Signature", signature);
      return browser.send(
          request.POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
          HttpResponse.BodyHandlers.ofString());
    }

    @Override
    public void close() throws Exception {
      // Keep the first teardown failure and close every resource in dependency order.
      var shutdownInterrupted = new AtomicBoolean();
      try (AutoCloseable closeAccount =
              () -> {
                if (account != null) account.close();
              };
          AutoCloseable destroyTomcat =
              () -> {
                if (tomcat != null) tomcat.destroy();
              };
          AutoCloseable stopTomcat =
              () -> {
                if (tomcat != null) tomcat.stop();
              };
          AutoCloseable stopGrpc =
              () -> {
                if (grpc != null) {
                  grpc.shutdownNow();
                  try {
                    if (!grpc.awaitTermination(5, TimeUnit.SECONDS)) {
                      throw new IllegalStateException(
                          "gRPC fixture did not stop within five seconds");
                    }
                  } catch (InterruptedException interrupted) {
                    shutdownInterrupted.set(true);
                    throw interrupted;
                  }
                }
              };
          AutoCloseable closeGateway =
              () -> {
                if (gateway != null) gateway.close();
              };
          AutoCloseable stopGatewayHttps =
              () -> {
                if (gatewayHttps != null) gatewayHttps.disposeNow();
              }) {
        if (browser != null) browser.close();
      } finally {
        if (shutdownInterrupted.get()) Thread.currentThread().interrupt();
      }
    }
  }

  private static final class AuthLoginRequestCapture implements ServerInterceptor {
    private final AtomicReference<AuthLoginRequest> observed;

    private AuthLoginRequestCapture(AtomicReference<AuthLoginRequest> observed) {
      this.observed = observed;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      ServerCall.Listener<ReqT> delegate = next.startCall(call, headers);
      return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(delegate) {
        @Override
        public void onMessage(ReqT message) {
          if (message instanceof AuthLoginRequest loginRequest) {
            observed.set(loginRequest);
          }
          super.onMessage(message);
        }
      };
    }
  }

  @Configuration(proxyBeanMethods = false)
  @EnableWebMvc
  @org.springframework.boot.autoconfigure.ImportAutoConfiguration(
      CommonSecurityServletAutoConfiguration.class)
  static class ReceiverMvc {}

  @Configuration(proxyBeanMethods = false)
  @EnableWebFlux
  static class GatewayWebFlux {}
}
