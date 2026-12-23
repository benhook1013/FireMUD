package net.firedevops.firemud.accountservice.service.session;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementRequest;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementSnapshot;
import net.firedevops.firemud.accountservice.repository.AccountCapacityRefusalBudgetRepository;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationIntentRepository.OriginalIntent;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import org.jooq.DSLContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicit, manually composed dev-only policy; absent configuration is disabled. */
final class AccountDevNonpaidCompletionPolicy {
  static final String VERSION = "dev-nonpaid-tenant/v1";
  private static final UUID NIL = new UUID(0L, 0L);
  private final DemoTenantEntitlementRequest.Quotas quotas;
  private final int maximumRefusals;
  private final AccountDemoTenantEntitlementRepository demos;
  private final AccountCapacityRefusalBudgetRepository refusals;

  AccountDevNonpaidCompletionPolicy(
      boolean enabled,
      String workloadNamespace,
      DemoTenantEntitlementRequest.Quotas quotas,
      int maximumRefusals,
      AccountDemoTenantEntitlementRepository demos,
      AccountCapacityRefusalBudgetRepository refusals) {
    // A request never supplies the namespace, activation flag or quota settings.
    // The private owning-service composition obtains these from its deployment boundary.
    if (!DevOperatorAction.enabledInNamespace(enabled, workloadNamespace)) throw unavailable();
    this.quotas = Objects.requireNonNull(quotas);
    // Owner-controlled positive explicit caps for a single disposable dev world.
    // Re-admission is counted independently; no transfer or release of old used units.
    if (quotas.maxActiveSessions() < 2
        || quotas.maxActiveSessions() > 16
        || quotas.maxConcurrentGameInstances() != 1
        || quotas.maxStorageBytes() <= 0
        || quotas.maxStorageBytes() > 1_073_741_824L
        || maximumRefusals < 2
        || maximumRefusals > 1024) throw unavailable();
    this.maximumRefusals = maximumRefusals;
    this.demos = Objects.requireNonNull(demos);
    this.refusals = Objects.requireNonNull(refusals);
  }

  Operation operation(UUID requestId, UUID creationOperationId) {
    return new Operation(this, requestId, creationOperationId);
  }

  record Operation(
      AccountDevNonpaidCompletionPolicy policy, UUID requestId, UUID creationOperationId) {
    Operation {
      Objects.requireNonNull(policy);
      if (requestId == null
          || NIL.equals(requestId)
          || creationOperationId == null
          || NIL.equals(creationOperationId)) throw unavailable();
    }

    void requireOriginal(UUID operationId, String targetNamespace) {
      if (!creationOperationId.equals(operationId)
          || !DevOperatorAction.NAMESPACE.equals(targetNamespace)) {
        throw unavailable();
      }
    }

    DemoTenantEntitlementRequest.Quotas quotas() {
      return policy.quotas;
    }

    int maximumRefusals() {
      return policy.maximumRefusals;
    }

    /** Called only inside the authenticated fresh-owner completion transaction. */
    DemoTenantEntitlementSnapshot provision(
        DSLContext dsl, OriginalIntent original, FreshTenantCreationEvidence source) {
      requireMode(dsl, original, this);
      if (!DevOperatorAction.NAMESPACE.equals(source.targetNamespace())
          || !"NEW_GAME_ROW".equals(source.provenanceKind())
          || !original.gameDesignCreationRequestId().equals(source.creationRequestId())
          || !original.gameDesignRequestDigest().equals(source.requestDigest())
          || !original.sourceGameTenantKey().equals(source.sourceGameTenantKey()))
        throw unavailable();
      var request =
          new DemoTenantEntitlementRequest(
              requestId,
              source.canonicalTenantId(),
              source.creationRequestId(),
              source.requestDigest(),
              null,
              null,
              null,
              true,
              true,
              true,
              true,
              quotas());
      var entitlement = policy.demos.provision(request, source);
      if (!entitlement.equals(policy.demos.readCurrent(source.canonicalTenantId()))
          || !source.equals(entitlement.sourceEvidence())
          || entitlement.paid()
          || entitlement.entitlementVersion() != 1
          || !"NON_PAID_DEMO".equals(entitlement.entitlementKind())
          || !entitlement.gameplayAvailable()
          || !entitlement.allowPublicJoin()
          || !entitlement.allowNewGameplayBindings()
          || !entitlement.allowNewInstanceStarts()
          || !quotas().equals(entitlement.quotas())) throw unavailable();
      policy.refusals.provision(source.canonicalTenantId(), maximumRefusals());
      policy.refusals.requireReady(
          source.canonicalTenantId(), maximumRefusals(), maximumRefusals());
      return entitlement;
    }
  }

  /** Called under the existing exact current source-order lock before the first send claim. */
  static void captureMode(DSLContext dsl, OriginalIntent intent, Operation operation, UUID callId) {
    requireOwnerTransaction();
    if (operation != null) {
      operation.requireOriginal(intent.creationOperationId(), intent.targetNamespace());
      if (dsl.execute(
              """
              INSERT INTO account_dev_nonpaid_tenant_creation_policies
                  (creation_operation_id, policy_operation_id, initiating_account_uuid, policy_version,
                   dispatch_call_id, max_active_sessions, max_concurrent_game_instances, max_storage_bytes, maximum_refusals)
              VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
              """,
              intent.creationOperationId(),
              operation.requestId(),
              intent.initiatingAccountId(),
              VERSION,
              callId,
              operation.quotas().maxActiveSessions(),
              operation.quotas().maxConcurrentGameInstances(),
              operation.quotas().maxStorageBytes(),
              operation.maximumRefusals())
          != 1) throw unavailable();
    }
    requireMode(dsl, intent, operation);
  }

  static void requireMode(DSLContext dsl, OriginalIntent intent, Operation operation) {
    requireOwnerTransaction();
    var row =
        dsl.fetchOne(
            """
            SELECT * FROM account_dev_nonpaid_tenant_creation_policies WHERE creation_operation_id = ?
            """,
            intent.creationOperationId());
    if (operation == null) {
      if (row != null) throw unavailable();
      return;
    }
    operation.requireOriginal(intent.creationOperationId(), intent.targetNamespace());
    if (row == null
        || !operation.requestId().equals(row.get("policy_operation_id", UUID.class))
        || !intent.initiatingAccountId().equals(row.get("initiating_account_uuid", UUID.class))
        || !VERSION.equals(row.get("policy_version", String.class))
        || operation.quotas().maxActiveSessions() != row.get("max_active_sessions", Long.class)
        || operation.quotas().maxConcurrentGameInstances()
            != row.get("max_concurrent_game_instances", Long.class)
        || operation.quotas().maxStorageBytes() != row.get("max_storage_bytes", Long.class)
        || operation.maximumRefusals() != row.get("maximum_refusals", Integer.class))
      throw unavailable();
  }

  private static void requireOwnerTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) throw unavailable();
  }

  static IllegalStateException unavailable() {
    return new IllegalStateException("Explicit dev nonpaid completion policy unavailable");
  }
}
