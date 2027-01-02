package net.firedevops.firemud.accountservice.service.session;

import com.google.protobuf.InvalidProtocolBufferException;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService.CapturedEnvironmentBoundary;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationGrpcCodec;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DevOperatorTerminal;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceEvidence;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.PreseededAssignmentOperationCodec;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Held Account owner for explicit developer actions on an already genuinely completed nonpaid
 * tenant. No public receiver, credentials, default enablement, or target-side authority supplied.
 */
final class AccountDevOperatorAuthority {
  private static final Logger LOGGER = LoggerFactory.getLogger(AccountDevOperatorAuthority.class);
  private static final String TABLE = "account_dev_operator_operations";

  /** Lets a call that began under a live grant finish before the sweep asks for its refusal. */
  private static final long EXPIRED_GRACE_MILLIS = 30_000L;

  private final DSLContext dsl;
  private final AccountControlUiActorService actors;
  private final DraftAuthorizationFenceRepository fences;
  private final TargetReadback readback;
  private final TransactionTemplate transactions;
  private final Clock clock;
  private final long lifetimeMillis;

  /** Must use real protected owner clients, not a caller-supplied terminal assertion. */
  interface TargetReadback {
    /** Pure exact canonical target codec; must bind the actual owner request to the action. */
    void requireExactRequest(
        DevOperatorAction action, byte[] canonicalRequest, byte[] ownerRequest);

    DevOperatorTerminal readOriginal(
        DevOperatorGrant grant, byte[] canonicalRequest, byte[] ownerRequest);

    /** Asks the target to decide an expired request. The answer is not itself a settlement. */
    default void resolveExpired(
        DevOperatorGrant grant, byte[] canonicalRequest, byte[] ownerRequest) {
      throw unavailable();
    }
  }

  /** Entity permanently refused this assignment. A new one needs a new operation id. */
  static final class AssignmentNotApplied extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  /** Nothing was ordered. The same operation may be ordered again once the player has joined. */
  static final class PlayerNotEligible extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  /** Nothing was ordered. The same operation may be ordered again with another name. */
  static final class NameTaken extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  AccountDevOperatorAuthority(
      boolean enabled,
      String workloadNamespace,
      DSLContext dsl,
      AccountControlUiActorService actors,
      DraftAuthorizationFenceRepository fences,
      TargetReadback readback,
      PlatformTransactionManager manager,
      Clock clock,
      long lifetimeMillis) {
    if (!DevOperatorAction.enabledInNamespace(enabled, workloadNamespace)
        || lifetimeMillis <= 0
        || lifetimeMillis > 30_000L) throw unavailable();
    this.dsl = Objects.requireNonNull(dsl);
    this.actors = Objects.requireNonNull(actors);
    this.fences = Objects.requireNonNull(fences);
    this.readback = Objects.requireNonNull(readback);
    this.clock = Objects.requireNonNull(clock);
    this.lifetimeMillis = lifetimeMillis;
    transactions = new TransactionTemplate(Objects.requireNonNull(manager));
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transactions.setTimeout(5);
  }

  /** Actual original current creator token, not an actor UUID assertion. */
  DevOperatorCustody claim(
      String compactJwt,
      CapturedEnvironmentBoundary environment,
      DevOperatorAction action,
      byte[] canonicalRequest,
      byte[] ownerRequest) {
    return claim(compactJwt, environment, action, canonicalRequest, ownerRequest, null);
  }

  DevOperatorCustody claimFirstWalkAssignment(
      String compactJwt,
      CapturedEnvironmentBoundary environment,
      DevOperatorAction action,
      byte[] canonicalRequest,
      byte[] ownerRequest,
      DevInitialDraftCreationReceipt birth) {
    if (action.kind() != DevOperatorAction.Kind.ASSIGN_PRESEEDED) throw unavailable();
    return claim(
        compactJwt,
        environment,
        action,
        canonicalRequest,
        ownerRequest,
        Objects.requireNonNull(birth));
  }

  private DevOperatorCustody claim(
      String compactJwt,
      CapturedEnvironmentBoundary environment,
      DevOperatorAction action,
      byte[] canonicalRequest,
      byte[] ownerRequest,
      DevInitialDraftCreationReceipt firstWalkBirth) {
    outsideSql();
    Objects.requireNonNull(action);
    byte[] canonical = boundedCopy(canonicalRequest);
    byte[] wire = boundedCopy(ownerRequest);
    action.requireRequestBytes(canonical);
    readback.requireExactRequest(action, canonical.clone(), wire.clone());
    return actors.withCurrentDevOperator(
        compactJwt,
        action.tenantId(),
        environment,
        current -> {
          requireActor(action, current);
          requireCompletedTenant(action);
          if (firstWalkBirth != null) {
            var actual = firstWalkBirthInTransaction();
            if (!Arrays.equals(actual.canonicalBytes(), firstWalkBirth.canonicalBytes())
                || !actual.target().canonicalVersionId().equals(action.targetVersionId())
                || !actual.target().canonicalTenantId().equals(action.tenantId())
                || !actual.request().action().actorAccountId().equals(action.actorAccountId())
                || !actual
                    .request()
                    .action()
                    .tenantCreationOperationId()
                    .equals(action.tenantCreationOperationId())
                || !actual
                    .request()
                    .action()
                    .tenantCreationReceiptDigest()
                    .equals(action.tenantCreationReceiptDigest())) {
              throw unavailable();
            }
          }
          List<SourceEvidence> sources = current.source().sources();
          fences.lockProducerSourcesNowait(sources);
          Stored original = readByOperation(action.operatorOperationId());
          if (original != null) {
            requireExact(original, action);
            if (!Arrays.equals(original.canonicalRequest(), canonical)
                || !Arrays.equals(original.ownerRequest(), wire)
                || !original.grant().tokenJti().equals(current.stored().jti)
                || !Arrays.equals(original.authorityPayload(), current.source().evidence())
                || !original.sources().equals(sources)) throw unavailable();
            return custody(original);
          }
          // Source-order acquisition refuses a waiting source mutation or admitted disclosure.
          fences.requirePublicationAdmission(sources);
          if (firstWalkBirth != null) {
            requireEligiblePlayerInTransaction(action.tenantId(), action.targetAccountId());
            // The creator's source locks above put every order of this world in one line.
            requireFreeNameInTransaction(action.tenantId(), displayName(wire));
          }
          byte[] authority = current.source().evidence();
          long now = clock.millis();
          long validBefore =
              Math.min(
                  Math.addExact(now, lifetimeMillis), current.stored().expiresAt.toEpochMilli());
          if (now <= 0 || validBefore <= now) throw unavailable();
          var grant =
              new DevOperatorGrant(
                  action, current.stored().jti, DevOperatorAction.sha256(authority), validBefore);
          if (dsl.execute(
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
                  canonical,
                  wire,
                  grant.tokenJti(),
                  authority,
                  grant.authorityDigest(),
                  grant.validBeforeEpochMillis(),
                  grant.canonicalBytes(),
                  grant.digest())
              != 1) throw unavailable();
          for (SourceEvidence source : sources) {
            if (dsl.execute(
                    """
                    INSERT INTO account_dev_operator_sources
                        (operator_operation_id, source_key, source_evidence) VALUES (?, ?, ?)
                    """,
                    action.operatorOperationId(),
                    source.key(),
                    source.canonicalBytes())
                != 1) {
              throw unavailable();
            }
          }
          Stored retained = requireStored(readByOperation(action.operatorOperationId()));
          requireExact(retained, action);
          if (!retained.grant().equals(grant) || !retained.sources().equals(sources))
            throw unavailable();
          return custody(retained);
        });
  }

  /**
   * Account-local authenticated creator lookup. Historical custody never grants a new dispatch,
   * extends an existing grant, or releases a source hold. The target still checks currentness.
   */
  Optional<DevOperatorCustody> readLocalCustody(
      String compactJwt,
      CapturedEnvironmentBoundary environment,
      DevOperatorAction action,
      byte[] canonicalRequest,
      byte[] ownerRequest) {
    outsideSql();
    Objects.requireNonNull(action);
    byte[] canonical = boundedCopy(canonicalRequest);
    byte[] wire = boundedCopy(ownerRequest);
    action.requireRequestBytes(canonical);
    readback.requireExactRequest(action, canonical.clone(), wire.clone());
    return actors.withCurrentDevOperator(
        compactJwt,
        action.tenantId(),
        environment,
        current -> {
          requireActor(action, current);
          requireCompletedTenant(action);
          Stored original = readByOperation(action.operatorOperationId());
          if (original == null) return Optional.empty();
          requireExact(original, action);
          if (!Arrays.equals(original.canonicalRequest(), canonical)
              || !Arrays.equals(original.ownerRequest(), wire)) throw unavailable();
          return Optional.of(custody(original));
        });
  }

  /** Exact target-peer read; historical HELD does not authorize further dispatch. */
  DevOperatorCustody readCustody(
      DevOperatorAction.Kind kind, UUID targetOperationId, String requestDigest) {
    outsideSql();
    requireTarget(kind);
    return Objects.requireNonNull(
        transactions.execute(status -> {
          Record row =
              dsl.fetchOne(
                  "SELECT * FROM " + TABLE + " WHERE kind = ? AND target_operation_id = ?",
                  kind.name(),
                  targetOperationId);
          Stored stored = requireStored(decode(row));
          if (!stored.grant().action().requestDigest().equals(requestDigest)) throw unavailable();
          return custody(stored);
        }));
  }

  /** Read only this dedicated install's unique actual settled birth and initial Draft. */
  DevInitialDraftCreationReceipt firstWalkBirth() {
    outsideSql();
    AccountDevOperatorInvocation.requireCurrent();
    return Objects.requireNonNull(transactions.execute(status -> firstWalkBirthInTransaction()));
  }

  private DevInitialDraftCreationReceipt firstWalkBirthInTransaction() {
    // Count BOTH owner families before matching. A second settled creation or original Draft
    // cannot be hidden by a filter on the selected tenant. Dedicated install only.
    var row =
        dsl.fetchOne(
            """
            WITH births AS (
                SELECT c.creation_operation_id,c.tenant_uuid,c.result_digest,c.result_payload,
                       i.initiating_account_uuid
                FROM account_dev_nonpaid_tenant_creation_completions c
                JOIN account_tenant_creation_original_intents i ON i.request_id=c.intent_request_id
                WHERE i.target_namespace='playable-dev' LIMIT 2),
              drafts AS (
                SELECT o.operator_operation_id,o.tenant_creation_operation_id,o.tenant_uuid,
                       o.actor_account_uuid,o.tenant_creation_receipt_digest
                FROM account_dev_operator_operations o
                JOIN account_dev_operator_settlements s USING (operator_operation_id)
                WHERE o.kind='CREATE_DRAFT' AND o.target_version_uuid IS NULL
                  AND s.outcome='COMMITTED' LIMIT 2)
            SELECT b.result_payload,b.result_digest,d.operator_operation_id
            FROM births b CROSS JOIN drafts d
            WHERE (SELECT count(*) FROM births)=1 AND (SELECT count(*) FROM drafts)=1
              AND b.creation_operation_id=d.tenant_creation_operation_id
              AND b.tenant_uuid=d.tenant_uuid AND b.initiating_account_uuid=d.actor_account_uuid
              AND b.result_digest=d.tenant_creation_receipt_digest
            """);
    if (row == null
        || !row.get("result_digest", String.class)
            .equals(DevOperatorAction.sha256(row.get("result_payload", byte[].class))))
      throw unavailable();
    var stored = requireStored(readByOperation(row.get("operator_operation_id", UUID.class)));
    if (stored.grant().action().kind() != DevOperatorAction.Kind.CREATE_DRAFT
        || stored.terminal() == null
        || stored.terminal().outcome() != DevOperatorCustody.Outcome.COMMITTED) throw unavailable();
    var receipt = DevInitialDraftCreationGrpcCodec.decodeReceipt(stored.terminal().receiptBytes());
    if (!receipt.request().action().equals(stored.grant().action())
        || !receipt.originalGrantDigest().equals(stored.grant().digest())
        || !receipt.digest().equals(stored.terminal().receiptDigest())
        || !Arrays.equals(receipt.request().canonicalBytes(), stored.ownerRequest()))
      throw unavailable();
    requireCompletedTenant(stored.grant().action());
    return receipt;
  }

  /**
   * Definitely refuses a player who has not joined this world or may not play in it, and a name
   * that another character of this world has.
   */
  void requireAssignable(UUID tenant, UUID player, String name) {
    outsideSql();
    AccountDevOperatorInvocation.requireCurrent();
    transactions.executeWithoutResult(status -> {
      requireEligiblePlayerInTransaction(tenant, player);
      requireFreeNameInTransaction(tenant, name);
    });
  }

  /** An undecided order keeps its name, because Entity may still create that character. */
  private void requireFreeNameInTransaction(UUID tenant, String name) {
    for (byte[] order :
        dsl.fetch(
                """
                SELECT operation.owner_request FROM account_dev_operator_operations operation
                LEFT JOIN account_dev_operator_settlements settled USING (operator_operation_id)
                WHERE operation.kind = 'ASSIGN_PRESEEDED' AND operation.tenant_uuid = ?
                  AND settled.outcome IS DISTINCT FROM 'NOT_APPLIED'
                """,
                tenant)
            .getValues("owner_request", byte[].class)) {
      if (displayName(order).equalsIgnoreCase(name)) throw new NameTaken();
    }
  }

  private static String displayName(byte[] assignment) {
    try {
      return AssignPreseededActorRequest.parseFrom(assignment).getCorePayload().getDisplayName();
    } catch (InvalidProtocolBufferException malformed) {
      throw new IllegalStateException("Retained assignment order is unreadable", malformed);
    }
  }

  /** The decision Entity asks of Account's staging owner again before it assigns anything. */
  private void requireEligiblePlayerInTransaction(UUID tenant, UUID player) {
    if (dsl.fetchOne(
            """
            SELECT 1 FROM account_tenant_membership member
            JOIN accounts account ON account.id = member.account_id
            WHERE account.account_uuid = ? AND account.lifecycle_state = 'active'
              AND member.tenant_uuid = ? AND member.lifecycle_state = 'ACTIVE'
              AND member.gameplay_admission_allowed
            """,
            player,
            tenant)
        == null) throw new PlayerNotEligible();
  }

  /** Operator-only preflight, no grant or receipt exposed before actual primary authentication. */
  Optional<PreseededAssignmentOperationCodec.Result> findFirstWalkAssignment(UUID operation) {
    outsideSql();
    AccountDevOperatorInvocation.requireCurrent();
    return Objects.requireNonNull(
        transactions.execute(status -> {
          var stored = readByOperation(operation);
          return stored == null ? Optional.empty() : Optional.of(assignmentOperation(stored));
        }));
  }

  PreseededAssignmentOperationCodec.Result readCreatorAssignment(
      String jwt,
      CapturedEnvironmentBoundary environment,
      DevOperatorAction action,
      byte[] canonical,
      byte[] wire) {
    AccountDevOperatorInvocation.requireCurrent();
    var local =
        readLocalCustody(jwt, environment, action, canonical, wire)
            .orElseThrow(AccountDevOperatorAuthority::unavailable);
    return Objects.requireNonNull(
        transactions.execute(status -> {
          var stored = requireStored(readByOperation(action.operatorOperationId()));
          requireExact(stored, action);
          if (!custody(stored).equals(local)) throw unavailable();
          if (!Arrays.equals(stored.ownerRequest(), wire)) throw unavailable();
          return assignmentOperation(stored);
        }));
  }

  /** Narrow read-only existing assignment for actual Game Session. Never changes custody. */
  PreseededAssignmentOperationCodec.Result readPreseededOperation(UUID operationId) {
    outsideSql();
    var peer = GrpcPeerIdentity.current();
    if (peer == null
        || !"spiffe://firemud/ns/playable-dev/sa/game-session-service".equals(peer.uri())
        || SessionContext.hasAuthenticatedCallerContext()
        || SessionContext.isInternalService()
        || SessionContext.getServiceName() != null
        || SessionContext.getServiceInstanceId() != null
        || operationId == null
        || operationId.equals(new UUID(0, 0))) throw unavailable();
    return Objects.requireNonNull(
        transactions.execute(
            status -> assignmentOperation(requireStored(readByOperation(operationId)))));
  }

  private PreseededAssignmentOperationCodec.Result assignmentOperation(Stored stored) {
    var action = stored.grant().action();
    if (action.kind() != DevOperatorAction.Kind.ASSIGN_PRESEEDED) throw unavailable();
    var held = custody(stored);
    // An expired order stays readable: Entity refuses to apply it but may still settle one it
    // already applied.
    if (held.outcome() == DevOperatorCustody.Outcome.NOT_APPLIED) throw new AssignmentNotApplied();
    readback.requireExactRequest(
        action, stored.canonicalRequest().clone(), stored.ownerRequest().clone());
    return PreseededAssignmentOperationCodec.fromStored(
        action,
        stored.ownerRequest().clone(),
        stored.grant().digest(),
        stored.grant().validBeforeEpochMillis(),
        held.outcome(),
        stored.terminal() == null ? null : stored.terminal().receiptBytes(),
        stored.terminal() == null ? null : stored.terminal().receiptDigest());
  }

  /** Existing committed source-order hold plus genuine current original token/readback. */
  DevOperatorGrant requireCurrent(
      DevOperatorAction action, CapturedEnvironmentBoundary environment) {
    outsideSql();
    requireTarget(action.kind());
    Stored before =
        Objects.requireNonNull(
            transactions.execute(
                status -> requireStored(readByOperation(action.operatorOperationId()))));
    requireExact(before, action);
    if (before.terminal() != null || clock.millis() >= before.grant().validBeforeEpochMillis()) {
      throw unavailable();
    }
    return actors.withCurrentCommitted(
        action.actorAccountId(),
        action.tenantId(),
        before.grant().tokenJti(),
        environment,
        current -> {
          requireActor(action, current);
          requireCompletedTenant(action);
          fences.lockProducerSourcesNowait(current.source().sources());
          Stored actual = requireStored(readByOperation(action.operatorOperationId()));
          requireExact(actual, action);
          if (actual.terminal() != null
              || !before.grant().equals(actual.grant())
              || !Arrays.equals(actual.authorityPayload(), current.source().evidence())
              || !actual.sources().equals(current.source().sources())
              || clock.millis() >= actual.grant().validBeforeEpochMillis()) throw unavailable();
          return actual.grant();
        });
  }

  /** The creator's exact launch request and its still-current grant. */
  record HeldLaunch(OrdinaryFirstWalkLaunchRequest request, DevOperatorGrant grant) {}

  /** The same current-hold check, for a target that knows only the operator operation. */
  HeldLaunch requireCurrentLaunch(
      UUID operatorOperationId, CapturedEnvironmentBoundary environment) {
    Stored stored = readLaunch(operatorOperationId);
    var request = OrdinaryFirstWalkLaunchRequest.decode(stored.canonicalRequest());
    return new HeldLaunch(request, requireCurrent(stored.grant().action(), environment));
  }

  /** Cheap recheck between the steps of one issuance; it never replaces {@link #requireCurrent}. */
  void requireUnexpired(DevOperatorGrant grant) {
    if (clock.millis() >= grant.validBeforeEpochMillis()) throw unavailable();
  }

  /** Settles a launch by its operation, only from the receipt that this owner reads back. */
  DevOperatorCustody settleLaunch(UUID operatorOperationId) {
    return settle(readLaunch(operatorOperationId).grant().action());
  }

  private Stored readLaunch(UUID operatorOperationId) {
    outsideSql();
    requireTarget(DevOperatorAction.Kind.LAUNCH_FIRST_WALK);
    Stored stored =
        Objects.requireNonNull(
            transactions.execute(status -> requireStored(readByOperation(operatorOperationId))));
    if (stored.grant().action().kind() != DevOperatorAction.Kind.LAUNCH_FIRST_WALK) {
      throw unavailable();
    }
    return stored;
  }

  /**
   * Only an independently authenticated exact target terminal settles source custody. A missing,
   * ambiguous or expired target result never frees the hold. No RPC in the SQL settlement.
   */
  DevOperatorCustody settle(DevOperatorAction action) {
    outsideSql();
    requireTarget(action.kind());
    return settleFromTarget(action);
  }

  /**
   * Settles this install's own expired assignment for the private operator. Account's clock only
   * decides when to ask; Entity decides, and the hold ends only on what Entity then reads back.
   */
  void settleExpiredAssignment(DevOperatorAction action) {
    AccountDevOperatorInvocation.requireCurrent();
    outsideSql();
    if (action.kind() != DevOperatorAction.Kind.ASSIGN_PRESEEDED) throw unavailable();
    Stored held =
        Objects.requireNonNull(
            transactions.execute(
                status -> requireStored(readByOperation(action.operatorOperationId()))));
    requireExact(held, action);
    if (held.terminal() != null || clock.millis() < held.grant().validBeforeEpochMillis()) return;
    settleExpired(held);
  }

  /**
   * Settles at most one page of this install's expired holds after {@code after} and returns the
   * next start. It needs no creator, token or caller: each target gets only the exact request it
   * was first asked for, and decides under its own lock. A hold without a definite answer stays.
   */
  UUID settleExpired(UUID after, int limit) {
    outsideSql();
    var due =
        Objects.requireNonNull(
            transactions.execute(status ->
                dsl.fetch(
                        """
                        SELECT operator_operation_id FROM account_dev_operator_operations held
                        WHERE operator_operation_id > ? AND valid_before_epoch_millis <= ?
                          AND NOT EXISTS (SELECT 1 FROM account_dev_operator_settlements settled
                            WHERE settled.operator_operation_id = held.operator_operation_id)
                        ORDER BY operator_operation_id LIMIT ?
                        """,
                        after,
                        clock.millis() - EXPIRED_GRACE_MILLIS,
                        limit)
                    .map(row -> row.get("operator_operation_id", UUID.class))));
    for (UUID operation : due) {
      try {
        Stored held = requireStored(transactions.execute(status -> readByOperation(operation)));
        if (held.terminal() == null) settleExpired(held);
      } catch (RuntimeException unresolved) {
        // Repeated every sweep, so without a stack trace.
        LOGGER.warn(
            "Expired developer operation {} stays held and will be retried: {}",
            operation,
            unresolved.toString());
      }
    }
    return due.size() < limit ? new UUID(0L, 0L) : due.getLast();
  }

  private void settleExpired(Stored held) {
    readback.resolveExpired(
        held.grant(), held.canonicalRequest().clone(), held.ownerRequest().clone());
    settleFromTarget(held.grant().action());
  }

  private DevOperatorCustody settleFromTarget(DevOperatorAction action) {
    Stored before =
        Objects.requireNonNull(
            transactions.execute(
                status -> requireStored(readByOperation(action.operatorOperationId()))));
    requireExact(before, action);
    if (before.terminal() != null) return custody(before);
    readback.requireExactRequest(
        action, before.canonicalRequest().clone(), before.ownerRequest().clone());
    DevOperatorTerminal terminal =
        Objects.requireNonNull(
            readback.readOriginal(
                before.grant(), before.canonicalRequest().clone(), before.ownerRequest().clone()));
    if (!action.equals(terminal.action())) throw unavailable();
    return Objects.requireNonNull(
        transactions.execute(status -> {
          fences.lockProducerSourcesNowait(before.sources());
          Stored current = requireStored(readByOperation(action.operatorOperationId()));
          requireExact(current, action);
          if (!before.grant().equals(current.grant())
              || !before.sources().equals(current.sources())) {
            throw unavailable();
          }
          if (current.terminal() == null) {
            if (dsl.execute(
                    """
                    INSERT INTO account_dev_operator_settlements
                        (operator_operation_id, action_digest, outcome, receipt_bytes, receipt_digest)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    action.operatorOperationId(),
                    action.digest(),
                    terminal.outcome().name(),
                    terminal.receiptBytes(),
                    terminal.receiptDigest())
                != 1) throw unavailable();
            current = requireStored(readByOperation(action.operatorOperationId()));
          }
          if (!sameTerminal(current.terminal(), terminal)) throw unavailable();
          return custody(current);
        }));
  }

  private void requireCompletedTenant(DevOperatorAction action) {
    if (dsl.fetchOne(
            """
            SELECT 1 FROM account_dev_nonpaid_tenant_creation_completions c
            JOIN account_tenant_creation_original_intents i ON i.request_id = c.intent_request_id
            WHERE c.creation_operation_id = ? AND c.tenant_uuid = ? AND c.result_digest = ?
              AND i.initiating_account_uuid = ? AND i.target_namespace = 'playable-dev'
            """,
            action.tenantCreationOperationId(),
            action.tenantId(),
            action.tenantCreationReceiptDigest(),
            action.actorAccountId())
        == null) throw unavailable();
  }

  private static void requireActor(
      DevOperatorAction action, AccountControlUiActorService.Current current) {
    if (!action.actorAccountId().equals(current.stored().accountId)
        || !action.tenantId().equals(current.stored().tenantId())
        || !action.actorAccountId().equals(current.source().actor())
        || !action.tenantId().equals(current.source().tenant())
        || !current
            .source()
            .scopedRoles()
            .equals(Map.of(action.tenantId().toString(), List.of("tenantAdmin"))))
      throw unavailable();
  }

  private Stored readByOperation(UUID operationId) {
    return decode(
        dsl.fetchOne("SELECT * FROM " + TABLE + " WHERE operator_operation_id = ?", operationId));
  }

  private Stored decode(Record row) {
    if (row == null) return null;
    var action =
        new DevOperatorAction(
            DevOperatorAction.Kind.valueOf(row.get("kind", String.class)),
            row.get("operator_operation_id", UUID.class),
            row.get("target_operation_id", UUID.class),
            row.get("tenant_creation_operation_id", UUID.class),
            row.get("tenant_uuid", UUID.class),
            row.get("actor_account_uuid", UUID.class),
            row.get("target_account_uuid", UUID.class),
            row.get("target_version_uuid", UUID.class),
            row.get("tenant_creation_receipt_digest", String.class),
            row.get("request_digest", String.class));
    var grant =
        new DevOperatorGrant(
            action,
            row.get("token_jti", UUID.class),
            row.get("authority_digest", String.class),
            row.get("valid_before_epoch_millis", Long.class));
    byte[] canonical = row.get("canonical_request", byte[].class);
    byte[] wire = row.get("owner_request", byte[].class);
    byte[] authority = row.get("authority_payload", byte[].class);
    action.requireRequestBytes(canonical);
    if (!Arrays.equals(action.canonicalBytes(), row.get("action_bytes", byte[].class))
        || !action.digest().equals(row.get("action_digest", String.class))
        || !Arrays.equals(grant.canonicalBytes(), row.get("grant_bytes", byte[].class))
        || !grant.digest().equals(row.get("grant_digest", String.class))
        || !grant.authorityDigest().equals(DevOperatorAction.sha256(authority)))
      throw unavailable();
    List<SourceEvidence> sources =
        dsl.fetch(
                """
                SELECT source_key, source_evidence FROM account_dev_operator_sources
                WHERE operator_operation_id = ? ORDER BY source_key COLLATE "C"
                """,
                action.operatorOperationId())
            .map(sourceRow -> {
              SourceEvidence source =
                  SourceEvidence.fromStored(sourceRow.get("source_evidence", byte[].class));
              if (!source.key().equals(sourceRow.get("source_key", String.class)))
                throw unavailable();
              return source;
            });
    if (sources.isEmpty()) throw unavailable();
    Record settled =
        dsl.fetchOne(
            """
            SELECT action_digest, outcome, receipt_bytes, receipt_digest
            FROM account_dev_operator_settlements WHERE operator_operation_id = ?
            """,
            action.operatorOperationId());
    DevOperatorTerminal terminal = null;
    if (settled != null) {
      terminal =
          new DevOperatorTerminal(
              action,
              DevOperatorCustody.Outcome.valueOf(settled.get("outcome", String.class)),
              settled.get("receipt_bytes", byte[].class));
      if (!action.digest().equals(settled.get("action_digest", String.class))
          || !terminal.receiptDigest().equals(settled.get("receipt_digest", String.class))) {
        throw unavailable();
      }
    }
    return new Stored(grant, canonical, wire, authority, sources, terminal);
  }

  private static Stored requireStored(Stored stored) {
    if (stored == null) throw unavailable();
    return stored;
  }

  private static void requireExact(Stored stored, DevOperatorAction action) {
    if (!stored.grant().action().equals(action)) throw unavailable();
  }

  private static boolean sameTerminal(DevOperatorTerminal a, DevOperatorTerminal b) {
    return a != null
        && a.action().equals(b.action())
        && a.outcome() == b.outcome()
        && Arrays.equals(a.receiptBytes(), b.receiptBytes());
  }

  private static DevOperatorCustody custody(Stored stored) {
    return stored.terminal() == null
        ? new DevOperatorCustody(stored.grant(), DevOperatorCustody.Outcome.HELD, null)
        : new DevOperatorCustody(
            stored.grant(), stored.terminal().outcome(), stored.terminal().receiptDigest());
  }

  private static byte[] boundedCopy(byte[] bytes) {
    if (bytes == null || bytes.length == 0 || bytes.length > 128 * 1024) throw unavailable();
    return bytes.clone();
  }

  private static void requireTarget(DevOperatorAction.Kind kind) {
    var peer = GrpcPeerIdentity.current();
    if (peer == null
        || !peer.isService(kind.targetService())
        || !peer.isInNamespace(DevOperatorAction.NAMESPACE)
        || !("spiffe://firemud/ns/" + DevOperatorAction.NAMESPACE + "/sa/" + kind.targetService())
            .equals(peer.uri())
        || SessionContext.hasAuthenticatedCallerContext()) throw unavailable();
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact current developer operator custody unavailable");
  }

  private record Stored(
      DevOperatorGrant grant,
      byte[] canonicalRequest,
      byte[] ownerRequest,
      byte[] authorityPayload,
      List<SourceEvidence> sources,
      DevOperatorTerminal terminal) {}
}
