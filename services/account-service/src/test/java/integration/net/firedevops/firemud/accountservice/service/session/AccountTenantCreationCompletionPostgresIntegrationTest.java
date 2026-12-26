package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import de.mkammerer.argon2.Argon2Factory;
import integration.net.firedevops.firemud.accountservice.repository.AccountPostgresIntegrationFixture;
import io.grpc.Status;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.accountservice.client.GameDesignAuthorizedTenantCreationClient;
import net.firedevops.firemud.accountservice.client.GameDesignOriginalTenantCreationOutcomeClient;
import net.firedevops.firemud.accountservice.client.GameDesignOriginalTenantCreationOutcomeClient.VerifiedTerminal;
import net.firedevops.firemud.accountservice.creatorparty.CreatorPartyEncoding;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartyRepository;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartySource;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementRequest;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementSnapshot;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.entity.AccountLifecycleState;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService.CapturedEnvironmentBoundary;
import net.firedevops.firemud.accountservice.mapper.AccountMapper;
import net.firedevops.firemud.accountservice.repository.AccountAuditOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountCapacityRefusalBudgetRepository;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.repository.AccountEmailLoginChallengeRepository;
import net.firedevops.firemud.accountservice.repository.AccountInitialTenantBillingOwnerRepository;
import net.firedevops.firemud.accountservice.repository.AccountJoinOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountLogoutAllOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountMembershipPairAuthorityRepository;
import net.firedevops.firemud.accountservice.repository.AccountPasswordResetOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.AccountSecurityStateOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantAuthorityEventRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCreationBootstrapOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantEntitlementOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantMembershipRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantMembershipRoleSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.repository.RetainedSubscriptionEvidenceRepository;
import net.firedevops.firemud.accountservice.service.AccountCreatorMembershipSourceReader;
import net.firedevops.firemud.accountservice.service.AccountPasswordResetDraftSourceChangeRepository;
import net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker;
import net.firedevops.firemud.accountservice.service.AccountTenantCreationBootstrapAuthorizationSource;
import net.firedevops.firemud.accountservice.service.AccountTenantCreationBootstrapService;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationAdmissionRepository.Admitted;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationIntentRepository.OriginalIntent;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceEvidence;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceKind;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence;
import org.jooq.ConnectionRunnable;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mapstruct.factory.Mappers;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * PostgreSQL final-owner commit, exact replay and rollback with real constituent repositories.
 * Original intent/admission/source-holder rows and password reauthentication are persisted through
 * their existing storage patterns. Source-currentness observations, accepted keys, issuer/Redis
 * qualification and private terminal inputs remain controlled; this is atomic storage/composition
 * proof, not genuine current authority, production issuer custody or mTLS proof.
 */
@Testcontainers(disabledWithoutDocker = true)
class AccountTenantCreationCompletionPostgresIntegrationTest {
  @org.junit.jupiter.api.io.TempDir static java.nio.file.Path reauthenticationCustody;

  private static final String PASSWORD = "test-only-final-creation-password";

  @RegisterExtension
  final AccountPostgresIntegrationFixture.ForkDatabaseCases databases =
      new AccountPostgresIntegrationFixture.ForkDatabaseCases();

  @Test
  void downstreamBootstrapRefusalRollsBackActualIdentityAndTenantGenerationTogether()
      throws Exception {
    var dataSource = creationDatabase();
    var actual = DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    var manager = new DataSourceTransactionManager(dataSource);
    var dsl = mock(DSLContext.class);
    doAnswer(
            invocation -> {
              actual.connection(invocation.<ConnectionRunnable>getArgument(0));
              return null;
            })
        .when(dsl)
        .connection(any(ConnectionRunnable.class));

    UUID operation = UUID.randomUUID(), request = UUID.randomUUID(), gdRequest = UUID.randomUUID();
    UUID gdOperation = UUID.randomUUID(), account = UUID.randomUUID(), tenant = UUID.randomUUID();
    UUID issuanceId = UUID.randomUUID(), jti = UUID.randomUUID(), recentId = UUID.randomUUID();
    String gdDigest =
        GameTenantCreationDigest.requestDigest("dev", gdRequest, "rollback", "name", null);
    var receipt =
        new FreshTenantCreationEvidence(
            1,
            "dev",
            gdRequest,
            gdOperation,
            gdDigest,
            tenant,
            1L,
            "rollback",
            "NEW_GAME_ROW",
            GameTenantCreationDigest.evidenceDigest(
                "dev", gdRequest, gdOperation, gdDigest, tenant, 1L, "rollback", "NEW_GAME_ROW"));
    String authorization = "sha256:" + "a".repeat(64);
    var binding =
        new GameTenantCreationOriginalOutcomeEvidence.Binding(
            "dev", gdRequest, operation, account, gdDigest, authorization);
    var evidence =
        new GameTenantCreationOriginalOutcomeEvidence(
            1,
            binding,
            GameTenantCreationOriginalOutcomeEvidence.Outcome.CREATED,
            Optional.of(receipt));
    var terminal = mock(VerifiedTerminal.class);
    when(terminal.binding()).thenReturn(binding);
    when(terminal.evidence()).thenReturn(evidence);
    var intent = mock(OriginalIntent.class);
    when(intent.creationOperationId()).thenReturn(operation);
    when(intent.requestId()).thenReturn(request);
    when(intent.initiatingAccountId()).thenReturn(account);
    when(intent.recentReauthenticationEvidenceId()).thenReturn(recentId);
    when(intent.requestPayload()).thenReturn(new byte[] {1});
    when(intent.requestDigest()).thenReturn("sha256:" + "b".repeat(64));
    when(intent.sourceGameTenantKey()).thenReturn("rollback");
    var intents = mock(AccountTenantCreationIntentRepository.class);
    when(intents.readOriginal(operation)).thenReturn(Optional.of(intent));
    var admitted = mock(Admitted.class);
    var admission =
        new AccountTenantCreationAdmissionBinding(
            request,
            operation,
            issuanceId,
            account,
            "dev",
            gdRequest,
            gdDigest,
            "sha256:" + "b".repeat(64),
            "c".repeat(64),
            recentId,
            "d".repeat(64),
            2000000000000L,
            1900000000000L,
            1899999900000L,
            1899999990000L,
            1900086390000L);
    byte[] admissionPayload = admission.canonicalReceipt();
    when(admitted.binding()).thenReturn(admission);
    when(admitted.receiptPayload()).thenReturn(admissionPayload);
    when(admitted.receiptDigest()).thenReturn("admission");
    var admissions = mock(AccountTenantCreationAdmissionRepository.class);
    when(admissions.readAdmitted(operation)).thenReturn(Optional.of(admitted));
    var holder = mock(AccountTenantCreationSourceOrderBinding.class);
    when(holder.intentPayload()).thenReturn(new byte[] {1});
    when(holder.intentDigest()).thenReturn("sha256:" + "b".repeat(64));
    when(holder.admissionPayload()).thenReturn(admissionPayload);
    when(holder.admissionDigest()).thenReturn("admission");
    when(holder.outcomeBinding()).thenReturn(binding);
    when(holder.creationOperationId()).thenReturn(operation);
    when(holder.authorizationDigest()).thenReturn(authorization);
    when(holder.canonicalBytes()).thenReturn(new byte[] {2});
    var orders = mock(AccountTenantCreationSourceOrderRepository.class);
    when(orders.readOriginal(operation)).thenReturn(Optional.of(holder));
    when(orders.lockOriginalForCompletionLocked(any(), any(), any())).thenReturn(holder);
    Record row = mock(Record.class);
    when(row.get("authorization_scope", String.class)).thenReturn("ACCOUNT");
    when(row.get("operation_id", UUID.class)).thenReturn(issuanceId);
    when(row.get("account_uuid", UUID.class)).thenReturn(account);
    when(row.get("token_jti", UUID.class)).thenReturn(jti);
    when(row.get("token_hash", String.class)).thenReturn("d".repeat(64));
    when(row.get("issued_at_epoch_second", Long.class)).thenReturn(1L);
    when(row.get("expires_at_epoch_second", Long.class)).thenReturn(1900000000L);
    when(row.get("recovery_expires_at", java.time.OffsetDateTime.class))
        .thenReturn(Instant.EPOCH.atOffset(ZoneOffset.UTC));
    byte[] signer =
        AccountControlUiAuthority.canonical(
            Map.of("kid", "kid", "publicKeyFingerprint", "fingerprint"));
    when(row.get("signer_receipt", byte[].class)).thenReturn(signer);
    when(row.get("claims_payload", byte[].class)).thenReturn(new byte[] {3});
    var issuance = new AccountControlUiIssuanceRepository.Stored(row);
    var issuances = mock(AccountControlUiIssuanceRepository.class);
    when(issuances.decodeStored(row)).thenReturn(issuance);
    when(dsl.fetchOne(
            "SELECT * FROM account_control_ui_issuance_operations WHERE operation_id = ?",
            issuanceId))
        .thenReturn(row);
    // This rollback test controls the original owner inputs; only the constituent identity and
    // generation writes are physical. Keep the new original-expiry observation live as well.
    var recentEvidence = mock(AccountRecentReauthenticationRepository.class);
    var retainedRecent = mock(AccountRecentReauthenticationEvidence.class);
    when(retainedRecent.evidenceId()).thenReturn(recentId);
    when(retainedRecent.accountId()).thenReturn(account);
    when(retainedRecent.purpose()).thenReturn(AccountRecentReauthenticationPolicy.PURPOSE);
    when(retainedRecent.creationOperationId()).thenReturn(operation);
    when(retainedRecent.issuedAt()).thenReturn(Instant.ofEpochMilli(1899999900000L));
    when(retainedRecent.recentAgeSeconds()).thenReturn(300L);
    when(retainedRecent.maxClockSkewSeconds()).thenReturn(30L);
    when(recentEvidence.findByCreationOperation(operation)).thenReturn(Optional.of(retainedRecent));
    Record ownerClock = mock(Record.class);
    when(ownerClock.get("observed_at", OffsetDateTime.class))
        .thenReturn(Instant.ofEpochMilli(1899999900001L).atOffset(ZoneOffset.UTC));
    when(dsl.fetchOne("SELECT clock_timestamp() AS observed_at")).thenReturn(ownerClock);
    var actors = mock(AccountControlUiActorService.class);
    when(actors.readAcceptedSignerKey("kid"))
        .thenAnswer(invocation -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          return new AccountControlUiActorService.AcceptedSignerKey("kid", "fingerprint");
        });
    var captured = mock(AccountTenantCreationOwnerSourceCapture.Captured.class);
    when(captured.originalClaims()).thenReturn(issuance.claims);
    when(captured.originalSignerReceipt()).thenReturn(signer);
    when(captured.issuanceOperationId()).thenReturn(issuanceId);
    when(captured.tokenJti()).thenReturn(jti);
    when(captured.tokenHash()).thenReturn("d".repeat(64));
    when(captured.sources()).thenReturn(List.of());
    var capture = mock(AccountTenantCreationOwnerSourceCapture.class);
    when(capture.captureLocked(any(), any(), any(), any())).thenReturn(captured);
    var transaction = mock(Record.class);
    when(transaction.get("owner_transaction", String.class)).thenReturn("transaction");
    when(dsl.fetchOne("SELECT txid_current()::text AS owner_transaction")).thenReturn(transaction);
    var bootstrap = mock(AccountTenantCreationBootstrapService.class);
    when(bootstrap.bootstrapForCompletion(any(), any()))
        .thenAnswer(invocation -> {
          assertThat(actual.fetchCount(DSL.table("account_fresh_tenant_identity_associations")))
              .isEqualTo(1);
          assertThat(
                  actual.fetchCount(
                      DSL.table("account_authority_generations"),
                      DSL.field("tenant_uuid").eq(tenant)))
              .isEqualTo(1);
          throw new IllegalStateException("Controlled downstream bootstrap refusal");
        });
    var owner =
        new AccountTenantCreationCompletionOwner(
            dsl,
            intents,
            admissions,
            orders,
            issuances,
            actors,
            capture,
            new FreshTenantIdentityAssociationRepository(actual, "dev"),
            new AccountAuthorityGenerationRepository(actual),
            bootstrap,
            mock(IndividualCreatorPartyRepository.class),
            mock(AccountInitialTenantBillingOwnerRepository.class),
            mock(AccountRecentReauthenticationService.class),
            recentEvidence,
            mock(AccountAuditOutboxRepository.class),
            manager);
    assertThatThrownBy(() ->
            owner.complete(
                operation,
                terminal,
                mock(CapturedEnvironmentBoundary.class),
                mock(AccountRecentReauthenticationEvidence.class)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Controlled downstream bootstrap refusal");
    assertThat(actual.fetchCount(DSL.table("account_fresh_tenant_identity_associations"))).isZero();
    assertThat(actual.fetchCount(DSL.table("account_canonical_tenant_identity_claims"))).isZero();
    assertThat(
            actual.fetchCount(
                DSL.table("account_authority_generations"), DSL.field("tenant_uuid").eq(tenant)))
        .isZero();
    assertThat(actual.fetchCount(DSL.table("account_tenant_creation_completions"))).isZero();
  }

  @Test
  void devNonpaidCompletionRejectsMismatchedSnapshotAndRollsBackAllOwnerWrites() {
    StorageContext c = storageContext();
    var fixture = storageFixture(c, c.account(), UUID.randomUUID(), "playable-dev");
    var assembled = assembleStoredOwner(c, fixture, new AccountAuditOutboxRepository(c.dsl));
    UUID operationId = fixture.intent.creationOperationId();
    var identities = new FreshTenantIdentityAssociationRepository(c.dsl, "playable-dev");
    var generations = new AccountAuthorityGenerationRepository(c.dsl);
    var authorityOutbox = new AccountAuthorityOutboxRepository(c.dsl);
    var entitlementOutbox = new AccountTenantEntitlementOutboxRepository(c.dsl);
    var authorityEvents =
        new AccountTenantAuthorityEventRepository(
            c.dsl, authorityOutbox, entitlementOutbox, identities, generations);
    var demos =
        new AccountDemoTenantEntitlementRepository(
            c.dsl, identities, generations, entitlementOutbox, authorityEvents);
    var policy =
        new AccountDevNonpaidCompletionPolicy(
                true,
                "playable-dev",
                new DemoTenantEntitlementRequest.Quotas(2, 1, 1024),
                2,
                demos,
                new AccountCapacityRefusalBudgetRepository(c.dsl))
            .operation(UUID.randomUUID(), operationId);
    assertThat(
            assembled.dispatches.claim(
                assembled.prepared, assembled.environment, assembled.recent, policy))
        .isPresent();
    String policyQuery =
        "SELECT * FROM account_dev_nonpaid_tenant_creation_policies WHERE creation_operation_id = ?";
    String dispatchQuery =
        "SELECT * FROM account_tenant_creation_dispatch_intents WHERE creation_operation_id = ?";
    var retainedPolicy = c.dsl.fetchSingle(policyQuery, operationId);
    var retainedDispatch = c.dsl.fetchSingle(dispatchQuery, operationId);
    int auditCount = c.dsl.fetchCount(DSL.table("account_audit_outbox"));

    // The real policy provisions and validates its own durable entitlement and receipts.
    // Inject only a bad returned snapshot identity; the real completion owner computes
    // consistent result/audit bytes and digests from that field.
    var mismatched = spy(policy);
    doAnswer(
            invocation -> {
              var actual = (DemoTenantEntitlementSnapshot) invocation.callRealMethod();
              assertThat(actual.snapshotIdentity()).isEqualTo(actual.eventDigest());
              var changed = spy(actual);
              String other = "sha256:" + "a".repeat(64);
              if (other.equals(actual.eventDigest())) other = "sha256:" + "b".repeat(64);
              when(changed.snapshotIdentity()).thenReturn(other);
              return changed;
            })
        .when(mismatched)
        .provision(any(), any(), any());
    assertThatThrownBy(() ->
            assembled.owner.completeDevNonpaid(
                operationId,
                assembled.terminal,
                assembled.environment,
                assembled.recent,
                mismatched))
        .satisfies(failure -> {
          Throwable root = failure;
          while (root.getCause() != null) root = root.getCause();
          assertThat(root).isInstanceOf(java.sql.SQLException.class);
          assertThat(((java.sql.SQLException) root).getSQLState()).isEqualTo("23514");
          assertThat(root)
              .hasMessageContaining(
                  "Dev nonpaid completion lacks exact atomic original and policy receipts");
        });
    assertAtomicRows(c, 0);
    for (String table :
        List.of(
            "account_dev_nonpaid_tenant_creation_completions",
            "account_demo_tenant_entitlement_operations",
            "account_demo_tenant_entitlements",
            "account_capacity_origin_refusal_budget",
            "account_recent_reauthentication_consumptions",
            "account_tenant_creation_source_order_settlements")) {
      assertThat(c.dsl.fetchCount(DSL.table(table))).as(table).isZero();
    }
    assertThat(c.dsl.fetchCount(DSL.table("account_audit_outbox"))).isEqualTo(auditCount);
    assertThat(c.dsl.fetchSingle(policyQuery, operationId)).isEqualTo(retainedPolicy);
    assertThat(c.dsl.fetchSingle(dispatchQuery, operationId)).isEqualTo(retainedDispatch);

    // Positive control: the same original claim and unmodified owner-produced identity,
    // without another send or a different policy.
    var completed =
        assembled.owner.completeDevNonpaid(
            operationId, assembled.terminal, assembled.environment, assembled.recent, policy);
    assertThat(completed.state()).isEqualTo(AccountTenantCreationCompletionOwner.State.COMPLETED);
    var row =
        c.dsl.fetchSingle(
            """
            SELECT completion.result_payload, completion.result_digest,
              demo.event_digest,
              convert_from(completion.result_payload, 'UTF8')::jsonb->>'entitlementEventDigest' AS event,
              convert_from(completion.result_payload, 'UTF8')::jsonb->>'entitlementSnapshotIdentity' AS snapshot
            FROM account_dev_nonpaid_tenant_creation_completions completion
            JOIN account_demo_tenant_entitlements demo USING (tenant_uuid)
            WHERE completion.creation_operation_id = ?
            """,
            operationId);
    assertThat(row.get("result_payload", byte[].class)).isEqualTo(completed.payload());
    assertThat(row.get("result_digest", String.class)).isEqualTo(completed.digest());
    assertThat(row.get("event", String.class)).isEqualTo(row.get("event_digest", String.class));
    assertThat(row.get("snapshot", String.class)).isEqualTo(row.get("event_digest", String.class));
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_capacity_usage"))).isEqualTo(2);
    assertThat(c.dsl.fetchCount(DSL.table("account_initial_tenant_billing_owner_operations")))
        .isZero();
    assertThat(c.dsl.fetchCount(DSL.table("account_recent_reauthentication_consumptions")))
        .isEqualTo(1);
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_source_order_settlements")))
        .isEqualTo(1);
    assertThat(c.dsl.fetchCount(DSL.table("account_dev_nonpaid_tenant_creation_completions")))
        .isEqualTo(1);
    verifyDraftOperatorStorage(c, assembled.terminal.evidence(), completed.digest());
  }

  // Exercise the folded V1054 guard against the actual completed tenant above. Only the
  // selected issuance/source observations are controlled, as in the surrounding storage fixture.
  private static void verifyDraftOperatorStorage(
      StorageContext c, GameTenantCreationOriginalOutcomeEvidence birth, String completionDigest) {
    var original =
        new DevInitialDraftCreationRequest(
            UUID.randomUUID(),
            UUID.randomUUID(),
            birth.binding(),
            birth.receipt().orElseThrow(),
            completionDigest,
            "Initial Draft",
            UUID.randomUUID(),
            "dev-tenant",
            "two-room",
            "Two Room");
    var action = original.action();
    var source =
        controlled(
            SourceKind.ACCOUNT, action.actorAccountId().toString(), "test controlled source");
    seedSerializationRows(c, List.of(source));
    byte[] authority =
        AccountControlUiAuthority.canonical(
            Map.of(
                "schemaVersion", 1,
                "accountId", action.actorAccountId().toString(),
                "tenantId", action.tenantId().toString(),
                "sources", List.of(Base64.getEncoder().encodeToString(source.canonicalBytes()))));
    UUID issuance = UUID.randomUUID(), jti = UUID.randomUUID();
    long issued = Instant.now().getEpochSecond();
    byte[] retained = "test-only selected issuance".getBytes(StandardCharsets.UTF_8);
    c.tx(() -> {
      c.dsl.execute(
          """
          INSERT INTO account_control_ui_issuance_operations
              (request_id, operation_id, token_jti, account_uuid, tenant_uuid, authorization_scope,
               caller_workload, caller_context_id, request_mac_key_id, request_digest, claims_payload,
               source_payload, bundle_payload, signer_receipt, issued_at_epoch_second,
               expires_at_epoch_second, registry_cleanup_deadline_epoch_millis, recovery_expires_at, status)
          VALUES (?, ?, ?, ?, ?, 'TENANT', 'spiffe://test-only/control-ui', ?, 'test-mac', ?,
                  ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, 'PREPARED')
          """,
          UUID.randomUUID(),
          issuance,
          jti,
          action.actorAccountId(),
          action.tenantId(),
          UUID.randomUUID(),
          "c".repeat(64),
          retained,
          authority,
          retained,
          retained,
          issued,
          issued + 300,
          (issued + 600) * 1000,
          OffsetDateTime.ofInstant(Instant.ofEpochSecond(issued + 60), ZoneOffset.UTC));
      c.dsl.execute(
          "UPDATE account_control_ui_issuance_operations SET status = 'CANDIDATE', token_hash = ?,"
              + " pending_registry = ?, active_registry = ? WHERE operation_id = ?",
          AccountControlUiCoordination.digest(
              "SHA-256", issuance.toString().getBytes(StandardCharsets.UTF_8)),
          retained,
          retained,
          issuance);
      c.dsl.execute(
          "INSERT INTO account_control_ui_response_envelopes"
              + " (operation_id, encrypted_response, owner_binding, recovery_expires_at)"
              + " SELECT operation_id, ?, ?, recovery_expires_at"
              + " FROM account_control_ui_issuance_operations WHERE operation_id = ?",
          retained,
          retained,
          issuance);
      c.dsl.execute(
          "UPDATE account_control_ui_issuance_operations SET status = 'COMMITTED',"
              + " pending_receipt = ?, committed_at = CURRENT_TIMESTAMP WHERE operation_id = ?",
          retained,
          issuance);
      return null;
    });

    byte[] canonical = original.canonicalBytes();
    byte[] obsolete = canonical.clone();
    // Change only the final ASCII byte of the exact length-framed request domain.
    assertThat(obsolete[40]).isEqualTo((byte) '2');
    obsolete[40] = (byte) '1';
    var obsoleteAction =
        new DevOperatorAction(
            action.kind(),
            action.operatorOperationId(),
            action.targetOperationId(),
            action.tenantCreationOperationId(),
            action.tenantId(),
            action.actorAccountId(),
            null,
            null,
            action.tenantCreationReceiptDigest(),
            DevOperatorAction.sha256(obsolete));
    assertThatThrownBy(
            () -> insertDraftOperatorStorage(c, obsoleteAction, obsolete, jti, authority, source))
        .satisfies(failure -> {
          Throwable root = failure;
          while (root.getCause() != null) root = root.getCause();
          assertThat(root).isInstanceOf(java.sql.SQLException.class);
          assertThat(((java.sql.SQLException) root).getSQLState()).isEqualTo("23514");
          assertThat(root).hasMessageContaining("Developer operation lacks exact current source");
        });
    assertThat(c.dsl.fetchCount(DSL.table("account_dev_operator_operations"))).isZero();
    assertThat(c.dsl.fetchCount(DSL.table("account_dev_operator_sources"))).isZero();

    // Same committed tenant, issuance and original IDs, with genuine current request/action/grant
    // bytes. The full source vector has to commit in the same SQL transaction.
    insertDraftOperatorStorage(c, action, canonical, jti, authority, source);
    assertThat(c.dsl.fetchCount(DSL.table("account_dev_operator_operations"))).isEqualTo(1);
    assertThat(c.dsl.fetchCount(DSL.table("account_dev_operator_sources"))).isEqualTo(1);
  }

  private static void insertDraftOperatorStorage(
      StorageContext c,
      DevOperatorAction action,
      byte[] request,
      UUID jti,
      byte[] authority,
      SourceEvidence source) {
    c.tx(() -> {
      var grant =
          new DevOperatorGrant(
              action,
              jti,
              DevOperatorAction.sha256(authority),
              System.currentTimeMillis() + 20_000L);
      assertThat(
              c.dsl.execute(
                  """
                  INSERT INTO account_dev_operator_operations
                      (operator_operation_id, kind, target_operation_id, tenant_creation_operation_id,
                       tenant_uuid, actor_account_uuid, target_account_uuid, target_version_uuid,
                       tenant_creation_receipt_digest, request_digest, action_bytes, action_digest,
                       canonical_request, owner_request, token_jti, authority_payload, authority_digest,
                       valid_before_epoch_millis, grant_bytes, grant_digest)
                  VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                  """,
                  action.operatorOperationId(),
                  action.kind().name(),
                  action.targetOperationId(),
                  action.tenantCreationOperationId(),
                  action.tenantId(),
                  action.actorAccountId(),
                  action.targetAccountId(),
                  action.targetVersionId(),
                  action.tenantCreationReceiptDigest(),
                  action.requestDigest(),
                  action.canonicalBytes(),
                  action.digest(),
                  request,
                  request,
                  jti,
                  authority,
                  grant.authorityDigest(),
                  grant.validBeforeEpochMillis(),
                  grant.canonicalBytes(),
                  grant.digest()))
          .isEqualTo(1);
      assertThat(
              c.dsl.execute(
                  "INSERT INTO account_dev_operator_sources (operator_operation_id, source_key, source_evidence) VALUES (?, ?, ?)",
                  action.operatorOperationId(),
                  source.key(),
                  source.canonicalBytes()))
          .isEqualTo(1);
      return null;
    });
  }

  @Test
  void fullStoredOwnerCompletionCommitsAllReceiptsAndExactReplayWithoutReconsumption() {
    StorageContext c = storageContext();
    var fixture = storageFixture(c);
    var audit = new AccountAuditOutboxRepository(c.dsl);
    var assembled = assembleStoredOwner(c, fixture, audit);
    var result =
        assembled.owner.complete(
            fixture.intent.creationOperationId(),
            assembled.terminal,
            assembled.environment,
            assembled.recent);
    assertAtomicRows(c, 1);
    assertThat(c.dsl.fetchCount(DSL.table("account_recent_reauthentication_consumptions")))
        .isEqualTo(1);
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_source_order_settlements")))
        .isEqualTo(1);
    String initialXmin =
        Objects.requireNonNull(
                c.dsl.fetchOne(
                    "SELECT xmin::text AS xmin FROM account_tenant_creation_completions WHERE creation_operation_id = ?",
                    fixture.intent.creationOperationId()))
            .get("xmin", String.class);
    var replay =
        assembled.owner.complete(
            fixture.intent.creationOperationId(),
            assembled.terminal,
            assembled.environment,
            assembled.recent);
    assertThat(replay.payload()).isEqualTo(result.payload());
    assertThat(replay.digest()).isEqualTo(result.digest());
    assertAtomicRows(c, 1);
    assertThat(c.dsl.fetchCount(DSL.table("account_recent_reauthentication_consumptions")))
        .isEqualTo(1);
    assertThat(
            Objects.requireNonNull(
                    c.dsl.fetchOne(
                        "SELECT xmin::text AS xmin FROM account_tenant_creation_completions WHERE creation_operation_id = ?",
                        fixture.intent.creationOperationId()))
                .get("xmin", String.class))
        .isEqualTo(initialXmin);
    assertThat(c.dsl.fetchCount(DSL.table("account_audit_outbox"))).isEqualTo(2);
  }

  @Test
  void capacityOwnerPersistenceFinalizesOneOriginalReservationAndUsageExactlyOnce() {
    var f = capacityPersistenceFixture();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var recovery =
        new net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker(
            f.owner,
            f.context.dsl,
            (request, reservation, deadline) -> {
              calls.incrementAndGet();
              return capacityObservation(
                  request,
                  reservation,
                  net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                      .Disposition.COMMITTED);
            },
            java.time.Clock.systemUTC());
    var result =
        recovery.reconcile(
            f.request,
            net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                .NoCommitAction.RELEASE);
    assertThat(result.reservationId()).isEqualTo(f.initial.reservationId());
    assertThat(result.state())
        .isEqualTo(
            net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State.FINALIZED);
    assertThat(
            recovery.reconcile(
                f.request,
                net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                    .NoCommitAction.RELEASE))
        .isEqualTo(result);
    assertThat(calls).hasValue(1);
    assertThat(
            Objects.requireNonNull(
                    f.context.dsl.fetchOne(
                        "SELECT held_units, used_units FROM account_tenant_capacity_usage WHERE tenant_uuid = ? AND owner_service = 'world-management-service'",
                        f.request.identity().tenantId()))
                .get("held_units", Long.class))
        .isZero();
    assertThat(
            Objects.requireNonNull(
                    f.context.dsl.fetchOne(
                        "SELECT used_units FROM account_tenant_capacity_usage WHERE tenant_uuid = ? AND owner_service = 'world-management-service'",
                        f.request.identity().tenantId()))
                .get("used_units", Long.class))
        .isEqualTo(17);
  }

  @Test
  void overlappingRecoveryCallsCannotInvalidateTheSameWorkersLiveClaim() throws Exception {
    var f = capacityPersistenceFixture();
    var next =
        new TenantCapacityAdmission.Request(
                f.request.identity(),
                UUID.randomUUID(),
                f.request.capacityRearmFence() + 1,
                f.request.targetNamespace(),
                f.request.context(),
                f.request.operation(),
                f.request.priorShape(),
                f.request.requestedShape(),
                f.request.evidence(),
                f.request.capacityDelta(),
                null)
            .withDigest();
    var readStarted = new CountDownLatch(1);
    var resumeRead = new CountDownLatch(1);
    var calls = new AtomicInteger();
    var secondWorkerCalls = new AtomicInteger();
    var recoveryClock = Clock.fixed(f.request.evidence().evaluatedAt(), ZoneOffset.UTC);
    var recovery =
        new AccountTenantCapacityRecoveryWorker(
            f.owner,
            f.context.dsl,
            (request, reservation, deadline) -> {
              if (calls.incrementAndGet() == 1) {
                readStarted.countDown();
                try {
                  assertThat(resumeRead.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError("Interrupted while waiting to resume read", interrupted);
                }
              }
              return capacityObservation(
                  request, reservation, AccountTenantCapacityRecoveryWorker.Disposition.COMMITTED);
            },
            recoveryClock);
    var secondWorker =
        new AccountTenantCapacityRecoveryWorker(
            f.owner,
            f.context.dsl,
            (request, reservation, deadline) -> {
              secondWorkerCalls.incrementAndGet();
              return capacityObservation(
                  request, reservation, AccountTenantCapacityRecoveryWorker.Disposition.COMMITTED);
            },
            recoveryClock);
    var action = AccountTenantCapacityRecoveryWorker.NoCommitAction.RELEASE;
    try (var executor = Executors.newSingleThreadExecutor()) {
      var pending = executor.submit(() -> recovery.reconcile(f.request, action));
      try {
        assertThat(readStarted.await(10, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> recovery.reconcile(f.request, action))
            .hasMessage("ENTITLEMENT_UNAVAILABLE");
        assertThatThrownBy(() -> recovery.rearm(f.request, next))
            .hasMessage("ENTITLEMENT_UNAVAILABLE");
        assertThatThrownBy(() -> secondWorker.reconcile(f.request, action))
            .hasMessage("ENTITLEMENT_UNAVAILABLE");
        assertThatThrownBy(() -> secondWorker.rearm(f.request, next))
            .hasMessage("ENTITLEMENT_UNAVAILABLE");
        assertThat(calls).hasValue(1);
        assertThat(secondWorkerCalls).hasValue(0);
      } finally {
        resumeRead.countDown();
      }
      var result = pending.get(10, TimeUnit.SECONDS);
      assertThat(result.state()).isEqualTo(TenantCapacityAdmission.State.FINALIZED);
      assertThat(recovery.reconcile(f.request, action)).isEqualTo(result);
      assertThat(calls).hasValue(1);
      assertThat(secondWorkerCalls).hasValue(0);
    }
  }

  @Test
  void capacityIndeterminateReadbackCannotReleaseAndTerminalNoCommitReleasesSameHold() {
    var f = capacityPersistenceFixture();
    var disposition =
        new java.util.concurrent.atomic.AtomicReference<>(
            net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                .Disposition.INDETERMINATE);
    var recovery =
        new net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker(
            f.owner,
            f.context.dsl,
            (request, reservation, deadline) ->
                capacityObservation(request, reservation, disposition.get()),
            java.time.Clock.systemUTC());
    assertThat(
            recovery.reconcile(
                f.request,
                net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                    .NoCommitAction.RELEASE))
        .isEqualTo(f.initial);
    assertThat(
            Objects.requireNonNull(
                    f.context.dsl.fetchOne(
                        "SELECT held_units FROM account_tenant_capacity_usage WHERE tenant_uuid = ? AND owner_service = 'world-management-service'",
                        f.request.identity().tenantId()))
                .get("held_units", Long.class))
        .isEqualTo(17);
    // This is controlled source/claim proof, not production selected-owner CAS qualification.
    disposition.set(
        net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
            .Disposition.NOT_EXECUTED_AFTER_AUTHORIZATION);
    var released =
        recovery.reconcile(
            f.request,
            net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                .NoCommitAction.RELEASE);
    assertThat(released.state())
        .isEqualTo(
            net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State.RELEASED);
    assertThat(released.reservationId()).isEqualTo(f.initial.reservationId());
    assertThat(released.reservationFence()).isEqualTo(f.initial.reservationFence() + 1);
    assertThat(
            recovery.reconcile(
                f.request,
                net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                    .NoCommitAction.RELEASE))
        .isEqualTo(released);
    assertThat(
            Objects.requireNonNull(
                    f.context.dsl.fetchOne(
                        "SELECT held_units, used_units FROM account_tenant_capacity_usage WHERE tenant_uuid = ? AND owner_service = 'world-management-service'",
                        f.request.identity().tenantId()))
                .get("held_units", Long.class))
        .isZero();
    assertThat(f.context.dsl.fetchCount(DSL.table("account_tenant_capacity_reservations")))
        .isEqualTo(1);
  }

  @Test
  void capacityChangedAttemptConflictsWithoutUsageMutationAndIncompleteLedgerCannotBeSeeded() {
    var f = capacityPersistenceFixture();
    var changed =
        new net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request(
                f.request.identity(),
                UUID.randomUUID(),
                f.request.capacityRearmFence(),
                f.request.targetNamespace(),
                f.request.context(),
                f.request.operation(),
                f.request.priorShape(),
                f.request.requestedShape(),
                f.request.evidence(),
                f.request.capacityDelta(),
                null)
            .withDigest();
    assertThatThrownBy(() ->
            f.context.transaction.execute(
                status -> f.repository.exact(changed, f.repository.find(changed.identity()))))
        .hasMessage("IDEMPOTENCY_CONFLICT");
    assertThatThrownBy(() ->
            f.context.transaction.executeWithoutResult(status ->
                f.context.dsl.execute(
                    "UPDATE account_tenant_capacity_usage SET held_units = held_units + 1, usage_revision = usage_revision + 1 WHERE tenant_uuid = ? AND owner_service = 'world-management-service'",
                    f.request.identity().tenantId())))
        .isInstanceOf(RuntimeException.class);
    assertThat(
            Objects.requireNonNull(
                    f.context.dsl.fetchOne(
                        "SELECT held_units FROM account_tenant_capacity_usage WHERE tenant_uuid = ? AND owner_service = 'world-management-service'",
                        f.request.identity().tenantId()))
                .get("held_units", Long.class))
        .isEqualTo(17);
    assertThat(f.context.dsl.fetchCount(DSL.table("account_tenant_capacity_reservations")))
        .isEqualTo(1);
  }

  @Test
  void boundedIndeterminateCapacityRecoveryQuarantinesTheOriginalCompleteHold() {
    var f = capacityPersistenceFixture();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var recovery =
        new net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker(
            f.owner,
            f.context.dsl,
            (request, reservation, deadline) -> {
              calls.incrementAndGet();
              throw new IllegalStateException("Controlled selected-owner unavailability");
            },
            java.time.Clock.systemUTC());
    net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result result =
        f.initial;
    for (int attempt = 0; attempt < 12; attempt++) {
      result =
          recovery.reconcile(
              f.request,
              net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                  .NoCommitAction.RELEASE);
      assertThat(result.reservationId()).isEqualTo(f.initial.reservationId());
      assertThat(result.reservationFence()).isEqualTo(f.initial.reservationFence());
    }
    assertThat(result.state())
        .isEqualTo(
            net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State
                .QUARANTINED_REQUIRES_AUTHORITY_REMEDIATION);
    assertThat(calls).hasValue(12);
    assertThat(
            recovery.reconcile(
                f.request,
                net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                    .NoCommitAction.RELEASE))
        .isEqualTo(result);
    assertThat(calls).hasValue(12);
    assertThat(f.context.dsl.fetchCount(DSL.table("account_tenant_capacity_recovery_evidence")))
        .isEqualTo(12);
    var usage =
        Objects.requireNonNull(
            f.context.dsl.fetchOne(
                "SELECT held_units, used_units FROM account_tenant_capacity_usage WHERE tenant_uuid = ? AND owner_service = 'world-management-service'",
                f.request.identity().tenantId()),
            "Capacity usage row is absent");
    assertThat(usage.get("held_units", Long.class)).isEqualTo(17);
    assertThat(usage.get("used_units", Long.class)).isZero();
    var retained =
        Objects.requireNonNull(
            f.context.dsl.fetchOne(
                "SELECT recovery_attempt_count, recovery_escalated_at, next_reconcile_at FROM account_tenant_capacity_reservations WHERE reservation_id = ?",
                result.reservationId()),
            "Capacity reservation row is absent");
    assertThat(retained.get("recovery_attempt_count", Integer.class)).isEqualTo(12);
    assertThat(retained.get("recovery_escalated_at")).isNotNull();
    assertThat(retained.get("next_reconcile_at")).isNull();
  }

  @Test
  void firstRecoveryAfterStoredDeadlineFinalizesPositiveAndQuarantinesOtherReads()
      throws Exception {
    var outcomes =
        List.of("positive", "negative", "indeterminate", "malformed", "unavailable", "late");
    var fixtures = outcomes.stream().map(ignored -> capacityPersistenceFixture()).toList();
    // All fixtures share one PostgreSQL clock: one bounded sleep covers every stored deadline.
    var latestDeadline =
        fixtures.stream()
            .map(f ->
                f.context
                    .dsl
                    .fetchSingle(
                        "SELECT reconcile_deadline FROM account_tenant_capacity_reservations")
                    .get(0, java.time.OffsetDateTime.class))
            .max(java.util.Comparator.naturalOrder())
            .orElseThrow();
    var waiterContext = fixtures.getFirst().context;
    var waiter = waiterContext.dsl;
    var retainedReservations =
        fixtures.stream()
            .map(AccountTenantCreationCompletionPostgresIntegrationTest::capacityReservationImage)
            .toList();
    assertThat(
            waiter
                .fetchSingle(
                    "SELECT ?::timestamptz - clock_timestamp() < interval '90 seconds'",
                    latestDeadline)
                .get(0, Boolean.class))
        .isTrue();
    // The timeout and the sleep share one transaction, so a database clock step cannot stall it.
    waiterContext.tx(() -> {
      waiter.execute("SET LOCAL statement_timeout = '100s'");
      return waiter.execute("SELECT pg_sleep_until(?::timestamptz)", latestDeadline);
    });
    for (int index = 0; index < outcomes.size(); index++) {
      String outcome = outcomes.get(index);
      boolean positive = outcome.equals("positive");
      var f = fixtures.get(index);
      assertThat(capacityReservationImage(f)).isEqualTo(retainedReservations.get(index));
      var observed =
          f.context
              .dsl
              .fetchSingle("SELECT clock_timestamp()")
              .get(0, java.time.OffsetDateTime.class)
              .toInstant();
      var now = new java.util.concurrent.atomic.AtomicReference<>(observed);
      var recoveryClock =
          new java.time.Clock() {
            @Override
            public java.time.ZoneId getZone() {
              return ZoneOffset.UTC;
            }

            @Override
            public java.time.Clock withZone(java.time.ZoneId zone) {
              return this;
            }

            @Override
            public Instant instant() {
              return now.get();
            }
          };
      var calls = new java.util.concurrent.atomic.AtomicInteger();
      var ownerObservation =
          new java.util.concurrent.atomic.AtomicReference<
              net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                  .Observation>();
      var recovery =
          new net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker(
              f.owner,
              f.context.dsl,
              (request, reservation, deadline) -> {
                calls.incrementAndGet();
                assertThat(deadline).isEqualTo(now.get().plusSeconds(5));
                if (outcome.equals("unavailable"))
                  throw new IllegalStateException("Controlled source unavailable");
                if (outcome.equals("late")) now.set(deadline);
                var disposition =
                    positive
                        ? net.firedevops.firemud.accountservice.service
                            .AccountTenantCapacityRecoveryWorker.Disposition.COMMITTED
                        : outcome.equals("negative")
                            ? net.firedevops.firemud.accountservice.service
                                .AccountTenantCapacityRecoveryWorker.Disposition
                                .NOT_EXECUTED_AFTER_AUTHORIZATION
                            : outcome.equals("indeterminate")
                                ? net.firedevops.firemud.accountservice.service
                                    .AccountTenantCapacityRecoveryWorker.Disposition.INDETERMINATE
                                : net.firedevops.firemud.accountservice.service
                                    .AccountTenantCapacityRecoveryWorker.Disposition.COMMITTED;
                var observation = capacityObservation(request, reservation, disposition);
                ownerObservation.set(observation);
                if (!outcome.equals("malformed")) return observation;
                return new net.firedevops.firemud.accountservice.service
                    .AccountTenantCapacityRecoveryWorker.Observation(
                    "spiffe://firemud/ns/prod/sa/wrong-owner",
                    observation.reservation(),
                    observation.canonicalAttemptPayload(),
                    observation.disposition(),
                    observation.proofId(),
                    observation.currentOwnerFence(),
                    observation.authoritativeStateDigest(),
                    observation.canonicalOwnerReadback());
              },
              recoveryClock);
      var result =
          recovery.reconcile(
              f.request,
              net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                  .NoCommitAction.RELEASE);
      assertThat(result.state())
          .as(outcome)
          .isEqualTo(
              positive
                  ? net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State
                      .FINALIZED
                  : net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State
                      .QUARANTINED_REQUIRES_AUTHORITY_REMEDIATION);
      assertThat(result.reservationId()).isEqualTo(f.initial.reservationId());
      assertThat(result.reservationFence()).isEqualTo(f.initial.reservationFence());
      assertThat(
              recovery.reconcile(
                  f.request,
                  net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                      .NoCommitAction.RELEASE))
          .isEqualTo(result);
      assertThat(calls).hasValue(1);
      var usage =
          f.context.dsl.fetchSingle(
              "SELECT held_units, used_units FROM account_tenant_capacity_usage WHERE tenant_uuid = ? AND owner_service = 'world-management-service'",
              f.request.identity().tenantId());
      assertThat(usage.get("held_units", Long.class)).isEqualTo(positive ? 0 : 17);
      assertThat(usage.get("used_units", Long.class)).isEqualTo(positive ? 17 : 0);
      var retained =
          f.context.dsl.fetchSingle(
              "SELECT admission_attempt_id, outcome, canonical_readback, readback_digest"
                  + " FROM account_tenant_capacity_recovery_evidence");
      if (positive) {
        // The late positive keeps its owner proof bound to the original attempt.
        assertThat(retained.get("admission_attempt_id", UUID.class))
            .isEqualTo(f.request.admissionAttemptId());
        assertThat(retained.get("outcome", String.class)).isEqualTo("COMMITTED");
        // Decode the stored v1 proof field by field and bind every field to the observation.
        byte[] proof = retained.get("canonical_readback", byte[].class);
        var expected = ownerObservation.get();
        var ascii = java.nio.charset.StandardCharsets.US_ASCII;
        var fields = lengthPrefixedFields(proof);
        assertThat(fields).hasSize(10);
        assertThat(new String(fields.get(0), ascii))
            .isEqualTo("account-capacity-owner-readback/v1");
        assertThat(fields.get(1)).isEqualTo(expected.canonicalAttemptPayload());
        assertThat(new String(fields.get(2), ascii))
            .isEqualTo(expected.reservation().reservationId().toString());
        assertThat(new String(fields.get(3), ascii))
            .isEqualTo(Long.toString(expected.reservation().reservationFence()));
        assertThat(new String(fields.get(4), ascii))
            .isEqualTo(expected.authenticatedOwnerWorkload());
        assertThat(new String(fields.get(5), ascii)).isEqualTo(expected.disposition().name());
        assertThat(new String(fields.get(6), ascii)).isEqualTo(expected.proofId().toString());
        assertThat(new String(fields.get(7), ascii))
            .isEqualTo(Long.toString(expected.currentOwnerFence()));
        assertThat(new String(fields.get(8), ascii)).isEqualTo(expected.authoritativeStateDigest());
        assertThat(fields.get(9)).isEqualTo(expected.canonicalOwnerReadback());
        // Separately, the stored digest is SHA-256 of the stored proof bytes.
        assertThat(retained.get("readback_digest", String.class))
            .isEqualTo(
                java.util.HexFormat.of()
                    .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(proof)));
        continue;
      }
      assertThat(retained.get("outcome", String.class))
          .isEqualTo("QUARANTINED_REQUIRES_AUTHORITY_REMEDIATION");
      assertThat(retained.get("canonical_readback")).isNull();
    }
  }

  private static String capacityReservationImage(CapacityPersistenceFixture fixture) {
    return fixture
        .context
        .dsl
        .fetchSingle(
            "SELECT jsonb_build_object('row', to_jsonb(reservation), 'xmin', reservation.xmin::text)::text AS image FROM account_tenant_capacity_reservations reservation WHERE reservation_id = ?",
            fixture.initial.reservationId())
        .get("image", String.class);
  }

  /** Splits a proof of {@code <decimal length>:<bytes>} fields, failing on any trailing data. */
  private static List<byte[]> lengthPrefixedFields(byte[] proof) {
    var fields = new java.util.ArrayList<byte[]>();
    int position = 0;
    while (position < proof.length) {
      int colon = position;
      while (proof[colon] != ':') colon++;
      int length =
          Integer.parseInt(
              new String(
                  proof, position, colon - position, java.nio.charset.StandardCharsets.US_ASCII));
      fields.add(java.util.Arrays.copyOfRange(proof, colon + 1, colon + 1 + length));
      position = colon + 1 + length;
    }
    assertThat(position).isEqualTo(proof.length);
    return fields;
  }

  /** Genuine same-transaction fresh creation; controlled entitlement and owner execution source. */
  private CapacityPersistenceFixture capacityPersistenceFixture() {
    StorageContext c = storageContext();
    var fixture = storageFixture(c);
    var assembled = assembleStoredOwner(c, fixture, new AccountAuditOutboxRepository(c.dsl));
    assembled.owner.complete(
        fixture.intent.creationOperationId(),
        assembled.terminal,
        assembled.environment,
        assembled.recent);
    UUID tenant = assembled.terminal.evidence().receipt().orElseThrow().canonicalTenantId();
    var base =
        net.firedevops.firemud.common.account.capacity.CapacityAdmissionTestFixture.worldRequest(
            17L);
    var repository =
        new net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository(c.dsl);
    var initial =
        c.transaction.execute(status -> {
          var now =
              net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository
                  .databaseNow(c.dsl);
          String json =
              new String(base.evidence().canonicalBytes(), java.nio.charset.StandardCharsets.UTF_8)
                  .replace(base.identity().tenantId().toString(), tenant.toString())
                  .replace(
                      net.firedevops.firemud.common.account.capacity.CapacityAdmissionTestFixture
                          .NOW
                          .toString(),
                      now.toString());
          var evidence =
              net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Evidence.parse(
                  json.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                  net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Owner
                      .WORLD_MANAGEMENT);
          var context =
              (net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.WorldContext)
                  base.context();
          var request =
              new net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request(
                      new net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission
                          .Identity(
                          tenant, base.identity().requestId(), base.identity().admissionId()),
                      base.admissionAttemptId(),
                      base.capacityRearmFence(),
                      base.targetNamespace(),
                      new net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission
                          .WorldContext(
                          tenant,
                          context.operationId(),
                          context.lifecycleId(),
                          context.gameInstanceId(),
                          context.ownerId(),
                          context.ownerFence()),
                      base.operation(),
                      base.priorShape(),
                      base.requestedShape(),
                      evidence,
                      base.capacityDelta(),
                      null)
                  .withDigest();
          // Controlled fixture evidence deliberately bypasses the absent World producer.
          // Production
          // has no route to perform this insertion and World admission remains unavailable.
          c.dsl.execute(
              "INSERT INTO account_tenant_capacity_evaluations (evaluation_identity, snapshot_identity, tenant_uuid, caller_workload, owner_service, canonical_evidence, evaluated_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz)",
              evidence.evaluationIdentity(),
              evidence.snapshotIdentity(),
              tenant,
              evidence.callerWorkload(),
              evidence.owner().service(),
              evidence.canonicalBytes(),
              net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.at(
                  evidence.evaluatedAt()),
              net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.at(
                  evidence.expiresAt()));
          var reservation =
              repository
                  .createWithLockedUsageIfQuotaAvailable(
                      request, repository.usage(request), evidence.expiresAt())
                  .orElseThrow();
          return Map.entry(request, reservation);
        });
    var owner =
        new net.firedevops.firemud.accountservice.service.AccountTenantCapacityOwner(
            c.dsl,
            c.accounts,
            mock(
                net.firedevops.firemud.accountservice.repository
                    .AccountCanonicalRuntimeMembershipSnapshotRepository.class),
            mock(
                net.firedevops.firemud.accountservice.repository
                    .AccountGameplayDelegationIssuanceRepository.class),
            mock(
                net.firedevops.firemud.accountservice.repository.AccountConnectScopeRepository
                    .class),
            c.manager,
            java.time.Clock.systemUTC(),
            "prod");
    return new CapacityPersistenceFixture(
        c, initial.getKey(), repository, owner, initial.getValue());
  }

  private static net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
          .Observation
      capacityObservation(
          net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request request,
          net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result reservation,
          net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
                  .Disposition
              disposition) {
    return new net.firedevops.firemud.accountservice.service.AccountTenantCapacityRecoveryWorker
        .Observation(
        request.evidence().callerWorkload(),
        reservation,
        net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest.preimage(request),
        disposition,
        request.admissionAttemptId(),
        7,
        "sha256:" + "e".repeat(64),
        "controlled-owner-readback".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
  }

  private record CapacityPersistenceFixture(
      StorageContext context,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request request,
      net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository repository,
      net.firedevops.firemud.accountservice.service.AccountTenantCapacityOwner owner,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result initial) {}

  @Test
  void expiredCreatedSettlesSharedSourceHoldWithoutAnyAccountCreatorCompletion() {
    StorageContext c = storageContext(15, 0);
    var fixture = storageFixture(c);
    var assembled = assembleStoredOwner(c, fixture, new AccountAuditOutboxRepository(c.dsl));
    var orders =
        new AccountTenantCreationSourceOrderRepository(
            c.dsl, new DraftAuthorizationFenceRepository(c.dsl));
    var holder =
        c.tx(() -> orders.readOriginal(fixture.intent.creationOperationId()).orElseThrow());
    var sourceOrders = new DraftAuthorizationFenceRepository(c.dsl);
    var change =
        new DraftAuthorizationFenceRepository.SourceChange(
            UUID.randomUUID(),
            holder.sources(),
            "waiting source change".getBytes(StandardCharsets.UTF_8));
    assertThat(c.tx(() -> sourceOrders.requestSourceChange(change))).isFalse();
    var originals = new LinkedHashMap<String, Result<Record>>();
    for (String table :
        List.of(
            "account_tenant_creation_original_intents",
            "account_tenant_creation_admission_requests",
            "account_tenant_creation_admissions",
            "account_tenant_creation_source_orders")) {
      originals.put(table, c.dsl.fetch("SELECT *, xmin::text AS original_xmin FROM " + table));
    }
    // Let the actual original policy deadline close. This neither rewrites owner time nor
    // disables immutable-row/expiry guards; the short policy is established before issuance.
    Instant cutoff =
        assembled
            .recent
            .issuedAt()
            .plusSeconds(
                assembled.recent.recentAgeSeconds() - assembled.recent.maxClockSkewSeconds());
    c.tx(() -> {
      c.dsl.execute("SET LOCAL statement_timeout = '20s'");
      return c.dsl.fetch(
          "SELECT pg_sleep(GREATEST(0.0, EXTRACT(EPOCH FROM (?::timestamptz - clock_timestamp()))))",
          OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC));
    });
    var historical =
        assembled.owner.complete(
            fixture.intent.creationOperationId(),
            assembled.terminal,
            assembled.environment,
            assembled.recent);
    assertThat(historical.state().name()).isEqualTo("CREATED_WITHOUT_ACCOUNT_COMPLETION");
    assertThat(historical.payload())
        .containsExactly(assembled.terminal.evidence().canonicalBytes());
    assertThat(historical.digest()).isEqualTo(assembled.terminal.evidence().evidenceDigest());
    assertThat(c.tx(() -> sourceOrders.sourceMutationPermitted(change))).isTrue();
    assertThat(c.tx(() -> orders.readPending(null, 10))).isEmpty();
    assertAtomicRows(c, 0);
    assertThat(c.dsl.fetchCount(DSL.table("account_recent_reauthentication_consumptions")))
        .isZero();
    assertThat(c.dsl.fetchCount(DSL.table("account_audit_outbox"))).isZero();
    var settled =
        c.dsl.fetch(
            "SELECT *, xmin::text AS settled_xmin FROM account_tenant_creation_source_order_settlements");
    assertThat(settled).hasSize(1);
    var replay =
        assembled.owner.complete(
            fixture.intent.creationOperationId(),
            assembled.terminal,
            assembled.environment,
            assembled.recent);
    assertThat(replay.state()).isEqualTo(historical.state());
    assertThat(replay.payload()).containsExactly(historical.payload());
    assertThat(replay.digest()).isEqualTo(historical.digest());
    assertThat(
            c.dsl.fetch(
                "SELECT *, xmin::text AS settled_xmin FROM account_tenant_creation_source_order_settlements"))
        .isEqualTo(settled);
    originals.forEach((table, rows) ->
        assertThat(c.dsl.fetch("SELECT *, xmin::text AS original_xmin FROM " + table))
            .as(table)
            .isEqualTo(rows));
    assertAtomicRows(c, 0);
    assertThat(c.dsl.fetchCount(DSL.table("account_recent_reauthentication_consumptions")))
        .isZero();
  }

  @Test
  void concurrentHistoricalSettlementBetweenSqlPhasesReturnsExactCommittedHistory()
      throws Exception {
    StorageContext c = storageContext(15, 0);
    var fixture = storageFixture(c);
    var initialPhaseCommitted = new CountDownLatch(1);
    var resumeFreshPhase = new CountDownLatch(1);
    var assembled =
        assembleStoredOwner(
            c,
            fixture,
            new AccountAuditOutboxRepository(c.dsl),
            () -> {
              initialPhaseCommitted.countDown();
              try {
                if (!resumeFreshPhase.await(30, TimeUnit.SECONDS)) {
                  throw new IllegalStateException("Completion phase release timed out");
                }
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Completion phase wait interrupted", interrupted);
              }
            });
    var executor = Executors.newSingleThreadExecutor();
    try {
      var pending =
          executor.submit(() ->
              assembled.owner.complete(
                  fixture.intent.creationOperationId(),
                  assembled.terminal,
                  assembled.environment,
                  assembled.recent));
      assertThat(initialPhaseCommitted.await(10, TimeUnit.SECONDS)).isTrue();
      awaitOriginalCutoff(c, assembled.recent);
      var historical =
          assembled.owner.complete(
              fixture.intent.creationOperationId(),
              assembled.terminal,
              assembled.environment,
              assembled.recent);
      var settlement =
          c.dsl.fetch(
              "SELECT *, xmin::text AS settled_xmin FROM account_tenant_creation_source_order_settlements");
      assertThat(settlement).hasSize(1);
      resumeFreshPhase.countDown();
      var resumed = pending.get(10, TimeUnit.SECONDS);

      assertThat(resumed.state())
          .isEqualTo(AccountTenantCreationCompletionOwner.State.CREATED_WITHOUT_ACCOUNT_COMPLETION);
      assertThat(resumed.state()).isEqualTo(historical.state());
      assertThat(resumed.payload()).containsExactly(historical.payload());
      assertThat(resumed.digest()).isEqualTo(historical.digest());
      assertThat(
              c.dsl.fetch(
                  "SELECT *, xmin::text AS settled_xmin FROM account_tenant_creation_source_order_settlements"))
          .isEqualTo(settlement);
      assertNoAccountCompletion(c, assembled);
    } finally {
      resumeFreshPhase.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void originalCutoffExpiringDuringSignerReadSettlesBeforeAnyFreshCreatorWrite() {
    StorageContext c = storageContext(15, 0);
    var fixture = storageFixture(c);
    var recent =
        c.tx(() ->
            c.evidenceRepository
                .findByCreationOperation(fixture.intent.creationOperationId())
                .orElseThrow());
    var crossedCutoffDuringSignerRead = new AtomicBoolean();
    var assembled =
        assembleStoredOwner(
            c,
            fixture,
            new AccountAuditOutboxRepository(c.dsl),
            () -> {
              awaitOriginalCutoff(c, recent);
              crossedCutoffDuringSignerRead.set(true);
            });

    var result =
        assembled.owner.complete(
            fixture.intent.creationOperationId(),
            assembled.terminal,
            assembled.environment,
            assembled.recent);

    assertThat(result.state())
        .isEqualTo(AccountTenantCreationCompletionOwner.State.CREATED_WITHOUT_ACCOUNT_COMPLETION);
    assertThat(result.payload()).containsExactly(assembled.terminal.evidence().canonicalBytes());
    assertThat(result.digest()).isEqualTo(assembled.terminal.evidence().evidenceDigest());
    assertThat(crossedCutoffDuringSignerRead).isTrue();
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_source_order_settlements")))
        .isEqualTo(1);
    assertNoAccountCompletion(c, assembled);
  }

  private static void awaitOriginalCutoff(
      StorageContext c, AccountRecentReauthenticationEvidence recent) {
    // Wait on the genuine database clock; immutable owner rows and clock functions stay intact.
    Instant cutoff =
        recent.issuedAt().plusSeconds(recent.recentAgeSeconds() - recent.maxClockSkewSeconds());
    c.tx(() -> {
      c.dsl.execute("SET LOCAL statement_timeout = '20s'");
      return c.dsl.fetch(
          "SELECT pg_sleep(GREATEST(0.0, EXTRACT(EPOCH FROM (?::timestamptz - clock_timestamp()))))",
          OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC));
    });
  }

  private static void assertNoAccountCompletion(StorageContext c, StoredOwner assembled) {
    assertAtomicRows(c, 0);
    for (String table :
        List.of(
            "account_canonical_tenant_identity_claims",
            "account_recent_reauthentication_consumptions",
            "account_audit_outbox")) {
      assertThat(c.dsl.fetchCount(DSL.table(table))).as(table).isZero();
    }
    assertThat(
            c.dsl.fetchCount(
                DSL.table("account_authority_generations"),
                DSL.field("scope_kind").in("TENANT", "MEMBERSHIP")))
        .isZero();
    org.mockito.Mockito.verifyNoInteractions(assembled.capture);
  }

  @Test
  void failureAfterActualOwnerReauthAndAuditWritesRollsBackEveryNewTenantConstituent() {
    StorageContext c = storageContext();
    var fixture = storageFixture(c);
    var audits = org.mockito.Mockito.spy(new AccountAuditOutboxRepository(c.dsl));
    org.mockito.Mockito.doAnswer(
            invocation -> {
              invocation.callRealMethod();
              assertAtomicRowsBeforeFinal(c);
              assertThat(
                      c.dsl.fetchCount(DSL.table("account_recent_reauthentication_consumptions")))
                  .isEqualTo(1);
              assertThat(c.dsl.fetchCount(DSL.table("account_audit_outbox"))).isEqualTo(2);
              throw new IllegalStateException(
                  "Controlled failure after actual final audit insertion");
            })
        .when(audits)
        .appendCanonicalTenant(
            any(),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.eq("ACCOUNT_TENANT_CREATION_COMPLETED"),
            org.mockito.ArgumentMatchers.anyString());
    var assembled = assembleStoredOwner(c, fixture, audits);
    assertThatThrownBy(() ->
            assembled.owner.complete(
                fixture.intent.creationOperationId(),
                assembled.terminal,
                assembled.environment,
                assembled.recent))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Controlled failure after actual final audit insertion");
    assertAtomicRows(c, 0);
    assertThat(c.dsl.fetchCount(DSL.table("account_recent_reauthentication_consumptions")))
        .isZero();
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_source_order_settlements")))
        .isZero();
    assertThat(c.dsl.fetchCount(DSL.table("account_audit_outbox"))).isZero();
    assertThat(
            c.dsl.fetchCount(
                DSL.table("account_authority_generations"),
                DSL.field("scope_kind").in("TENANT", "MEMBERSHIP")))
        .isZero();
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_source_orders"))).isEqualTo(1);
  }

  @Test
  void storedDispatchClaimIsIndependentlyReadBackAndCannotBeRecoveredAsAnotherSend() {
    StorageContext c = storageContext();
    var fixture = storageFixture(c);
    var assembled = assembleStoredOwner(c, fixture, new AccountAuditOutboxRepository(c.dsl));
    var first =
        assembled
            .dispatches
            .claim(assembled.prepared, assembled.environment, assembled.recent)
            .orElseThrow();
    Record row =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT *, xmin::text AS original_xmin FROM account_tenant_creation_dispatch_intents WHERE creation_operation_id = ?",
                fixture.intent.creationOperationId()));
    assertThat(row.get("dispatch_call_id", UUID.class)).isEqualTo(first.callId());
    assertThat(row.get("valid_before_epoch_millis", Long.class)).isEqualTo(first.validBefore());
    assertThat(row.get("authorization_binding_payload", byte[].class))
        .isEqualTo(assembled.prepared.sourceOrderBinding());
    // Discarding the first-send value models losing it before/after a send. No later claim renews
    // it.
    assertThat(
            assembled.dispatches.claim(assembled.prepared, assembled.environment, assembled.recent))
        .isEmpty();
    assertThat(assembled.dispatches.hasClaim(fixture.intent.creationOperationId())).isTrue();
    Record retained =
        Objects.requireNonNull(
            c.dsl.fetchOne(
                "SELECT *, xmin::text AS original_xmin FROM account_tenant_creation_dispatch_intents WHERE creation_operation_id = ?",
                fixture.intent.creationOperationId()));
    assertThat(retained).isEqualTo(row);
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_dispatch_intents")))
        .isEqualTo(1);
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_completions"))).isZero();
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_source_order_settlements")))
        .isZero();
  }

  @Test
  void expiredDispatchCommitRollsBackWithoutConsumingItsOnlyInitialClaim() {
    StorageContext c = storageContext();
    var fixture = storageFixture(c);
    var assembled = assembleStoredOwner(c, fixture, new AccountAuditOutboxRepository(c.dsl));
    assertThatThrownBy(() ->
            c.tx(() ->
                c.dsl.execute(
                    "INSERT INTO account_tenant_creation_dispatch_intents"
                        + " (creation_operation_id, dispatch_call_id, authorization_binding_payload, authorization_digest, valid_before_epoch_millis)"
                        + " VALUES (?, ?, ?, ?, ?)",
                    fixture.intent.creationOperationId(),
                    UUID.randomUUID(),
                    assembled.prepared.sourceOrderBinding(),
                    assembled.prepared.authorizationDigest(),
                    System.currentTimeMillis() - 1)))
        .isInstanceOf(RuntimeException.class);
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_dispatch_intents"))).isZero();
    assertThat(
            assembled.dispatches.claim(assembled.prepared, assembled.environment, assembled.recent))
        .isPresent();
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_dispatch_intents")))
        .isEqualTo(1);
  }

  @Test
  void liveClaimAndUnclaimedOriginalKeepPendingWithoutClosingOrChangingRetainedRows() {
    StorageContext c = storageContext();
    for (boolean claimed : new boolean[] {false, true}) {
      var fixture = storageFixture(c);
      var assembled = assembleStoredOwner(c, fixture, new AccountAuditOutboxRepository(c.dsl));
      UUID operation = fixture.intent.creationOperationId();
      if (claimed) {
        assertThat(
                assembled.dispatches.claim(
                    assembled.prepared, assembled.environment, assembled.recent))
            .isPresent();
      }
      var original = assembled.dispatches.readOriginal(operation);
      Map<String, Result<Record>> retained = new LinkedHashMap<>();
      for (String table :
          List.of(
              "account_tenant_creation_original_intents",
              "account_tenant_creation_admission_requests",
              "account_tenant_creation_admissions",
              "account_tenant_creation_source_orders",
              "account_tenant_creation_dispatch_intents")) {
        retained.put(
            table,
            c.dsl.fetch(
                "SELECT *, xmin::text AS original_xmin FROM "
                    + table
                    + " ORDER BY creation_operation_id"));
      }
      var admission = mock(AccountTenantCreationAdmissionOwner.class);
      var creation = mock(GameDesignAuthorizedTenantCreationClient.class);
      var outcomes = mock(GameDesignOriginalTenantCreationOutcomeClient.class);
      var completion = mock(AccountTenantCreationCompletionOwner.class);
      when(outcomes.readOriginal(original.binding()))
          .thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            throw Status.NOT_FOUND.asRuntimeException();
          });
      var coordinator =
          new AccountTenantCreationCoordinator(
              admission,
              assembled.dispatches,
              creation,
              outcomes,
              completion,
              new AccountTenantCreationSourceOrderRepository(
                  c.dsl, new DraftAuthorizationFenceRepository(c.dsl)),
              c.manager);
      assertThat(assembled.dispatches.isDispatchWindowClosed(original)).isFalse();
      for (int retry = 0; retry < 2; retry++) {
        assertThat(coordinator.recover(operation, assembled.recent, assembled.environment).state())
            .isEqualTo(AccountTenantCreationCoordinator.State.PENDING);
      }
      org.mockito.Mockito.verifyNoInteractions(admission, creation, completion);
      retained.forEach((table, rows) ->
          assertThat(
                  c.dsl.fetch(
                      "SELECT *, xmin::text AS original_xmin FROM "
                          + table
                          + " ORDER BY creation_operation_id"))
              .as(table)
              .isEqualTo(rows));
      assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_dispatch_intents")))
          .isEqualTo(claimed ? 1 : 0);
      assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_completions"))).isZero();
      assertThat(c.dsl.fetchCount(DSL.table("account_tenant_creation_source_order_settlements")))
          .isZero();
      assertThat(c.dsl.fetchCount(DSL.table("account_recent_reauthentication_consumptions")))
          .isZero();
    }
  }

  private static void assertAtomicRowsBeforeFinal(StorageContext c) {
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_capacity_usage"))).isEqualTo(2);
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_capacity_reservations"))).isZero();
    for (String table :
        List.of(
            "account_fresh_tenant_identity_associations",
            "account_tenant_creation_bootstrap_operations",
            "account_fresh_creator_party_association_operations",
            "account_initial_tenant_billing_owner_operations",
            "account_tenant_billing_owners",
            "account_tenant_membership")) {
      assertThat(c.dsl.fetchCount(DSL.table(table))).as(table).isEqualTo(1);
    }
  }

  private static void assertAtomicRows(StorageContext c, int expected) {
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_capacity_usage")))
        .isEqualTo(2 * expected);
    assertThat(c.dsl.fetchCount(DSL.table("account_tenant_capacity_reservations"))).isZero();
    for (String table :
        List.of(
            "account_fresh_tenant_identity_associations",
            "account_tenant_creation_bootstrap_operations",
            "account_fresh_creator_party_association_operations",
            "account_initial_tenant_billing_owner_operations",
            "account_tenant_billing_owners",
            "account_tenant_membership",
            "account_tenant_creation_completions")) {
      assertThat(c.dsl.fetchCount(DSL.table(table))).as(table).isEqualTo(expected);
    }
  }

  /**
   * All constituent repositories and source/admission/intent rows are real; authority observations
   * remain controlled.
   */
  private static StoredOwner assembleStoredOwner(
      StorageContext c, StorageFixture fixture, AccountAuditOutboxRepository audit) {
    return assembleStoredOwner(c, fixture, audit, () -> {});
  }

  private static StoredOwner assembleStoredOwner(
      StorageContext c,
      StorageFixture fixture,
      AccountAuditOutboxRepository audit,
      Runnable beforeSignerRead) {
    var dsl = c.dsl;
    var intent = fixture.intent;
    var recent =
        c.tx(() ->
            c.evidenceRepository
                .findByCreationOperation(intent.creationOperationId())
                .orElseThrow());
    var party =
        new IndividualCreatorPartySource(
            intent.creatorPartyId(),
            intent.initiatingAccountId(),
            IndividualCreatorPartySource.VerificationStatus.VERIFIED,
            1L,
            "test-legal-policy",
            1L,
            "test-controlled-verification",
            1L,
            1L);
    byte[] partyPayload = CreatorPartyEncoding.party(party);
    c.tx(() ->
        dsl.execute(
            "INSERT INTO account_individual_creator_party_sources"
                + " (creator_party_id, account_uuid, verification_status, identity_version, policy_reference, policy_version,"
                + " verification_evidence_reference, verification_evidence_version, source_version, source_payload, source_digest)"
                + " VALUES (?, ?, 'VERIFIED', 1, ?, 1, ?, 1, 1, ?, ?)",
            party.creatorPartyId(),
            party.accountId(),
            party.policyReference(),
            party.verificationEvidenceReference(),
            partyPayload,
            CreatorPartyEncoding.digest(partyPayload)));
    List<SourceEvidence> sources = controlledSources(c, fixture);
    seedSerializationRows(c, sources);
    var orderRepository =
        new AccountTenantCreationSourceOrderRepository(
            dsl, new DraftAuthorizationFenceRepository(dsl));
    var holder = c.tx(() -> orderRepository.acquireLocked(intent, fixture.admitted, sources));
    UUID tenant = UUID.randomUUID(), gdOperation = UUID.randomUUID();
    var receipt =
        new FreshTenantCreationEvidence(
            1,
            intent.targetNamespace(),
            intent.gameDesignCreationRequestId(),
            gdOperation,
            intent.gameDesignRequestDigest(),
            tenant,
            19L,
            intent.sourceGameTenantKey(),
            "NEW_GAME_ROW",
            GameTenantCreationDigest.evidenceDigest(
                intent.targetNamespace(),
                intent.gameDesignCreationRequestId(),
                gdOperation,
                intent.gameDesignRequestDigest(),
                tenant,
                19L,
                intent.sourceGameTenantKey(),
                "NEW_GAME_ROW"));
    var evidence =
        new GameTenantCreationOriginalOutcomeEvidence(
            1,
            holder.outcomeBinding(),
            GameTenantCreationOriginalOutcomeEvidence.Outcome.CREATED,
            Optional.of(receipt));
    var terminal = mock(VerifiedTerminal.class);
    when(terminal.binding()).thenReturn(evidence.binding());
    when(terminal.evidence()).thenReturn(evidence);
    var issuances = new AccountControlUiIssuanceRepository(dsl);
    var issuance = c.tx(() -> issuances.findToken(fixture.admitted.binding().tokenHash()));
    var accepted = mock(AccountControlUiActorService.class);
    when(accepted.readAcceptedSignerKey("test-key"))
        .thenAnswer(invocation -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          beforeSignerRead.run();
          return new AccountControlUiActorService.AcceptedSignerKey("test-key", "test-fingerprint");
        });
    var captured = mock(AccountTenantCreationOwnerSourceCapture.Captured.class);
    when(captured.originalClaims()).thenReturn(issuance.claims);
    when(captured.originalSignerReceipt()).thenReturn(issuance.signerReceipt);
    when(captured.issuanceOperationId()).thenReturn(issuance.operationId);
    when(captured.tokenJti()).thenReturn(issuance.jti);
    when(captured.tokenHash()).thenReturn(issuance.tokenHash);
    when(captured.sources()).thenReturn(sources);
    when(captured.reauthentication()).thenReturn(recent);
    var currentness =
        mock(
            net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService
                .EnvironmentBoundCurrentness.class);
    var terms =
        mock(
            net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService
                .CurrentnessEvidence.class);
    when(currentness.terms()).thenReturn(terms);
    when(captured.currentness()).thenReturn(currentness);
    var capture = mock(AccountTenantCreationOwnerSourceCapture.class);
    when(capture.captureLocked(any(), any(), any(), any())).thenReturn(captured);
    var identities = new FreshTenantIdentityAssociationRepository(dsl, intent.targetNamespace());
    var generations = new AccountAuthorityGenerationRepository(dsl);
    var authorityOutbox = new AccountAuthorityOutboxRepository(dsl);
    var authoritySources =
        new AccountAuthoritySourceEvidenceRepository(dsl, generations, authorityOutbox);
    var pairs = new AccountMembershipPairAuthorityRepository(dsl);
    var memberships = new AccountTenantMembershipRepository(dsl, c.accounts, identities, pairs);
    var roles = new AccountTenantMembershipRoleSnapshotRepository(dsl);
    var bootstrapOperations = new AccountTenantCreationBootstrapOperationRepository(dsl);
    var creatorSources =
        new AccountCreatorMembershipSourceReader(
            c.accounts,
            new AccountJoinOperationRepository(dsl),
            memberships,
            pairs,
            roles,
            identities,
            generations,
            authorityOutbox,
            authoritySources,
            bootstrapOperations,
            new AccountTenantAuthorityEventRepository(
                dsl,
                authorityOutbox,
                new AccountTenantEntitlementOutboxRepository(dsl),
                identities,
                generations));
    var bootstraps =
        new AccountTenantCreationBootstrapService(
            c.accounts,
            identities,
            creatorSources,
            pairs,
            memberships,
            roles,
            authorityOutbox,
            audit,
            bootstrapOperations,
            new StaticListableBeanFactory()
                .getBeanProvider(AccountTenantCreationBootstrapAuthorizationSource.class));
    var owner =
        new AccountTenantCreationCompletionOwner(
            dsl,
            new AccountTenantCreationIntentRepository(dsl, c.evidenceRepository),
            new AccountTenantCreationAdmissionRepository(dsl),
            orderRepository,
            issuances,
            accepted,
            capture,
            identities,
            generations,
            bootstraps,
            new IndividualCreatorPartyRepository(dsl, identities, bootstrapOperations),
            new AccountInitialTenantBillingOwnerRepository(dsl),
            c.service,
            c.evidenceRepository,
            audit,
            c.manager);
    var dispatches =
        new AccountTenantCreationDispatchRepository(
            dsl,
            new AccountTenantCreationIntentRepository(dsl, c.evidenceRepository),
            new AccountTenantCreationAdmissionRepository(dsl),
            orderRepository,
            issuances,
            accepted,
            capture,
            c.manager);
    var prepared = mock(AccountTenantCreationAdmissionOwner.PreparedResult.class);
    var admittedBinding = fixture.admitted.binding();
    byte[] holderBytes = holder.canonicalBytes();
    String authorizationDigest = holder.authorizationDigest();
    when(prepared.admission()).thenReturn(admittedBinding);
    when(prepared.sourceOrderBinding()).thenReturn(holderBytes);
    when(prepared.authorizationDigest()).thenReturn(authorizationDigest);
    return new StoredOwner(
        owner,
        terminal,
        mock(CapturedEnvironmentBoundary.class),
        recent,
        dispatches,
        prepared,
        capture);
  }

  private record StoredOwner(
      AccountTenantCreationCompletionOwner owner,
      VerifiedTerminal terminal,
      CapturedEnvironmentBoundary environment,
      AccountRecentReauthenticationEvidence recent,
      AccountTenantCreationDispatchRepository dispatches,
      AccountTenantCreationAdmissionOwner.PreparedResult prepared,
      AccountTenantCreationOwnerSourceCapture capture) {}

  private static void seedSerializationRows(StorageContext context, List<SourceEvidence> sources) {
    context.tx(() -> {
      for (SourceEvidence source : sources) {
        context.dsl.execute(
            "INSERT INTO account_draft_authorization_source_locks(source_key) VALUES (?) "
                + "ON CONFLICT DO NOTHING",
            source.key());
      }
      return null;
    });
  }

  private static List<SourceEvidence> controlledSources(
      StorageContext context, StorageFixture fixture) {
    List<SourceEvidence> policySources =
        context.tx(() ->
            new AccountRecentReauthenticationPolicyRepository(context.dsl)
                .resolveCurrentSourcesForGameCreation()
                .sources());
    UUID actor = fixture.intent().initiatingAccountId();
    UUID creatorParty = fixture.intent().creatorPartyId();
    UUID hostedScope = UUID.randomUUID();
    List<SourceEvidence> sources =
        new ArrayList<>(
            List.of(
                controlled(
                    SourceKind.ISSUER, "firemud-account-service", "issuer controlled fixture"),
                controlled(SourceKind.ACCOUNT, actor.toString(), "account controlled fixture"),
                controlled(
                    SourceKind.GLOBAL_ROLES, actor.toString(), "global roles controlled fixture"),
                controlled(
                    SourceKind.CREATOR_PARTY,
                    creatorParty.toString(),
                    "creator party controlled fixture"),
                controlled(
                    SourceKind.HOSTED_TERMS,
                    "environment-boundary/test-environment",
                    "hosted environment controlled fixture"),
                controlled(
                    SourceKind.HOSTED_TERMS,
                    hostedScope.toString(),
                    "hosted scope controlled fixture")));
    sources.addAll(policySources);
    return sources.stream().sorted(java.util.Comparator.comparing(SourceEvidence::key)).toList();
  }

  private static SourceEvidence controlled(SourceKind kind, String scope, String value) {
    return new SourceEvidence(
        kind,
        scope,
        kind == SourceKind.ISSUER || kind == SourceKind.ACCOUNT || kind == SourceKind.GLOBAL_ROLES
            ? "1"
            : null,
        "1",
        kind == SourceKind.ISSUER || kind == SourceKind.ACCOUNT || kind == SourceKind.GLOBAL_ROLES
            ? "test-controlled-checkpoint"
            : null,
        kind == SourceKind.ISSUER || kind == SourceKind.ACCOUNT || kind == SourceKind.GLOBAL_ROLES
            ? "1"
            : null,
        value.getBytes(StandardCharsets.UTF_8));
  }

  private static StorageFixture storageFixture(StorageContext context) {
    Account account = context.account();
    return storageFixture(context, account, UUID.randomUUID());
  }

  private static StorageFixture storageFixture(
      StorageContext context, Account account, UUID creatorPartyId) {
    return storageFixture(context, account, creatorPartyId, "test-game");
  }

  private static StorageFixture storageFixture(
      StorageContext context, Account account, UUID creatorPartyId, String namespace) {
    UUID creationOperationId = UUID.randomUUID();
    var reauthentication =
        context.service.reauthenticate(
            context.request(account, UUID.randomUUID(), creationOperationId));
    var intent =
        context.tx(() ->
            new AccountTenantCreationIntentRepository(context.dsl, context.evidenceRepository)
                .claim(
                    new AccountTenantCreationIntentRepository.Request(
                        UUID.randomUUID(),
                        creationOperationId,
                        UUID.randomUUID(),
                        account.getAccountUuid(),
                        namespace,
                        "source-game",
                        "Game",
                        "controlled source-order test",
                        reauthentication.evidenceId(),
                        creatorPartyId,
                        UUID.randomUUID(),
                        1,
                        true)));

    UUID issuanceOperationId = UUID.randomUUID();
    String tokenHash =
        AccountControlUiCoordination.digest(
            "SHA-256", issuanceOperationId.toString().getBytes(StandardCharsets.UTF_8));
    byte[] activeRegistry = "test-only-active-registry".getBytes(StandardCharsets.UTF_8);
    long issuedAt = Instant.now().getEpochSecond();
    long tokenExpiry = (issuedAt + 300) * 1000;
    long preparedAt = issuedAt * 1000;
    long operationDeadline = tokenExpiry;
    long cleanupDeadline = tokenExpiry + 300_000;
    long receiptDeadline = operationDeadline + 86_400_000;
    context.tx(() ->
        context.dsl.execute(
            "INSERT INTO account_control_ui_issuance_operations "
                + "(request_id, operation_id, token_jti, account_uuid, tenant_uuid, authorization_scope, caller_workload, "
                + "caller_context_id, request_mac_key_id, request_digest, claims_payload, source_payload, bundle_payload, signer_receipt, "
                + "issued_at_epoch_second, expires_at_epoch_second, registry_cleanup_deadline_epoch_millis, recovery_expires_at, status) "
                + "VALUES (?, ?, ?, ?, NULL, 'ACCOUNT', 'spiffe://test-only/source-order', ?, 'test-mac', ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, 'PREPARED')",
            UUID.randomUUID(),
            issuanceOperationId,
            UUID.randomUUID(),
            account.getAccountUuid(),
            UUID.randomUUID(),
            "c".repeat(64),
            activeRegistry,
            activeRegistry,
            activeRegistry,
            AccountControlUiAuthority.canonical(
                Map.of("kid", "test-key", "publicKeyFingerprint", "test-fingerprint")),
            issuedAt,
            issuedAt + 300,
            cleanupDeadline,
            OffsetDateTime.ofInstant(Instant.ofEpochSecond(issuedAt + 60), ZoneOffset.UTC)));
    context.tx(() ->
        context.dsl.execute(
            "UPDATE account_control_ui_issuance_operations SET status = 'CANDIDATE', token_hash = ?, "
                + "pending_registry = ?, active_registry = ? WHERE operation_id = ?",
            tokenHash,
            activeRegistry,
            activeRegistry,
            issuanceOperationId));
    context.tx(() ->
        context.dsl.execute(
            "INSERT INTO account_control_ui_response_envelopes "
                + "(operation_id, encrypted_response, owner_binding, recovery_expires_at) "
                + "SELECT operation_id, ?, ?, recovery_expires_at "
                + "FROM account_control_ui_issuance_operations WHERE operation_id = ?",
            activeRegistry,
            activeRegistry,
            issuanceOperationId));
    context.tx(() ->
        context.dsl.execute(
            "UPDATE account_control_ui_issuance_operations SET status = 'COMMITTED', "
                + "pending_receipt = ?, committed_at = CURRENT_TIMESTAMP WHERE operation_id = ?",
            activeRegistry,
            issuanceOperationId));

    var admissionBinding =
        new AccountTenantCreationAdmissionBinding(
            intent.requestId(),
            creationOperationId,
            issuanceOperationId,
            account.getAccountUuid(),
            intent.targetNamespace(),
            intent.gameDesignCreationRequestId(),
            intent.gameDesignRequestDigest(),
            intent.requestDigest(),
            AccountControlUiCoordination.digest("SHA-256", activeRegistry),
            reauthentication.evidenceId(),
            tokenHash,
            cleanupDeadline,
            tokenExpiry,
            preparedAt,
            operationDeadline,
            receiptDeadline);
    context.tx(() ->
        context.dsl.execute(
            "INSERT INTO account_tenant_creation_admission_requests "
                + "(creation_operation_id, intent_request_id, issuance_operation_id, actor_account_id, target_namespace, "
                + "game_design_creation_request_id, game_design_request_digest, intent_digest, active_registry_digest, "
                + "reauthentication_evidence_id, token_hash, token_cleanup_deadline_epoch_millis, token_expires_at_epoch_millis, "
                + "prepared_at_epoch_millis, operation_deadline_epoch_millis, receipt_cleanup_deadline_epoch_millis, binding_payload, binding_digest) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            creationOperationId,
            intent.requestId(),
            issuanceOperationId,
            account.getAccountUuid(),
            admissionBinding.targetNamespace(),
            admissionBinding.gameDesignCreationRequestId(),
            admissionBinding.gameDesignRequestDigest(),
            admissionBinding.intentDigest(),
            admissionBinding.activeRegistryDigest(),
            reauthentication.evidenceId(),
            tokenHash,
            cleanupDeadline,
            tokenExpiry,
            preparedAt,
            operationDeadline,
            receiptDeadline,
            admissionBinding.canonicalReceipt(),
            AccountControlUiCoordination.digest("SHA-256", admissionBinding.canonicalReceipt())));
    // Physical AOF/replica/qualification values are controlled test facts. The private Admitted
    // value is still obtained only by reading the actual V1022 durable rows.
    context.tx(() ->
        context.dsl.execute(
            "INSERT INTO account_tenant_creation_admissions "
                + "(creation_operation_id, receipt_payload, receipt_digest, local_aof_count, replica_aof_count, "
                + "protected_binding_id, qualification_fence) VALUES (?, ?, ?, 1, 1, 'test-stipulated-physical-evidence', 7)",
            creationOperationId,
            admissionBinding.canonicalReceipt(),
            AccountControlUiCoordination.digest("SHA-256", admissionBinding.canonicalReceipt())));
    var admitted =
        context.tx(() ->
            new AccountTenantCreationAdmissionRepository(context.dsl)
                .readAdmitted(creationOperationId)
                .orElseThrow());
    return new StorageFixture(account, intent, admitted);
  }

  private StorageContext storageContext() {
    return storageContext(300, 30);
  }

  private StorageContext storageContext(int recentAgeSeconds, int maxClockSkewSeconds) {
    var source = creationDatabase();
    DSLContext dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    var manager = new DataSourceTransactionManager(source);
    var transaction = new TransactionTemplate(manager);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.executeWithoutResult(ignored -> {
      dsl.execute(
          "INSERT INTO account_recent_reauthentication_policy_values "
              + "(policy_scope, policy_version, recent_age_seconds, max_clock_skew_seconds) "
              + "VALUES ('PLATFORM', 1, ?, ?), ('DEPLOYMENT', 1, ?, ?)",
          recentAgeSeconds,
          maxClockSkewSeconds,
          recentAgeSeconds,
          maxClockSkewSeconds);
      dsl.execute(
          "INSERT INTO account_recent_reauthentication_policy_current "
              + "(policy_scope, policy_version) VALUES ('PLATFORM', 1), ('DEPLOYMENT', 1)");
    });
    var generations = new AccountAuthorityGenerationRepository(dsl);
    var outbox = new AccountAuthorityOutboxRepository(dsl);
    var sourceEvidence = new AccountAuthoritySourceEvidenceRepository(dsl, generations, outbox);
    var accounts = new AccountRepository(dsl, sourceEvidence);
    var challenges = new AccountEmailLoginChallengeRepository(dsl);
    var primary =
        new AccountServiceImpl(
            accounts,
            generations,
            sourceEvidence,
            outbox,
            mock(AccountPasswordResetOperationRepository.class),
            mock(AccountLogoutAllOperationRepository.class),
            mock(AccountSecurityStateOperationRepository.class),
            mock(AccountPasswordResetDraftSourceChangeRepository.class),
            mock(AccountAuditOutboxRepository.class),
            mock(AccountJoinOperationRepository.class),
            challenges,
            null,
            null,
            Mappers.getMapper(AccountMapper.class),
            null,
            null,
            null,
            org.mockito.Mockito.mock(RetainedSubscriptionEvidenceRepository.class),
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            manager);
    var evidence = new AccountRecentReauthenticationRepository(dsl);
    var policies = new AccountRecentReauthenticationPolicyRepository(dsl);
    var service =
        new AccountRecentReauthenticationService(
            primary,
            accounts,
            generations,
            evidence,
            policies,
            manager,
            Clock.systemUTC(),
            reauthenticationCryptography(Clock.systemUTC()));
    return new StorageContext(dsl, accounts, evidence, service, transaction, manager);
  }

  private DriverManagerDataSource creationDatabase() {
    var source = databases.checkout();
    // Keep the original driver defaults. The deadline test bounds its long wait in PostgreSQL.
    source.setConnectionProperties(null);
    return source;
  }

  private static AccountControlUiResponseCryptography reauthenticationCryptography(Clock clock) {
    var custody = reauthenticationCustody.resolve(UUID.randomUUID().toString());
    try {
      for (String purpose : new String[] {"encryption", "request-mac"}) {
        var directory = java.nio.file.Files.createDirectories(custody.resolve(purpose));
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) (purpose.equals("encryption") ? 11 : 29));
        java.nio.file.Files.writeString(
            directory.resolve("keyring"),
            "firemud-account-response-envelope-keyring-v1\nactive test-key "
                + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(key)
                + "\n");
      }
    } catch (java.io.IOException failure) {
      throw new IllegalStateException("Controlled reauthentication custody setup failed", failure);
    }
    return new AccountControlUiResponseCryptography(new AccountControlUiKeyring(custody), clock);
  }

  private static String hash(String secret) {
    char[] chars = secret.toCharArray();
    var argon = Argon2Factory.create();
    try {
      return argon.hash(2, 4096, 1, chars);
    } finally {
      argon.wipeArray(chars);
    }
  }

  private record StorageFixture(
      Account account,
      AccountTenantCreationIntentRepository.OriginalIntent intent,
      AccountTenantCreationAdmissionRepository.Admitted admitted) {}

  private record StorageContext(
      DSLContext dsl,
      AccountRepository accounts,
      AccountRecentReauthenticationRepository evidenceRepository,
      AccountRecentReauthenticationService service,
      TransactionTemplate transaction,
      org.springframework.transaction.PlatformTransactionManager manager) {
    <T> T tx(Supplier<T> action) {
      return transaction.execute(ignored -> action.get());
    }

    Account account() {
      Account account = new Account();
      String suffix = UUID.randomUUID().toString();
      account.setUsername("completion-" + suffix);
      account.setEmail(suffix + "@example.test");
      account.setPasswordHash(hash(PASSWORD));
      account.setRole("player");
      account.setLoginAuthModes("PASSWORD");
      account.setLifecycleState(AccountLifecycleState.ACTIVE);
      return tx(() -> accounts.save(account));
    }

    AccountRecentReauthenticationService.Request request(
        Account account, UUID requestId, UUID operationId) {
      return new AccountRecentReauthenticationService.Request(
          requestId,
          account.getAccountUuid(),
          AccountRecentReauthenticationPolicy.PURPOSE,
          operationId,
          account.getEmail(),
          PASSWORD);
    }
  }
}
