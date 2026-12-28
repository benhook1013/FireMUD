package net.firedevops.firemud.gamesession.repository;

import static net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile.ISSUER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import integration.net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionOperationPostgresIntegrationTest;
import integration.net.firedevops.firemud.accountservice.repository.AccountPostgresIntegrationFixture;
import io.grpc.Context;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import net.firedevops.firemud.account.v1.WatchAuthorityChangesResponse.Kind;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementEventV1Codec;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementRequest;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayAdmissionLeaseOwner;
import net.firedevops.firemud.accountservice.repository.AccountOriginalNewBoundGameplayCredentialOwner;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.session.AccountAuthorityNotices;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAdmissionCallerVerifier;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAdmissionLeaseManualFactory;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationSigner;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationTokenRegistry;
import net.firedevops.firemud.accountservice.service.session.AccountResponseEnvelopeCryptography;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.LineageCheck;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.account.authority.TenantAuthorityEventV1Codec;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.repository.AdmittedSessions.EndReason;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import org.awaitility.Awaitility;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Checks admitted lineages and measures from PostgreSQL commit to the Game Session end callback.
 */
final class GameSessionAuthorityNoticesPostgresIntegrationTest {
  private static final int PLAYERS = 5_000;
  private static final String NS = "playable-dev";
  private static final String PEER = "spiffe://firemud/ns/" + NS + "/sa/";
  private static final String GAME_SESSION = PEER + "game-session-service";

  @RegisterExtension
  final AccountPostgresIntegrationFixture.ForkDatabaseCases databases =
      new AccountPostgresIntegrationFixture.ForkDatabaseCases();

  @Test
  void oneBanThenAnIssuerChangeWithFiveThousandServedSessions(@TempDir Path dir) throws Exception {
    var source = databases.checkout();
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
    var sources = sources(dsl);
    var target = createPlayer(dsl, transaction, sources);
    var tenant = UUID.randomUUID();
    transaction.executeWithoutResult(status -> seed(dsl, target.getAccountUuid(), tenant, PLAYERS));
    var players = players(dsl, target.getAccountUuid(), tenant);
    assertThat(players).hasSize(PLAYERS + 1);
    var pki =
        LoopbackMtlsTestPki.createWithDirectSignedLeafRead(
            dir,
            "Authority notices test CA",
            new LoopbackMtlsTestPki.IdentitySpec("account", PEER + "account-service", true),
            new LoopbackMtlsTestPki.IdentitySpec("gs", GAME_SESSION, false));
    var owner = credentialOwner(source);
    try (var notices = new AccountAuthorityNotices(source)) {
      notices.start();
      var server =
          AccountGameplayAdmissionLeaseManualFactory.createUnregisteredServer(
                  "127.0.0.1:0",
                  pki.keyManagerFactory(pki.identity("account")),
                  pki.trustManagerFactory(),
                  mock(AccountGameplayAdmissionLeaseOwner.class),
                  owner,
                  NS,
                  notices)
              .start();
      var endpoints = new ServiceEndpointsProperties();
      endpoints.setAccountService("localhost:" + server.getPort());
      try (var client =
          new AccountGameplayAdmissionLeaseClient(
              endpoints,
              pki.clientProperties(dir, pki.identity("gs")),
              new GrpcChannelFactory(),
              NS)) {
        client.init();
        measure(
            client,
            players,
            () ->
                commit(
                    transaction,
                    () ->
                        AccountPlatformRestrictionOperationPostgresIntegrationTest
                            .banInCurrentTransaction(source, dsl, transaction, target)),
            () ->
                commit(
                    transaction,
                    () ->
                        sources.appendIssuerAuthorityChange(
                            ISSUER, "SIGNER_COMPROMISE", UUID.randomUUID().toString())));
      } finally {
        server.shutdownNow();
        assertThat(server.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"suspended", "canceled"})
  void connectedPlayerSurvivesSoftBillingChangesButNotARecoveredCutoff(String hardStatus)
      throws Exception {
    var player = new ConnectedTenant("active");
    player.append("past_due");
    assertThat(player.check().active()).containsExactly(player.lineage);
    player.append("grace");
    assertThat(player.check().active()).containsExactly(player.lineage);
    player.append("scheduled");
    assertThat(player.check().active()).containsExactly(player.lineage);
    // Both commits precede the next check. Looking only at the latest event would miss the cutoff.
    player.append(hardStatus);
    player.append("active");
    assertThat(player.check().ended()).containsExactly(player.lineage);
  }

  @Test
  void restoringDemoGameplayDoesNotReviveAConnectedLineage() throws Exception {
    var player = new ConnectedTenant("demo-on");
    // A new entitlement version can leave gameplay enabled.
    player.append("demo-on");
    assertThat(player.check().active()).containsExactly(player.lineage);
    player.append("demo-off");
    // The restored entitlement is for future admissions.
    player.append("demo-on");
    assertThat(player.check().ended()).containsExactly(player.lineage);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "DELETE FROM account_authority_outbox_events WHERE outbox_stream_key LIKE"
            + " 'account:auth-authority:v1:tenant/%' AND outbox_sequence = 2",
        "DELETE FROM account_tenant_entitlement_outbox_events WHERE tenant_billing_sequence = 2",
        "UPDATE account_tenant_entitlement_outbox_events SET request_id = gen_random_uuid() WHERE"
            + " tenant_billing_sequence = 2",
        "UPDATE account_tenant_entitlement_outbox_events SET event_id = gen_random_uuid() WHERE"
            + " tenant_billing_sequence = 2",
        "UPDATE account_tenant_entitlement_outbox_events SET event_digest = 'sha256:' ||"
            + " repeat('0',64) WHERE tenant_billing_sequence = 2",
        "UPDATE account_tenant_entitlement_outbox_events SET tenant_billing_sequence = 4 WHERE"
            + " tenant_billing_sequence = 2"
      })
  void aBrokenBillingHistoryCannotAuthorizeAConnectedPlayer(String damage) throws Exception {
    var player = new ConnectedTenant("active");
    player.append("past_due");
    player.append("grace");
    assertThat(player.check().active()).containsExactly(player.lineage);
    player.transaction.executeWithoutResult(status -> {
      player.dsl.execute("SET LOCAL session_replication_role = replica");
      assertThat(player.dsl.execute(damage)).isOne();
    });
    assertThat(player.check().active()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "tenantAuthorityGeneration",
        "outboxStreamKey",
        "outboxSequence",
        "tenantBillingSequence"
      })
  void theOriginalBillingCutoffMustMatchBeforeFollowingSoftChanges(String field) throws Exception {
    var player = new ConnectedTenant("active");
    player.append("past_due");
    assertThat(player.check().active()).containsExactly(player.lineage);
    player.transaction.executeWithoutResult(status -> {
      player.dsl.execute("SET LOCAL session_replication_role = replica");
      assertThat(
              player.dsl.execute(
                  """
                  UPDATE account_original_new_bound_gameplay_issuances SET authority_tuple_canonical_bytes =
                    convert_to(jsonb_set(convert_from(authority_tuple_canonical_bytes,'UTF8')::jsonb,
                      ARRAY['tenantBillingCutoff', ?::text, ?::text], to_jsonb('9'::text))::text,'UTF8')
                  """,
                  player.tenant,
                  field))
          .isOne();
    });
    assertThat(player.check().active()).isEmpty();
  }

  /** One admitted player in a private database. Only the tenant advances after admission. */
  private final class ConnectedTenant {
    private final DataSource source = databases.checkout();
    private final DSLContext dsl =
        DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    private final TransactionTemplate transaction =
        new TransactionTemplate(new DataSourceTransactionManager(source));
    private final AccountOriginalNewBoundGameplayCredentialOwner owner = credentialOwner(source);
    private final UUID tenant = UUID.randomUUID();
    private final FreshTenantCreationEvidence creation = creationEvidence(tenant);
    private final OriginalNewLineage lineage;
    private long sequence;

    ConnectedTenant(String initial) throws Exception {
      var account = createPlayer(dsl, transaction, sources(dsl));
      transaction.executeWithoutResult(status -> seed(dsl, account.getAccountUuid(), tenant, 0));
      append(initial);
      // Admission follows the first tenant change (generation 2, both streams at position 1).
      transaction.executeWithoutResult(status -> {
        dsl.execute("SET LOCAL session_replication_role = replica");
        dsl.execute(
            """
            UPDATE account_original_new_bound_gameplay_issuances SET
              authority_tuple_canonical_bytes = convert_to((
                convert_from(authority_tuple_canonical_bytes,'UTF8')::jsonb || jsonb_build_object(
                  'tenantAuthorityGeneration', jsonb_build_object(?::uuid,'2'),
                  'tenantBillingCutoff', jsonb_build_object(?::uuid, jsonb_build_object(
                    'tenantAuthorityGeneration','2', 'outboxStreamKey',?::text,
                    'outboxSequence','1', 'tenantBillingSequence','1'))))::text,'UTF8'),
              outbox_checkpoints_canonical_bytes = convert_to((
                SELECT jsonb_agg(CASE WHEN checkpoint ->> 'outboxStreamKey' = ?::text
                  THEN checkpoint || jsonb_build_object('outboxSequence','1') ELSE checkpoint END)
                FROM jsonb_array_elements(convert_from(outbox_checkpoints_canonical_bytes,'UTF8')::jsonb)
                  AS entry(checkpoint))::text,'UTF8')
            """,
            tenant,
            tenant,
            TenantAuthorityEventV1Codec.streamKey(tenant),
            TenantAuthorityEventV1Codec.streamKey(tenant));
      });
      lineage = players(dsl, account.getAccountUuid(), tenant).getFirst().lineage();
      assertThat(check().active()).containsExactly(lineage);
    }

    LineageCheck check() throws Exception {
      return Context.current()
          .withValue(
              GrpcPeerIdentity.CONTEXT_KEY, GrpcPeerIdentity.parseUri(GAME_SESSION).orElseThrow())
          .call(() -> owner.checkLineages(List.of(lineage)));
    }

    void append(String change) throws Exception {
      long position = ++sequence;
      long generation = position + 1;
      var request = UUID.randomUUID();
      var eventId = TenantAuthorityEventV1Codec.tenantBillingEventId(request);
      String requestDigest;
      byte[] payload;
      String digest;
      if (change.startsWith("demo-")) {
        var demo =
            new DemoTenantEntitlementRequest(
                request,
                tenant,
                creation.creationRequestId(),
                creation.requestDigest(),
                position == 1 ? null : position - 1,
                position == 1 ? null : position,
                position == 1 ? null : position,
                change.equals("demo-on"),
                false,
                true,
                true,
                new DemoTenantEntitlementRequest.Quotas(3, 2, 4096));
        var event =
            DemoTenantEntitlementEventV1Codec.seal(
                demo, creation, position, generation, generation, position);
        requestDigest = event.requestDigest();
        payload = event.payload();
        digest = event.eventDigest();
      } else {
        requestDigest = "sha256:" + "b".repeat(64);
        payload = hostingEvent(tenant, request, requestDigest, eventId, position, change);
        digest =
            "sha256:"
                + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
      }
      var authority =
          TenantAuthorityEventV1Codec.seal(
              new TenantAuthorityEventV1Codec.AuthorityRequest(
                  request,
                  requestDigest,
                  tenant,
                  creation.creationRequestId(),
                  creation.requestDigest()),
              creation,
              generation,
              generation,
              position,
              new TenantAuthorityEventV1Codec.BillingReceipt(
                  tenant,
                  request,
                  requestDigest,
                  TenantAuthorityEventV1Codec.tenantBillingStreamKey(tenant),
                  position,
                  eventId,
                  digest));
      transaction.executeWithoutResult(status -> {
        dsl.execute("SET LOCAL session_replication_role = replica");
        dsl.execute(
            """
            UPDATE account_authority_generations SET generation = ?, source_version = ?
            WHERE scope_kind = 'TENANT' AND tenant_uuid = ?
            """,
            generation,
            generation,
            tenant);
        dsl.execute(
            """
            INSERT INTO account_tenant_entitlement_outbox_streams(tenant_uuid,last_sequence) VALUES (?,?)
            ON CONFLICT (tenant_uuid) DO UPDATE SET last_sequence = excluded.last_sequence
            """,
            tenant,
            position);
        dsl.execute(
            """
            INSERT INTO account_tenant_entitlement_outbox_events(tenant_uuid,tenant_billing_sequence,
              request_id,event_id,event_digest,payload) VALUES (?,?,?,?,?,?)
            """,
            tenant,
            position,
            request,
            eventId,
            digest,
            payload);
        new AccountAuthorityOutboxRepository(dsl)
            .append(
                authority.outboxStreamKey(),
                request.toString(),
                authority.eventId().toString(),
                authority.eventDigest(),
                authority.payload());
      });
    }
  }

  private static FreshTenantCreationEvidence creationEvidence(UUID tenant) {
    var request = UUID.randomUUID();
    var operation = UUID.randomUUID();
    var digest = "sha256:" + "a".repeat(64);
    return new FreshTenantCreationEvidence(
        1,
        NS,
        request,
        operation,
        digest,
        tenant,
        1,
        "game",
        "NEW_GAME_ROW",
        GameTenantCreationDigest.evidenceDigest(
            NS, request, operation, digest, tenant, 1, "game", "NEW_GAME_ROW"));
  }

  // Model only the receipt fields relevant to connected play, without creating a paid subscription.
  private static byte[] hostingEvent(
      UUID tenant, UUID request, String digest, UUID event, long position, String change)
      throws IOException {
    boolean hard = change.equals("suspended") || change.equals("canceled");
    boolean scheduled = change.equals("scheduled");
    return Rfc8785CanonicalJson.canonicalizeUtf8(
        """
        {"schemaVersion":"account-hosting-subscription-event/v1","eventType":"SubscriptionStatusChanged",\
         "eventTypes":["SubscriptionStatusChanged"%s],"tenantBillingStateChanged":%s,\
         "tenantId":"%s","requestId":"%s","requestDigest":"%s","tenantBillingSequence":"%d","eventId":"%s",\
         "receipt":{"schemaVersion":"account-hosting-current-receipt/v1",\
           "tenantId":"%s","requestId":"%s","requestDigest":"%s",\
           "authorityGeneration":"%d","authoritySourceVersion":"%d",\
           "subscriptionStatus":"%s","hardCutoff":%s,\
           "providerFacts":{"cancelAtPeriodEnd":%s,"periodEnd":"2099-01-01T00:00:00Z"}}}\
        """
            .formatted(
                hard ? ",\"TenantBillingStateChanged\"" : "",
                hard,
                tenant,
                request,
                digest,
                position,
                event,
                tenant,
                request,
                digest,
                position + 1,
                position + 1,
                scheduled ? "active" : change,
                hard,
                scheduled));
  }

  private static AccountAuthoritySourceEvidenceRepository sources(DSLContext dsl) {
    return new AccountAuthoritySourceEvidenceRepository(
        dsl,
        new AccountAuthorityGenerationRepository(dsl),
        new AccountAuthorityOutboxRepository(dsl));
  }

  private static Account createPlayer(
      DSLContext dsl,
      TransactionTemplate transaction,
      AccountAuthoritySourceEvidenceRepository sources) {
    var target = new Account();
    target.setUsername(UUID.randomUUID().toString());
    target.setEmail(target.getUsername() + "@example.test");
    target.setPasswordHash("test-only");
    target.setRole("player");
    transaction.executeWithoutResult(status -> {
      sources.initializeIssuerIfAbsent(ISSUER);
      new AccountRepository(dsl).save(target);
    });
    return target;
  }

  private static AccountOriginalNewBoundGameplayCredentialOwner credentialOwner(DataSource source) {
    // The check uses the actual credential owner and SQL. No credential is issued by this test.
    return new AccountOriginalNewBoundGameplayCredentialOwner(
        source,
        NS,
        mock(AccountGameplayAdmissionCallerVerifier.class),
        mock(AccountGameplayDelegationSigner.class),
        mock(AccountGameplayDelegationTokenRegistry.class),
        mock(AccountResponseEnvelopeCryptography.class),
        Clock.systemUTC());
  }

  private static long commit(TransactionTemplate transaction, Runnable mutation) {
    var committed = new AtomicLong();
    transaction.executeWithoutResult(status -> {
      mutation.run();
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              committed.set(System.nanoTime());
            }
          });
    });
    return committed.get();
  }

  private static void measure(
      AccountGameplayAdmissionLeaseClient client,
      List<Player> players,
      java.util.function.LongSupplier ban,
      java.util.function.LongSupplier issuer)
      throws InterruptedException {
    var ready = new CountDownLatch(1);
    var confirmed = new AtomicInteger();
    var asked = new AtomicInteger();
    var banned = new CountDownLatch(1);
    var banClosed = new AtomicLong();
    var all = new CountDownLatch(PLAYERS);
    var last = new AtomicLong();
    try (var sessions =
        new AdmittedSessions(
            lineages -> {
              asked.addAndGet(lineages.size());
              var check = client.checkOriginalNewLineages(lineages);
              confirmed.addAndGet(check.active().size());
              return check;
            },
            Clock.systemUTC())) {
      sessions.watch(receive ->
          client.watchAuthorityChanges(notice -> {
            receive.accept(notice);
            if (notice.getKind() == Kind.KIND_READY) ready.countDown();
          }));
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      players.getFirst().serve(sessions, banClosed, banned);
      for (var player : players.subList(1, PLAYERS)) player.serve(sessions, last, all);
      Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> confirmed.get() == PLAYERS);
      assertThat(all.getCount()).isEqualTo(PLAYERS);
      long banCommit = ban.getAsLong();
      assertThat(banned.await(5, TimeUnit.SECONDS)).isTrue();
      // NOTIFY follows the database commit, not this caller's afterCommit callback.
      // A receiver can therefore finish before the acknowledgement is timestamped.
      var elapsed = Duration.ofNanos(Math.max(0L, banClosed.get() - banCommit));
      assertThat(asked.get()).isEqualTo(PLAYERS + 1);
      assertThat(all.getCount()).isEqualTo(PLAYERS);
      // Replace the one ended session so the issuer measurement also starts at exactly 5,000.
      players.getLast().serve(sessions, last, all);
      Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> confirmed.get() == PLAYERS + 1);
      long issuerCommit = issuer.getAsLong();
      assertThat(all.await(30, TimeUnit.SECONDS)).isTrue();
      var wide = Duration.ofNanos(Math.max(0L, last.get() - issuerCommit));
      System.out.println(
          "Commit to close for " + PLAYERS + " sessions, ban " + elapsed + ", issuer " + wide);
      assertThat(elapsed).isGreaterThanOrEqualTo(Duration.ZERO).isLessThan(Duration.ofSeconds(1));
      assertThat(wide).isGreaterThanOrEqualTo(Duration.ZERO);
      assertThat(asked.get()).isEqualTo(2 * PLAYERS + 2);
      assertThat(sessions.indexEmpty()).isTrue();
    }
  }

  private record Player(AdmittedSessions.Binding binding, OriginalNewLineage lineage) {
    void serve(AdmittedSessions sessions, AtomicLong last, CountDownLatch closed) {
      sessions.serve(
          binding,
          lineage,
          System.currentTimeMillis() + 300_000,
          reason -> {
            long now = System.nanoTime();
            if (reason == EndReason.ENDED_BY_ACCOUNT) {
              last.accumulateAndGet(now, Math::max);
              closed.countDown();
            }
          });
    }
  }

  private static List<Player> players(DSLContext dsl, UUID target, UUID tenant) {
    return dsl.fetch(
            """
            SELECT account_uuid, operation_id, lease_id, token_hash
            FROM account_original_new_bound_gameplay_issuances ORDER BY account_uuid = ? DESC
            """,
            target)
        .map(row -> {
          var identity =
              new CanonicalGameplayBindingIdentity(
                  row.get(0, UUID.class),
                  tenant,
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  "SHARED",
                  UUID.randomUUID(),
                  1,
                  UUID.randomUUID().toString(),
                  UUID.randomUUID(),
                  BigInteger.ONE,
                  ISSUER,
                  BigInteger.ONE,
                  BigInteger.ONE,
                  BigInteger.ONE,
                  BigInteger.ONE);
          return new Player(
              new AdmittedSessions.Binding(identity, BigInteger.ONE),
              new OriginalNewLineage(
                  row.get(1, UUID.class),
                  row.get(2, UUID.class),
                  1,
                  "a".repeat(64),
                  row.get(3, String.class),
                  1,
                  1));
        });
  }

  /**
   * Bulk load only the rows read by the production check in this test's private migrated database.
   * The two measured writes run in fresh transactions with all the ordinary guards enabled.
   */
  private static void seed(DSLContext dsl, UUID target, UUID tenant, int additionalPlayers) {
    dsl.execute("SET LOCAL session_replication_role = replica");
    dsl.execute(
        """
        CREATE TEMP TABLE players ON COMMIT DROP AS
        SELECT CASE WHEN i=0 THEN ?::uuid ELSE gen_random_uuid() END AS account_id,
            ?::uuid AS tenant_id, gen_random_uuid() AS operation_id, gen_random_uuid() AS token_jti,
            gen_random_uuid() AS request_id, encode(sha256(convert_to(i::text, 'UTF8')), 'hex') AS digest,
            extract(epoch FROM now())::bigint AS issued
        FROM generate_series(0, ?) i
        """,
        target,
        tenant,
        additionalPlayers);
    dsl.execute(
        """
        INSERT INTO account_authority_generations(scope_kind, account_uuid, tenant_uuid, generation, source_version)
        SELECT 'ACCOUNT', account_id, null::uuid, 1, 1 FROM players WHERE account_id <> ?
        UNION ALL SELECT 'MEMBERSHIP', account_id, tenant_id, 1, 1 FROM players
        UNION ALL SELECT 'TENANT', null::uuid, ?::uuid, 1, 1
        """,
        target,
        tenant);
    dsl.execute(
        """
        INSERT INTO account_authority_issuance_fences(account_uuid, issuance_fence, source_version)
        SELECT account_id, 1, 1 FROM players WHERE account_id <> ?
        """,
        target);
    dsl.execute(
        """
        INSERT INTO account_original_new_bound_gameplay_issuances(
          operation_id, request_id, account_uuid, caller_workload, request_digest, lease_id,
          lease_fence, binding_decision_id, binding_scope_sha256, original_lease_evidence_sha256,
          original_ack_receipt_xid, original_ack_evidence_sha256, binding_scope_canonical_bytes,
          authority_tuple_canonical_bytes, membership_baseline_canonical_bytes,
          membership_version_canonical_bytes, outbox_checkpoints_canonical_bytes, issuance_fence,
          token_jti, issued_at_epoch_second, not_before_epoch_second, expires_at_epoch_second,
          status, token_hash, signer_kid, signer_generation, pending_registry_record_bytes,
          rebind_handle_sha256, encrypted_result_envelope_sha256, encrypted_result_envelope_bytes,
          committed_registry_receipt_sha256, confirmed_admission_at_ms,
          confirmed_continuity_expires_at_ms, confirmation_readback_sha256, committed_at)
        SELECT operation_id, request_id, account_id, ?, digest, gen_random_uuid(), 1,
          gen_random_uuid(), encode(sha256(scope), 'hex'), repeat('a',64), '1', digest, scope,
          convert_to(jsonb_build_object('issuerAuthGeneration','1','accountAuthorityGeneration','1',
            'tenantAuthorityGeneration', jsonb_build_object(tenant_id, '1'),
            'membershipAuthorityGeneration', jsonb_build_object(tenant_id, '1'))::text, 'UTF8'),
          '{}'::bytea, convert_to(jsonb_build_object(tenant_id,'1')::text, 'UTF8'),
          convert_to((SELECT jsonb_agg(jsonb_build_object('outboxStreamKey',
            'account:auth-authority:v1:' || key, 'outboxSequence', '0')) FROM unnest(ARRAY[
              'account/' || account_id, 'issuer/' || ?::text,
              'membership/' || account_id || '/' || tenant_id, 'tenant/' || tenant_id]) key)::text, 'UTF8'),
          1, token_jti, issued, issued, issued + 300, 'COMMITTED', digest,
          'test', '1', 'test', digest, digest, 'test', digest, issued * 1000, (issued + 300) * 1000,
          digest, now()
        FROM (SELECT *, convert_to(jsonb_build_object('tenantId',tenant_id,'accountId',account_id)::text,
          'UTF8') AS scope FROM players) identities
        """,
        GAME_SESSION,
        ISSUER);
    dsl.execute(
        """
        INSERT INTO account_gameplay_token_identity_fences(operation_id, account_uuid, issuance_request_id,
            token_hash, token_jti, not_before_epoch_second, token_generation, issuance_fence, source_kind)
        SELECT operation_id, account_id, request_id, digest, token_jti, issued, 1, 1, 'ORIGINAL_NEW'
        FROM players
        """);
  }
}
