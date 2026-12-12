package net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.stripe.exception.SignatureVerificationException;
import com.stripe.net.Webhook;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier;
import net.firedevops.firemud.accountservice.client.StripeHostingWebhookVerifier.VerifiedEvent;
import net.firedevops.firemud.accountservice.client.StripeVerifiedPaymentIntent;
import net.firedevops.firemud.accountservice.service.StripeWebhookIntakeService;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Actual Stripe SDK signature verification and Account-owned PostgreSQL inbox proof. */
@Testcontainers(disabledWithoutDocker = true)
class StripeWebhookIntakePostgresIntegrationTest {
  private static final String SECRET = "whsec_local_test_secret";
  private static final Instant NOW = Instant.parse("2026-11-01T00:00:00Z");

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void validSdkSignedUnknownEventIsRetainedAsExactPendingEvidence() throws Exception {
    Context context = context();
    MutableClock clock = new MutableClock(NOW);
    StripeWebhookIntakeService service = service(context, clock, context.transactionManager());
    String payload = eventPayload("evt_unmapped_local", "future.unknown_event", "sub_unmapped");

    StripeEventInboxRecord receipt =
        service.accept(payload, signatureHeader(SECRET, payload, NOW.getEpochSecond()));

    assertThat(receipt.providerEventId()).isEqualTo("evt_unmapped_local");
    assertThat(receipt.successfulPaymentIntent()).isNull();
    assertThat(retainedRow(context, receipt.providerEventId()).get("raw_payload")).isNull();
    assertThat(receipt.payloadSha256()).isEqualTo(sha256(payload));
    assertThat(receipt.eventType()).isEqualTo("future.unknown_event");
    assertThat(receipt.eventCreatedAtEpochSeconds()).isEqualTo(NOW.getEpochSecond());
    assertThat(receipt.providerApiVersion()).isEqualTo("2025-02-24.acacia");
    assertThat(receipt.livemode()).isFalse();
    assertThat(receipt.receivedAt()).isEqualTo(NOW);
    assertThat(receipt.processingStatus()).isEqualTo(StripeEventInboxRecord.PENDING);
    assertThat(countRows(context)).isOne();
    assertThat(
            Objects.requireNonNull(
                    context
                        .setupDsl()
                        .fetchOne(
                            "SELECT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = 'stripe_event_inbox'::regclass "
                                + "AND contype = 'p')"),
                    "Expected primary-key metadata query row")
                .get(0, Boolean.class))
        .isTrue();
  }

  @Test
  void signedSuccessRetainsOnlySelectedFieldsAndOriginalDigest() throws Exception {
    Context context = context();
    var service = service(context, new MutableClock(NOW), context.transactionManager());
    String marker = "synthetic-unretained-checkout-value";
    String payload =
        eventPayload("evt_projected_local", "payment_intent.succeeded", "pi_exact")
            .replace(
                "\"id\":\"pi_exact\"",
                "\"id\":\"pi_exact\","
                    + "\"object\":\"payment_intent\",\"status\":\"succeeded\",\"livemode\":false,"
                    + "\"customer\":\"cus_exact\",\"payment_method\":\"pm_exact\",\"amount\":2400,"
                    + "\"amount_received\":2400,\"currency\":\"usd\",\"client_secret\":\""
                    + marker
                    + "\"");
    assertThat(payload).contains(marker);

    var receipt = service.accept(payload, signatureHeader(SECRET, payload, NOW.getEpochSecond()));

    assertThat(receipt.payloadSha256()).isEqualTo(sha256(payload));
    assertThat(receipt.successfulPaymentIntent().id()).isEqualTo("pi_exact");
    assertThat(receipt.successfulPaymentIntent().amountReceived()).isEqualTo(2400L);
    Record retained = retainedRow(context, receipt.providerEventId());
    assertThat(retained.get("raw_payload", byte[].class)).isNull();
    assertThat(retained.get("payment_evidence", String.class))
        .doesNotContain("client_secret", marker);
    assertThat(retained.get("payload_sha256", String.class)).isEqualTo(receipt.payloadSha256());
  }

  @Test
  void migrationKeepsTheRetainedOriginalAndReconstructsItsExactIntentLookup() throws Exception {
    Context context = context("1026");
    String eventId = "evt_retained_local";
    String payload =
        eventPayload(eventId, "payment_intent.succeeded", "pi_retained")
            .replace(
                "\"id\":\"pi_retained\"",
                "\"id\":\"pi_retained\",\"object\":\"payment_intent\",\"status\":\"succeeded\","
                    + "\"livemode\":false,\"customer\":\"cus_retained\",\"payment_method\":\"pm_retained\","
                    + "\"amount\":2400,\"amount_received\":2400,\"currency\":\"usd\"");
    String digest = sha256(payload);
    context
        .setupDsl()
        .execute(
            """
            INSERT INTO stripe_event_inbox (provider_event_id, raw_payload, payload_sha256, event_type,
                provider_created_at_epoch_seconds, provider_api_version, livemode, received_at)
            VALUES (?, ?, ?, 'payment_intent.succeeded', ?, '2025-02-24.acacia', false, ?::timestamptz)
            """,
            eventId,
            payload.getBytes(StandardCharsets.UTF_8),
            digest,
            NOW.getEpochSecond(),
            java.time.OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC));
    String schema = context.setupDsl().fetchSingle("SELECT current_schema()").get(0, String.class);

    migrate(context.dataSource(), schema, "1043");

    var service = service(context, new MutableClock(NOW), context.transactionManager());
    var replay = service.accept(payload, signatureHeader(SECRET, payload, NOW.getEpochSecond()));
    assertThat(replay.payloadSha256()).isEqualTo(digest);
    assertThat(replay.successfulPaymentIntent())
        .isEqualTo(
            new StripeVerifiedPaymentIntent(
                "pi_retained",
                "payment_intent",
                "succeeded",
                false,
                "cus_retained",
                "pm_retained",
                2400L,
                2400L,
                "usd"));
    assertThat(retainedRow(context, eventId).get("raw_payload", byte[].class))
        .containsExactly(payload.getBytes(StandardCharsets.UTF_8));
    assertThat(
            context
                .setupDsl()
                .fetchSingle(
                    "SELECT payment_intent_id FROM stripe_first_invoice_success_lookup WHERE provider_event_id = ?",
                    eventId)
                .get(0, String.class))
        .isEqualTo("pi_retained");
    assertThat(countRows(context)).isOne();
  }

  @Test
  void exactDuplicateReturnsTheOriginalReceiptTimestamp() throws Exception {
    Context context = context();
    MutableClock clock = new MutableClock(NOW);
    StripeWebhookIntakeService service = service(context, clock, context.transactionManager());
    String payload = eventPayload("evt_duplicate_local", "unrecognized.event", "cus_unknown");
    String signature = signatureHeader(SECRET, payload, NOW.getEpochSecond());

    StripeEventInboxRecord first = service.accept(payload, signature);
    clock.set(NOW.plusSeconds(17));
    StripeEventInboxRecord retry = service.accept(payload, signature);

    assertThat(retry).isEqualTo(first);
    assertThat(retry.receivedAt()).isEqualTo(NOW);
    assertThat(countRows(context)).isOne();
  }

  @Test
  void changedPendingWebhooksAndSignatureTimestampReturnOriginalReceipt() throws Exception {
    Context context = context();
    MutableClock clock = new MutableClock(NOW);
    StripeWebhookIntakeService service = service(context, clock, context.transactionManager());
    String originalPayload =
        eventPayload("evt_delivery_metadata_local", "unrecognized.event", "cus_unknown", 1);
    StripeEventInboxRecord original =
        service.accept(
            originalPayload, signatureHeader(SECRET, originalPayload, NOW.getEpochSecond()));

    clock.set(NOW.plusSeconds(17));
    String retryPayload =
        eventPayload("evt_delivery_metadata_local", "unrecognized.event", "cus_unknown", 0);
    StripeEventInboxRecord retry =
        service.accept(
            retryPayload,
            signatureHeader(SECRET, retryPayload, NOW.plusSeconds(17).getEpochSecond()));

    assertThat(retry).isEqualTo(original);
    assertThat(retry.payloadSha256()).isEqualTo(sha256(originalPayload));
    assertThat(retry.receivedAt()).isEqualTo(NOW);
    assertThat(retry.processingStatus()).isEqualTo(StripeEventInboxRecord.PENDING);
    assertThat(countRows(context)).isOne();
  }

  @Test
  void differentJsonFormattingWithSameStableEventIdentityReturnsOriginalReceipt() throws Exception {
    Context context = context();
    MutableClock clock = new MutableClock(NOW);
    StripeWebhookIntakeService service = service(context, clock, context.transactionManager());
    String originalPayload =
        eventPayload("evt_format_variant_local", "unrecognized.event", "cus_unknown", 0);
    StripeEventInboxRecord original =
        service.accept(
            originalPayload, signatureHeader(SECRET, originalPayload, NOW.getEpochSecond()));
    clock.set(NOW.plusSeconds(1));
    String reformattedPayload =
        reorderedEventPayload("evt_format_variant_local", "unrecognized.event", "cus_unknown");

    StripeEventInboxRecord retry =
        service.accept(
            reformattedPayload,
            signatureHeader(SECRET, reformattedPayload, NOW.plusSeconds(1).getEpochSecond()));

    assertThat(reformattedPayload).isNotEqualTo(originalPayload);
    assertThat(retry).isEqualTo(original);
    assertThat(retry.payloadSha256()).isEqualTo(sha256(originalPayload));
    assertThat(countRows(context)).isOne();
  }

  @Test
  void changedPayloadWithSameProviderEventIdConflictsWithoutReplacingEvidence() throws Exception {
    Context context = context();
    MutableClock clock = new MutableClock(NOW);
    StripeWebhookIntakeService service = service(context, clock, context.transactionManager());
    String originalPayload = eventPayload("evt_reused_local", "unrecognized.first", "sub_original");
    StripeEventInboxRecord original =
        service.accept(
            originalPayload, signatureHeader(SECRET, originalPayload, NOW.getEpochSecond()));
    String changedPayload = eventPayload("evt_reused_local", "unrecognized.changed", "sub_changed");
    clock.set(NOW.plusSeconds(1));

    StripeEventInboxConflictException conflict =
        assertThrows(
            StripeEventInboxConflictException.class,
            () ->
                service.accept(
                    changedPayload, signatureHeader(SECRET, changedPayload, NOW.getEpochSecond())));
    assertThat(conflict.providerEventId()).isEqualTo("evt_reused_local");

    Record retained = retainedRow(context, "evt_reused_local");
    assertThat(retained.get("raw_payload", byte[].class)).isNull();
    assertThat(retained.get("payload_sha256", String.class)).isEqualTo(original.payloadSha256());
    assertThat(retained.get("event_type", String.class)).isEqualTo(original.eventType());
    assertThat(retained.get("received_at", java.time.OffsetDateTime.class).toInstant())
        .isEqualTo(original.receivedAt());
    assertThat(countRows(context)).isOne();
  }

  @Test
  void changedApiVersionWithSameProviderEventIdConflictsWithoutReplacingEvidence()
      throws Exception {
    Context context = context();
    MutableClock clock = new MutableClock(NOW);
    StripeWebhookIntakeService service = service(context, clock, context.transactionManager());
    String originalPayload =
        eventPayload("evt_api_version_conflict_local", "unrecognized.event", "sub_original", 0);
    StripeEventInboxRecord original =
        service.accept(
            originalPayload, signatureHeader(SECRET, originalPayload, NOW.getEpochSecond()));
    String changedPayload =
        eventPayload(
            "evt_api_version_conflict_local",
            "unrecognized.event",
            "sub_original",
            "2025-03-31.basil",
            0);
    clock.set(NOW.plusSeconds(1));

    StripeEventInboxConflictException conflict =
        assertThrows(
            StripeEventInboxConflictException.class,
            () ->
                service.accept(
                    changedPayload,
                    signatureHeader(SECRET, changedPayload, NOW.plusSeconds(1).getEpochSecond())));

    assertThat(conflict.providerEventId()).isEqualTo("evt_api_version_conflict_local");
    Record retained = retainedRow(context, "evt_api_version_conflict_local");
    assertThat(retained.get("raw_payload", byte[].class)).isNull();
    assertThat(retained.get("payload_sha256", String.class)).isEqualTo(original.payloadSha256());
    assertThat(retained.get("received_at", java.time.OffsetDateTime.class).toInstant())
        .isEqualTo(original.receivedAt());
    assertThat(countRows(context)).isOne();
  }

  @Test
  void concurrentExactRetriesConvergeOnOneDatabaseUniqueReceipt() throws Exception {
    Context context = context();
    MutableClock clock = new MutableClock(NOW);
    StripeWebhookIntakeService service = service(context, clock, context.transactionManager());
    String payload = eventPayload("evt_concurrent_local", "other.unknown", "cus_unmapped");
    String signature = signatureHeader(SECRET, payload, NOW.getEpochSecond());
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<StripeEventInboxRecord> left =
          executor.submit(() -> acceptAfterBarrier(service, payload, signature, ready, start));
      Future<StripeEventInboxRecord> right =
          executor.submit(() -> acceptAfterBarrier(service, payload, signature, ready, start));
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      start.countDown();

      StripeEventInboxRecord first = result(left);
      StripeEventInboxRecord second = result(right);
      assertThat(second).isEqualTo(first);
      assertThat(countRows(context)).isOne();
    } finally {
      start.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void concurrentDeliverySerializationVariantsConvergeOnOneImmutableReceipt() throws Exception {
    Context context = context();
    MutableClock clock = new MutableClock(NOW);
    StripeWebhookIntakeService service = service(context, clock, context.transactionManager());
    String firstPayload =
        eventPayload("evt_concurrent_variant_local", "other.unknown", "cus_unmapped", 1);
    String secondPayload =
        eventPayload("evt_concurrent_variant_local", "other.unknown", "cus_unmapped", 0);
    String firstSignature = signatureHeader(SECRET, firstPayload, NOW.getEpochSecond());
    String secondSignature =
        signatureHeader(SECRET, secondPayload, NOW.plusSeconds(1).getEpochSecond());
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<StripeEventInboxRecord> left =
          executor.submit(
              () -> acceptAfterBarrier(service, firstPayload, firstSignature, ready, start));
      Future<StripeEventInboxRecord> right =
          executor.submit(
              () -> acceptAfterBarrier(service, secondPayload, secondSignature, ready, start));
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      start.countDown();

      StripeEventInboxRecord leftReceipt = result(left);
      StripeEventInboxRecord rightReceipt = result(right);
      assertThat(rightReceipt).isEqualTo(leftReceipt);
      assertThat(leftReceipt.payloadSha256()).isIn(sha256(firstPayload), sha256(secondPayload));
      assertThat(leftReceipt.receivedAt()).isEqualTo(NOW);
      assertThat(leftReceipt.processingStatus()).isEqualTo(StripeEventInboxRecord.PENDING);
      Record retained = retainedRow(context, "evt_concurrent_variant_local");
      assertThat(retained.get("raw_payload", byte[].class)).isNull();
      assertThat(retained.get("payload_sha256", String.class))
          .isEqualTo(leftReceipt.payloadSha256());
      assertThat(countRows(context)).isOne();
    } finally {
      start.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void invalidSignatureStartsNoAccountTransactionAndWritesNoSql() throws Exception {
    Context context = context();
    CountingTransactionManager transactions = new CountingTransactionManager(context.dataSource());
    StripeWebhookIntakeService service = service(context, new MutableClock(NOW), transactions);
    String payload = eventPayload("evt_invalid_signature_local", "unknown.event", "sub_unknown");

    assertThatThrownBy(() -> service.accept(payload, "t=" + NOW.getEpochSecond() + ",v1=invalid"))
        .isInstanceOf(SignatureVerificationException.class);

    assertThat(transactions.requestCount()).isZero();
    assertThat(countRows(context)).isZero();
  }

  @Test
  void ambientTransactionIsRejectedBeforeVerificationOrInboxStorage() throws Exception {
    Context context = context();
    CountingTransactionManager serviceTransactions =
        new CountingTransactionManager(context.dataSource());
    StripeWebhookIntakeService service =
        service(context, new MutableClock(NOW), serviceTransactions);
    String payload = eventPayload("evt_ambient_local", "unknown.event", "sub_unknown");
    TransactionTemplate ambient = new TransactionTemplate(context.transactionManager());

    ambient.executeWithoutResult(status ->
        assertThatThrownBy(() -> service.accept(payload, "invalid-signature"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("ambient transaction or synchronization"));

    assertThat(serviceTransactions.requestCount()).isZero();
    assertThat(countRows(context)).isZero();
  }

  @Test
  void ownerTransactionRollbackRemovesInsertAndSqlPreventsMutationDeleteAndTruncate()
      throws Exception {
    Context context = context();
    MutableClock clock = new MutableClock(NOW);
    StripeHostingWebhookVerifier verifier = new StripeHostingWebhookVerifier(SECRET, clock);
    StripeEventInboxRepository repository = new StripeEventInboxRepository(context.dsl());
    String payload = eventPayload("evt_immutable_local", "unknown.event", "provider_unknown");
    VerifiedEvent verified =
        verifier.verify(payload, signatureHeader(SECRET, payload, NOW.getEpochSecond()));

    context
        .transaction()
        .executeWithoutResult(status -> {
          repository.retainOrReplay(verified);
          status.setRollbackOnly();
        });
    assertThat(countRows(context)).isZero();

    StripeWebhookIntakeService service =
        new StripeWebhookIntakeService(verifier, repository, context.transactionManager());
    StripeEventInboxRecord committed =
        service.accept(payload, signatureHeader(SECRET, payload, NOW.getEpochSecond()));
    assertThat(committed.payloadSha256()).isEqualTo(sha256(payload));
    assertThat(committed.processingStatus()).isEqualTo(StripeEventInboxRecord.PENDING);

    assertAppendOnlyRejected(() ->
        context
            .setupDsl()
            .execute(
                "UPDATE stripe_event_inbox SET event_type = 'changed' "
                    + "WHERE provider_event_id = ?",
                committed.providerEventId()));
    assertAppendOnlyRejected(() ->
        context
            .setupDsl()
            .execute(
                "DELETE FROM stripe_event_inbox WHERE provider_event_id = ?",
                committed.providerEventId()));
    for (String table :
        java.util.List.of("stripe_event_inbox", "stripe_first_invoice_success_lookup")) {
      assertThatThrownBy(() -> context.setupDsl().execute("TRUNCATE " + table + " CASCADE"))
          .satisfies(failure ->
              assertThat((Throwable) findSqlException(failure))
                  .isInstanceOfSatisfying(
                      org.postgresql.util.PSQLException.class,
                      refusal -> {
                        assertThat(refusal.getSQLState()).isEqualTo("23514");
                        assertThat(refusal.getMessage())
                            .contains("Stripe event inbox evidence is append-only");
                        assertThat(
                                Objects.requireNonNull(refusal.getServerErrorMessage()).getTable())
                            .isEqualTo(table);
                      }));
    }

    assertThat(service.accept(payload, signatureHeader(SECRET, payload, NOW.getEpochSecond())))
        .isEqualTo(committed);
    assertThat(countRows(context)).isOne();
  }

  private static StripeWebhookIntakeService service(
      Context context, Clock clock, PlatformTransactionManager transactions) {
    return new StripeWebhookIntakeService(
        new StripeHostingWebhookVerifier(SECRET, clock),
        new StripeEventInboxRepository(context.dsl()),
        transactions);
  }

  private static StripeEventInboxRecord acceptAfterBarrier(
      StripeWebhookIntakeService service,
      String payload,
      String signature,
      CountDownLatch ready,
      CountDownLatch start)
      throws SignatureVerificationException {
    ready.countDown();
    await(start);
    return service.accept(payload, signature);
  }

  private static StripeEventInboxRecord result(Future<StripeEventInboxRecord> future)
      throws Exception {
    try {
      return future.get(15, TimeUnit.SECONDS);
    } catch (ExecutionException failure) {
      throw new AssertionError("Concurrent Stripe inbox worker failed", failure.getCause());
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Concurrent Stripe inbox proof was not released");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Concurrent Stripe inbox proof was interrupted", interrupted);
    }
  }

  private static Record retainedRow(Context context, String providerEventId) {
    Record row =
        context
            .setupDsl()
            .fetchOne(
                "SELECT raw_payload, verified_payment_intent::text AS payment_evidence, "
                    + "payload_sha256, event_type, received_at "
                    + "FROM stripe_event_inbox WHERE provider_event_id = ?",
                providerEventId);
    if (row == null) {
      throw new AssertionError("Expected retained Stripe event inbox row");
    }
    return row;
  }

  private static long countRows(Context context) {
    Long count =
        Objects.requireNonNull(
                context.setupDsl().fetchOne("SELECT count(*) FROM stripe_event_inbox"),
                "Expected inbox count query row")
            .get(0, Long.class);
    if (count == null) {
      throw new AssertionError("Stripe inbox row count query returned no value");
    }
    return count;
  }

  private static void assertAppendOnlyRejected(
      org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
    assertThatThrownBy(action)
        .satisfies(failure -> {
          java.sql.SQLException sqlFailure = findSqlException(failure);
          assertThat(sqlFailure.getSQLState()).isEqualTo("23514");
          assertThat(sqlFailure.getMessage())
              .contains("Stripe event inbox evidence is append-only");
        });
  }

  private static java.sql.SQLException findSqlException(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof java.sql.SQLException sqlFailure) {
        return sqlFailure;
      }
    }
    throw new AssertionError("Expected PostgreSQL immutable-evidence refusal", failure);
  }

  private static Context context() {
    return context("1043");
  }

  private static Context context(String target) {
    String schema = "stripe_inbox_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource source =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    source.setSchema(schema);
    migrate(source, schema, target);
    DSLContext setupDsl = DSL.using(source, SQLDialect.POSTGRES);
    DSLContext dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    PlatformTransactionManager transactions = new DataSourceTransactionManager(source);
    TransactionTemplate transaction = new TransactionTemplate(transactions);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    return new Context(source, setupDsl, dsl, transactions, transaction);
  }

  private static void migrate(DriverManagerDataSource source, String schema, String target) {
    Flyway.configure()
        .dataSource(source)
        .schemas(schema)
        .defaultSchema(schema)
        .placeholders(Map.of("serviceSchema", schema))
        .locations("classpath:db/migration")
        .target(target)
        .load()
        .migrate();
  }

  private static String eventPayload(String id, String type, String providerObjectId) {
    return eventPayload(id, type, providerObjectId, "2025-02-24.acacia", 0);
  }

  private static String eventPayload(
      String id, String type, String providerObjectId, int pendingWebhooks) {
    return eventPayload(id, type, providerObjectId, "2025-02-24.acacia", pendingWebhooks);
  }

  private static String eventPayload(
      String id, String type, String providerObjectId, String apiVersion, int pendingWebhooks) {
    return "{\"id\":\""
        + id
        + "\",\"object\":\"event\",\"api_version\":\""
        + apiVersion
        + "\","
        + "\"created\":"
        + NOW.getEpochSecond()
        + ",\"data\":{\"object\":{\"id\":\""
        + providerObjectId
        + "\"}},\"livemode\":false,\"pending_webhooks\":"
        + pendingWebhooks
        + ",\"type\":\""
        + type
        + "\"}";
  }

  private static String reorderedEventPayload(String id, String type, String providerObjectId) {
    return """
    {
      "type": "$TYPE",
      "pending_webhooks": 0,
      "livemode": false,
      "data": {"object": {"id": "$OBJECT"}},
      "created": $CREATED,
      "api_version": "2025-02-24.acacia",
      "object": "event",
      "id": "$EVENT"
    }
    """
        .replace("$TYPE", type)
        .replace("$OBJECT", providerObjectId)
        .replace("$CREATED", Long.toString(NOW.getEpochSecond()))
        .replace("$EVENT", id);
  }

  private static String signatureHeader(String secret, String payload, long timestamp)
      throws GeneralSecurityException {
    return Webhook.Signature.generateSignatureHeader(payload, secret, timestamp);
  }

  private static String sha256(String payload) throws Exception {
    return "sha256:"
        + HexFormat.of()
            .formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                    .digest(payload.getBytes(StandardCharsets.UTF_8)));
  }

  private record Context(
      DriverManagerDataSource dataSource,
      DSLContext setupDsl,
      DSLContext dsl,
      PlatformTransactionManager transactionManager,
      TransactionTemplate transaction) {}

  private static final class MutableClock extends Clock {
    private final AtomicReference<Instant> current;

    private MutableClock(Instant initial) {
      this.current = new AtomicReference<>(initial);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return current.get();
    }

    private void set(Instant instant) {
      current.set(instant);
    }
  }

  private static final class CountingTransactionManager implements PlatformTransactionManager {
    private final AtomicInteger requests = new AtomicInteger();
    private final DataSourceTransactionManager delegate;

    private CountingTransactionManager(DriverManagerDataSource source) {
      delegate = new DataSourceTransactionManager(source);
    }

    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) {
      requests.incrementAndGet();
      return delegate.getTransaction(definition);
    }

    @Override
    public void commit(TransactionStatus status) {
      delegate.commit(status);
    }

    @Override
    public void rollback(TransactionStatus status) {
      delegate.rollback(status);
    }

    private int requestCount() {
      return requests.get();
    }
  }
}
