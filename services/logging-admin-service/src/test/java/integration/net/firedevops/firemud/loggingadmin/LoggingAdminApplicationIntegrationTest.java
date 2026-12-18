package net.firedevops.firemud.loggingadmin;

import static net.firedevops.firemud.loggingadmin.jooq.tables.AccountAuditReceipts.ACCOUNT_AUDIT_RECEIPTS;
import static net.firedevops.firemud.loggingadmin.jooq.tables.LogEvents.LOG_EVENTS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.loggingadmin.client.AccountClient;
import net.firedevops.firemud.loggingadmin.client.GameSessionClient;
import net.firedevops.firemud.loggingadmin.client.GameSessionControlPlaneClient;
import net.firedevops.firemud.loggingadmin.dto.AccountAuditReceiptDto;
import net.firedevops.firemud.loggingadmin.dto.AccountAuditReceiptOutcome;
import net.firedevops.firemud.loggingadmin.dto.AccountAuditReceiptStatus;
import net.firedevops.firemud.loggingadmin.dto.AccountAuditScope;
import net.firedevops.firemud.loggingadmin.dto.CreateLogEventRequest;
import net.firedevops.firemud.loggingadmin.dto.QueryLogsRequest;
import net.firedevops.firemud.loggingadmin.jooq.tables.records.AccountAuditReceiptsRecord;
import net.firedevops.firemud.loggingadmin.jooq.tables.records.LogEventsRecord;
import net.firedevops.firemud.loggingadmin.service.AuditStorageUnavailableException;
import net.firedevops.firemud.loggingadmin.service.LogEventService;
import net.firedevops.firemud.loggingadmin.service.LogQueryService;
import net.firedevops.firemud.test.GatewayTestProperties;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    classes = LoggingAdminServiceApplication.class,
    properties = {
      GatewayTestProperties.SPRING_GRPC_SERVER_SSL_DISABLED,
      GatewayTestProperties.FIREMUD_GRPC_CERT_CHAIN_PATH,
      GatewayTestProperties.FIREMUD_GRPC_PRIVATE_KEY_PATH,
      GatewayTestProperties.FIREMUD_GRPC_CA_CERT_PATH,
      "spring.grpc.server.port=0",
      "firemud.auth.jwt-secret=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    })
class LoggingAdminApplicationIntegrationTest {
  private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();
  private static final Duration HTTP_REQUEST_TIMEOUT = Duration.ofSeconds(10);
  private static final JwtUtil JWT_UTIL =
      new JwtUtil("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", 3600000L);

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @DynamicPropertySource
  static void configure(DynamicPropertyRegistry registry) {
    PostgresBackedServiceTestSupport.registerPostgresService(
        registry, postgres, "logging_admin_service");
    PostgresBackedServiceTestSupport.registerRedisService(registry, redis);
  }

  @LocalServerPort private int port;

  @Autowired private RequestMappingHandlerMapping requestMappingHandlerMapping;
  @Autowired private JdbcTemplate jdbcTemplate;

  @MockitoBean private AccountClient accountClient;
  @MockitoBean private GameSessionClient gameSessionClient;
  @MockitoBean private GameSessionControlPlaneClient gameSessionControlPlaneClient;

  @Autowired private DSLContext dsl;
  @Autowired private DataSource dataSource;
  @Autowired private LogEventService logEventService;
  @Autowired private LogQueryService logQueryService;

  @Test
  void accountAuditReceiptAndProjectionShareStableIdentityAcrossRetryAndConflict() {
    String eventId = "82a6f475-0baa-4fd0-a86b-580f286a9940";
    String payload = "{\"accountId\":91,\"auditMarker\":\"tenant-retry-proof\"}";
    CreateLogEventRequest request = tenantAuditRequest(eventId, payload);

    var accepted = logEventService.createLogEvent(request);
    var duplicate = logEventService.createLogEvent(request);
    var conflict =
        logEventService.createLogEvent(tenantAuditRequest(eventId, "{\"changed\":true}"));

    assertThat(accepted.status()).isEqualTo(AccountAuditReceiptStatus.COMMITTED);
    assertThat(accepted.outcome()).isEqualTo(AccountAuditReceiptOutcome.ACCEPTED);
    assertThat(duplicate.outcome()).isEqualTo(AccountAuditReceiptOutcome.DUPLICATE);
    assertThat(duplicate.receiptId()).isEqualTo(accepted.receiptId());
    assertThat(duplicate.logEventId()).isEqualTo(accepted.logEventId());
    assertThat(conflict.status()).isEqualTo(AccountAuditReceiptStatus.CONFLICT);
    assertThat(conflict.outcome()).isEqualTo(AccountAuditReceiptOutcome.IDEMPOTENCY_CONFLICT);
    assertThat(conflict.logEventId()).isEqualTo(accepted.logEventId());

    LogEventsRecord projection =
        dsl.selectFrom(LOG_EVENTS).where(LOG_EVENTS.ID.eq(accepted.logEventId())).fetchOne();
    AccountAuditReceiptsRecord receipt =
        dsl.selectFrom(ACCOUNT_AUDIT_RECEIPTS)
            .where(ACCOUNT_AUDIT_RECEIPTS.AUDIT_EVENT_ID.eq(eventId))
            .fetchOne();
    assertThat(projection).isNotNull();
    assertThat(projection.getScope()).isEqualTo("tenant");
    assertThat(projection.getTenantId()).isEqualTo(42L);
    assertThat(projection.getAuditEventId()).isEqualTo(eventId);
    assertThat(projection.getType()).isEqualTo("ACCOUNT_AUDIT");
    assertThat(projection.getMessage()).isEqualTo("Account audit event " + eventId);
    assertThat(projection.getMessage()).doesNotContain("accountId", "tenant-retry-proof");
    assertThat(receipt).isNotNull();
    assertThat(receipt.getLogEventId()).isEqualTo(projection.getId());
    assertThat(receipt.getPayload()).isEqualTo(payload.getBytes(StandardCharsets.UTF_8));
    assertThat(dsl.fetchCount(LOG_EVENTS, LOG_EVENTS.AUDIT_EVENT_ID.eq(eventId))).isOne();
    assertThat(
            dsl.fetchCount(
                ACCOUNT_AUDIT_RECEIPTS, ACCOUNT_AUDIT_RECEIPTS.AUDIT_EVENT_ID.eq(eventId)))
        .isOne();
    assertThat(logQueryService.queryLogs(new QueryLogsRequest(42L, eventId)))
        .containsExactly("Account audit event " + eventId);

    for (String invalidDigest : List.of("sha256:" + "z".repeat(64), "sha256:" + "A".repeat(64))) {
      assertThatThrownBy(() ->
              dsl.update(ACCOUNT_AUDIT_RECEIPTS)
                  .set(ACCOUNT_AUDIT_RECEIPTS.PAYLOAD_DIGEST, invalidDigest)
                  .where(ACCOUNT_AUDIT_RECEIPTS.RECEIPT_ID.eq(receipt.getReceiptId()))
                  .execute())
          .isInstanceOf(DataIntegrityViolationException.class)
          .hasMessageContaining("chk_account_audit_receipt_digest_format");
    }
    for (long invalidTenant : List.of(0L, -1L)) {
      assertThatThrownBy(() ->
              dsl.update(LOG_EVENTS)
                  .set(LOG_EVENTS.TENANT_ID, invalidTenant)
                  .set(LOG_EVENTS.TENANT_KEY, invalidTenant)
                  .where(LOG_EVENTS.ID.eq(projection.getId()))
                  .execute())
          .isInstanceOf(DataIntegrityViolationException.class)
          .hasMessageContaining("chk_log_events_tenant_audit_positive_tenant_id");
    }
    assertThatThrownBy(() ->
            dsl.update(LOG_EVENTS)
                .set(LOG_EVENTS.TENANT_KEY, projection.getTenantId() + 1L)
                .where(LOG_EVENTS.ID.eq(projection.getId()))
                .execute())
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("chk_log_events_scope_tenant");
  }

  @Test
  void auditEventIdHasDistinctPlatformAndTenantReceiptIdentities() {
    String eventId = "9a25cba0-b6f3-40c2-82ec-4ffcad2f2081";
    String payload = "{\"accountId\":96,\"auditMarker\":\"scoped-identity-proof\"}";
    List<CreateLogEventRequest> requests =
        List.of(
            platformAuditRequest(eventId, payload),
            auditRequest(AccountAuditScope.TENANT, 42L, eventId, payload),
            auditRequest(AccountAuditScope.TENANT, 43L, eventId, payload));
    List<AccountAuditReceiptDto> accepted =
        requests.stream().map(logEventService::createLogEvent).toList();

    assertThat(accepted)
        .extracting(AccountAuditReceiptDto::outcome)
        .containsOnly(AccountAuditReceiptOutcome.ACCEPTED);
    assertThat(accepted.stream().map(AccountAuditReceiptDto::receiptId).toList())
        .doesNotHaveDuplicates();
    assertThat(accepted.stream().map(AccountAuditReceiptDto::logEventId).toList())
        .doesNotHaveDuplicates();

    for (int index = 0; index < requests.size(); index++) {
      CreateLogEventRequest request = requests.get(index);
      AccountAuditReceiptDto original = accepted.get(index);

      assertDuplicateOf(logEventService.createLogEvent(request), original);
      assertDuplicateOf(logEventService.readLogEventReceipt(request), original);

      CreateLogEventRequest changedPayload =
          auditRequest(
              request.scope(), request.tenantId(), request.auditEventId(), "{\"changed\":true}");
      assertConflictWithOriginal(logEventService.createLogEvent(changedPayload), original);

      CreateLogEventRequest changedMetadata =
          withOccurredAt(request, request.occurredAt().plusSeconds(1));
      assertConflictWithOriginal(logEventService.createLogEvent(changedMetadata), original);

      LogEventsRecord projection =
          dsl.selectFrom(LOG_EVENTS).where(LOG_EVENTS.ID.eq(original.logEventId())).fetchOne();
      AccountAuditReceiptsRecord receipt =
          dsl.selectFrom(ACCOUNT_AUDIT_RECEIPTS)
              .where(ACCOUNT_AUDIT_RECEIPTS.RECEIPT_ID.eq(UUID.fromString(original.receiptId())))
              .fetchOne();
      assertThat(projection).isNotNull();
      assertThat(projection.getScope()).isEqualTo(request.scope().databaseValue());
      assertThat(projection.getTenantId()).isEqualTo(request.tenantId());
      assertThat(projection.getAuditEventId()).isEqualTo(eventId);
      assertThat(receipt).isNotNull();
      assertThat(receipt.getScope()).isEqualTo(request.scope().databaseValue());
      assertThat(receipt.getTenantId()).isEqualTo(request.tenantId());
      assertThat(receipt.getLogEventId()).isEqualTo(original.logEventId());
    }

    assertThat(dsl.fetchCount(LOG_EVENTS, LOG_EVENTS.AUDIT_EVENT_ID.eq(eventId))).isEqualTo(3);
    assertThat(
            dsl.fetchCount(
                ACCOUNT_AUDIT_RECEIPTS, ACCOUNT_AUDIT_RECEIPTS.AUDIT_EVENT_ID.eq(eventId)))
        .isEqualTo(3);
    assertThat(logQueryService.queryLogs(new QueryLogsRequest(42L, eventId)))
        .containsExactly("Account audit event " + eventId);
    assertThat(logQueryService.queryLogs(new QueryLogsRequest(43L, eventId)))
        .containsExactly("Account audit event " + eventId);
    assertThat(logQueryService.queryLogs(new QueryLogsRequest(44L, eventId))).isEmpty();
  }

  @Test
  void platformAuditProjectionHasNoTenantAndIsExcludedFromTenantQuery() {
    String eventId = "41613d4b-3e66-4c9a-9f1c-7e02f54d0c34";
    String marker = "platform-only-marker";
    String payload = "{\"accountId\":92,\"auditMarker\":\"" + marker + "\"}";
    CreateLogEventRequest request = platformAuditRequest(eventId, payload);

    var accepted = logEventService.createLogEvent(request);

    LogEventsRecord projection =
        dsl.selectFrom(LOG_EVENTS).where(LOG_EVENTS.ID.eq(accepted.logEventId())).fetchOne();
    assertThat(projection).isNotNull();
    assertThat(projection.getScope()).isEqualTo("platform");
    assertThat(projection.getTenantId()).isNull();
    assertThat(projection.getAuditEventId()).isEqualTo(eventId);
    assertThat(projection.getMessage()).isEqualTo("Account audit event " + eventId);
    assertThat(projection.getMessage()).doesNotContain(marker);
    assertThat(logQueryService.queryLogs(new QueryLogsRequest(42L, eventId))).isEmpty();
  }

  @Test
  void receiptFailureRollsBackTheAlreadyInsertedAuditProjection() {
    String eventId = "f15e1f7a-f2ee-4f90-b83d-77695bcac86c";
    dsl.execute(
        "CREATE OR REPLACE FUNCTION fail_test_account_audit_receipt() RETURNS trigger "
            + "LANGUAGE plpgsql AS $$ BEGIN IF NEW.audit_event_id = '"
            + eventId
            + "' THEN RAISE EXCEPTION 'injected receipt insert failure'; END IF; RETURN NEW; END $$");
    dsl.execute(
        "CREATE TRIGGER fail_test_account_audit_receipt BEFORE INSERT ON account_audit_receipts "
            + "FOR EACH ROW EXECUTE FUNCTION fail_test_account_audit_receipt()");
    try {
      assertThatThrownBy(() ->
              logEventService.createLogEvent(tenantAuditRequest(eventId, "{\"accountId\":93}")))
          .isInstanceOf(AuditStorageUnavailableException.class);
      assertThat(dsl.fetchCount(LOG_EVENTS, LOG_EVENTS.AUDIT_EVENT_ID.eq(eventId))).isZero();
      assertThat(
              dsl.fetchCount(
                  ACCOUNT_AUDIT_RECEIPTS, ACCOUNT_AUDIT_RECEIPTS.AUDIT_EVENT_ID.eq(eventId)))
          .isZero();
    } finally {
      dsl.execute(
          "DROP TRIGGER IF EXISTS fail_test_account_audit_receipt ON account_audit_receipts");
      dsl.execute("DROP FUNCTION IF EXISTS fail_test_account_audit_receipt()");
    }
  }

  @Test
  void concurrentExactRetriesCreateOneProjectionAndReturnTheSameIdentifiers() throws Exception {
    String eventId = "4b7d9ee5-62f5-44dd-8b35-dcf6490d7404";
    CreateLogEventRequest request = tenantAuditRequest(eventId, "{\"accountId\":94}");
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<AccountAuditReceiptDto> first = executor.submit(() -> createAfter(start, request));
      Future<AccountAuditReceiptDto> second = executor.submit(() -> createAfter(start, request));
      start.countDown();
      var firstResult = first.get(20, TimeUnit.SECONDS);
      var secondResult = second.get(20, TimeUnit.SECONDS);

      assertThat(firstResult.logEventId()).isEqualTo(secondResult.logEventId());
      assertThat(firstResult.receiptId()).isEqualTo(secondResult.receiptId());
      assertThat(java.util.List.of(firstResult.outcome(), secondResult.outcome()))
          .containsExactlyInAnyOrder(
              AccountAuditReceiptOutcome.ACCEPTED, AccountAuditReceiptOutcome.DUPLICATE);
      assertThat(dsl.fetchCount(LOG_EVENTS, LOG_EVENTS.AUDIT_EVENT_ID.eq(eventId))).isOne();
      assertThat(
              dsl.fetchCount(
                  ACCOUNT_AUDIT_RECEIPTS, ACCOUNT_AUDIT_RECEIPTS.AUDIT_EVENT_ID.eq(eventId)))
          .isOne();
    } finally {
      executor.shutdownNow();
    }
  }

  private AccountAuditReceiptDto createAfter(CountDownLatch start, CreateLogEventRequest request) {
    try {
      if (!start.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Concurrent audit test did not start");
      }
      return logEventService.createLogEvent(request);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Concurrent audit test was interrupted", ex);
    }
  }

  private static CreateLogEventRequest tenantAuditRequest(String eventId, String payload) {
    return auditRequest(AccountAuditScope.TENANT, 42L, eventId, payload);
  }

  private static CreateLogEventRequest platformAuditRequest(String eventId, String payload) {
    return auditRequest(AccountAuditScope.PLATFORM, null, eventId, payload);
  }

  private static CreateLogEventRequest auditRequest(
      AccountAuditScope scope, Long tenantId, String eventId, String payload) {
    return auditRequest(scope, tenantId, eventId, payload, Instant.parse("2026-09-24T00:00:00Z"));
  }

  private static CreateLogEventRequest auditRequest(
      AccountAuditScope scope, Long tenantId, String eventId, String payload, Instant occurredAt) {
    ByteString payloadBytes = ByteString.copyFrom(payload, StandardCharsets.UTF_8);
    return new CreateLogEventRequest(
        scope,
        tenantId,
        eventId,
        "account-service",
        "ACCOUNT_AUDIT_INTEGRATION_TEST",
        occurredAt,
        1,
        payloadBytes,
        1,
        digest(payloadBytes.toByteArray()));
  }

  private static CreateLogEventRequest withOccurredAt(
      CreateLogEventRequest request, Instant occurredAt) {
    return auditRequest(
        request.scope(),
        request.tenantId(),
        request.auditEventId(),
        new String(request.payload().toByteArray(), StandardCharsets.UTF_8),
        occurredAt);
  }

  private static void assertDuplicateOf(
      AccountAuditReceiptDto actual, AccountAuditReceiptDto expected) {
    assertThat(actual.status()).isEqualTo(AccountAuditReceiptStatus.COMMITTED);
    assertThat(actual.outcome()).isEqualTo(AccountAuditReceiptOutcome.DUPLICATE);
    assertThat(actual.receiptId()).isEqualTo(expected.receiptId());
    assertThat(actual.logEventId()).isEqualTo(expected.logEventId());
    assertThat(actual.scope()).isEqualTo(expected.scope());
    assertThat(actual.tenantId()).isEqualTo(expected.tenantId());
  }

  private static void assertConflictWithOriginal(
      AccountAuditReceiptDto actual, AccountAuditReceiptDto expected) {
    assertThat(actual.status()).isEqualTo(AccountAuditReceiptStatus.CONFLICT);
    assertThat(actual.outcome()).isEqualTo(AccountAuditReceiptOutcome.IDEMPOTENCY_CONFLICT);
    assertThat(actual.receiptId()).isEqualTo(expected.receiptId());
    assertThat(actual.logEventId()).isEqualTo(expected.logEventId());
    assertThat(actual.scope()).isEqualTo(expected.scope());
    assertThat(actual.tenantId()).isEqualTo(expected.tenantId());
  }

  private static String digest(byte[] payload) {
    try {
      return "sha256:"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 is unavailable", ex);
    }
  }

  @Test
  void pingEndpointReturnsPong() throws Exception {
    String token =
        JWT_UTIL.generateToken(
            "logging-admin-test", Map.of("globalRoles", java.util.List.of("platformAdmin")));
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/ping"))
            .timeout(HTTP_REQUEST_TIMEOUT)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .GET()
            .build();
    HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).contains("pong");
  }

  @Test
  void applicationBootAppliesReservationMigrationsThroughV4() {
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history_logging_admin_service "
                    + "WHERE version IN ('3', '4') AND success",
                Integer.class))
        .isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema = 'logging_admin_service' "
                    + "AND table_name = 'start_session_pre_authorization_reservations'",
                Integer.class))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema = 'logging_admin_service' "
                    + "AND table_name = 'start_session_pre_authorization_reservations' "
                    + "AND column_name = 'claim_purpose'",
                Integer.class))
        .isEqualTo(1);
  }

  @Test
  void publicReportPersistenceControllerMappingIsAbsent() {
    assertThat(
            requestMappingHandlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(mapping -> mapping.getPatternValues().stream()))
        .noneMatch(pattern ->
            pattern.equals("/reports")
                || pattern.startsWith("/reports/")
                || pattern.equals("/admin/reports")
                || pattern.startsWith("/admin/reports/"));
  }

  @Test
  void publicTargetOnlyAdmissionPointerWriteMappingsAreAbsent() {
    assertThat(requestMappingHandlerMapping.getHandlerMethods().keySet())
        .noneMatch(mapping ->
            (mapping.getMethodsCondition().getMethods().isEmpty()
                    || mapping.getMethodsCondition().getMethods().contains(RequestMethod.POST))
                && mapping.getPatternValues().stream()
                    .anyMatch(path ->
                        path.equals("/admission-pointers")
                            || path.equals("/admission-pointers/cutover")
                            || path.equals("/admission-pointers/version-upgrades")));
  }

  @Test
  void externallyGatedOperatorWriteMappingsRemainMapped() {
    for (String path :
        new String[] {
          "/feature-flags/toggle",
          "/moderation/actions",
          "/tick-remediation/pause",
          "/tick-remediation/resume"
        }) {
      assertThat(requestMappingHandlerMapping.getHandlerMethods().keySet())
          .as("path %s", path)
          .anyMatch(mapping ->
              mapping.getMethodsCondition().getMethods().contains(RequestMethod.POST)
                  && mapping.getPatternValues().contains(path));
    }
  }

  @Test
  void mappedAdmissionPointerPostUsesCanonicalMethodNotAllowedEnvelope() throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/admission-pointers"))
            .timeout(HTTP_REQUEST_TIMEOUT)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + tenantAdminToken(1L))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build();

    HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

    assertThat(response.statusCode()).isEqualTo(405);
    assertThat(response.body()).contains("\"status\":\"ERROR\"");
    assertThat(response.body()).contains("\"code\":\"METHOD_NOT_ALLOWED\"");
    assertThat(response.body()).contains("\"message\":\"Request method is not allowed\"");
  }

  @Test
  void unmappedAdmissionPointerWriteFamiliesUseCanonicalNotFoundEnvelope() throws Exception {
    for (String path :
        new String[] {"/admission-pointers/cutover", "/admission-pointers/version-upgrades"}) {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
              .timeout(HTTP_REQUEST_TIMEOUT)
              .header(HttpHeaders.AUTHORIZATION, "Bearer " + tenantAdminToken(1L))
              .POST(HttpRequest.BodyPublishers.noBody())
              .build();

      HttpResponse<String> response =
          HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

      assertThat(response.statusCode()).as("path %s", path).isEqualTo(404);
      assertThat(response.body()).as("path %s", path).contains("\"status\":\"ERROR\"");
      assertThat(response.body()).as("path %s", path).contains("\"code\":\"NOT_FOUND\"");
      assertThat(response.body())
          .as("path %s", path)
          .contains("\"message\":\"Resource not found\"");
    }
  }

  @Test
  void unmappedPostReportFamiliesUseCanonicalNotFoundEnvelope() throws Exception {
    for (String path :
        new String[] {"/reports", "/reports/123", "/admin/reports", "/admin/reports/123"}) {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
              .timeout(HTTP_REQUEST_TIMEOUT)
              .header(HttpHeaders.AUTHORIZATION, "Bearer " + tenantAdminToken(1L))
              .POST(HttpRequest.BodyPublishers.noBody())
              .build();

      HttpResponse<String> response =
          HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

      assertThat(response.statusCode()).as("path %s", path).isEqualTo(404);
      assertThat(response.body()).as("path %s", path).contains("\"status\":\"ERROR\"");
      assertThat(response.body()).as("path %s", path).contains("\"code\":\"NOT_FOUND\"");
      assertThat(response.body())
          .as("path %s", path)
          .contains("\"message\":\"Resource not found\"");
    }
  }

  @Test
  void remoteFollowupsRejectMalformedPointerVersionWithInvalidArgumentEnvelope() throws Exception {
    String token = tenantAdminToken(1L);
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/remote-followups/1?pointerVersion=abc"))
            .timeout(HTTP_REQUEST_TIMEOUT)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .GET()
            .build();

    HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(response.body()).contains("\"code\":\"INVALID_ARGUMENT\"");
    assertThat(response.body()).contains("\"message\":\"pointerVersion");
  }

  private String tenantAdminToken(long tenantId) {
    return JWT_UTIL.generateToken(
        "logging-admin-test",
        Map.of(
            "accountId", "42",
            "globalRoles", java.util.List.of("platformAdmin"),
            "scopedRoles", Map.of(Long.toString(tenantId), java.util.List.of("tenantAdmin"))));
  }
}
