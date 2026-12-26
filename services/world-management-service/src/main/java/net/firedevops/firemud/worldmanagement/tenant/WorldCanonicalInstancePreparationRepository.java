package net.firedevops.firemud.worldmanagement.tenant;

import com.google.protobuf.InvalidProtocolBufferException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalEvidence;
import net.firedevops.firemud.common.gamesession.OriginalStartSessionCurrentAttemptEvidenceGrpcCodec;
import net.firedevops.firemud.common.world.RoomTemplateRef;
import net.firedevops.firemud.common.world.WorldDraftStartLocationEvidence;
import net.firedevops.firemud.gamesession.v1.ReadOriginalStartSessionCurrentAttemptResponse;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalFrozenTopology.Request;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstancePreparation.Input;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstancePreparation.Result;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceTopologyPlan.Entry;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * World-owned storage for generation-free canonical instance materialization.
 *
 * <p>This repository is deliberately not registered as a Spring component. The only write path is
 * the current guarded World owner function, followed in the same transaction by exact association
 * retention. It reads the immutable frozen capture independently before writing and reconstructs
 * the exact result only after commit.
 */
public final class WorldCanonicalInstancePreparationRepository {
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  private final DSLContext dsl;
  private final TransactionTemplate transaction;
  private final TransactionTemplate intentTransaction;
  private final TransactionTemplate readTransaction;
  private final TransactionTemplate abortTransaction;
  private final int transactionTimeoutSeconds;
  private final WorldCanonicalInstanceAssociationRepository associationRepository;
  private final WorldCanonicalFrozenTopologyRepository frozenTopologyRepository;
  private final WorldAuthoredSourceIntakeRepository sourceIntakeRepository;
  private final WorldCompleteLaunchBindingRepository launchBindingRepository;
  private final WorldAuthoredVersionIdentityRepository versionIdentityRepository;
  private final PlatformTransactionManager transactionManager;
  private final long transactionTimeoutMillis;

  public WorldCanonicalInstancePreparationRepository(
      DSLContext dsl,
      PlatformTransactionManager transactionManager,
      WorldCanonicalInstanceAssociationRepository associationRepository,
      WorldCanonicalFrozenTopologyRepository frozenTopologyRepository,
      Duration transactionTimeout) {
    this.dsl = Objects.requireNonNull(dsl, "dsl");
    this.associationRepository =
        Objects.requireNonNull(associationRepository, "associationRepository");
    this.frozenTopologyRepository =
        Objects.requireNonNull(frozenTopologyRepository, "frozenTopologyRepository");
    sourceIntakeRepository = new WorldAuthoredSourceIntakeRepository(dsl);
    launchBindingRepository = new WorldCompleteLaunchBindingRepository(dsl);
    versionIdentityRepository = new WorldAuthoredVersionIdentityRepository(dsl);
    Objects.requireNonNull(transactionTimeout, "transactionTimeout");
    if (transactionTimeout.compareTo(Duration.ofSeconds(1)) < 0
        || transactionTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
      throw new IllegalArgumentException(
          "World execution transaction timeout must be selected from 1 second through 5 minutes");
    }
    transactionTimeoutSeconds = Math.toIntExact(transactionTimeout.toSeconds());
    transactionTimeoutMillis = transactionTimeout.toMillis();
    this.transactionManager = Objects.requireNonNull(transactionManager, "transactionManager");
    transaction = new TransactionTemplate(this.transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setTimeout(transactionTimeoutSeconds);
    intentTransaction = new TransactionTemplate(this.transactionManager);
    intentTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    intentTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    intentTransaction.setTimeout(transactionTimeoutSeconds);
    abortTransaction = new TransactionTemplate(this.transactionManager);
    abortTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    abortTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    abortTransaction.setTimeout(transactionTimeoutSeconds);
    readTransaction = new TransactionTemplate(this.transactionManager);
    readTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    readTransaction.setReadOnly(true);
    readTransaction.setTimeout(transactionTimeoutSeconds);
  }

  /**
   * Read-only hint used solely to avoid applying fresh-installation preflight to a historical
   * COMMITTED retry. It is not authenticated replay or execution authority: the unchanged held
   * verifier and exact participation-bound retained-result read remain mandatory afterward.
   */
  public boolean hasRetainedCommittedCandidate(
      Input input, WorldCanonicalInstancePreparation.OriginalStartSessionOperationInput operation) {
    return readCommittedCandidate(input, operation).isPresent();
  }

  /**
   * Rebuilds the exact execution identity World retained for an already COMMITTED original
   * operation. It is integrity input for authenticated recovery, not permission.
   */
  public Optional<WorldCanonicalInstanceExecutionIdentity> readRetainedCommittedIdentity(
      Input input, WorldCanonicalInstancePreparation.OriginalStartSessionOperationInput operation) {
    return readCommittedCandidate(input, operation)
        .map(row -> {
          byte[] observationBytes = required(row, "original_attempt_evidence_bytes", byte[].class);
          final WorldCanonicalInstanceExecutionIdentity identity;
          try {
            var message =
                ReadOriginalStartSessionCurrentAttemptResponse.parseFrom(observationBytes);
            identity =
                new WorldCanonicalInstanceExecutionIdentity(
                    operation.originalPostAuthorizationTuple(),
                    required(row, "account_world_participation_id", UUID.class),
                    required(row, "account_world_participation_fence", Long.class),
                    operation.gameSessionOwnerMutationId(),
                    operation.gameSessionOwnerAttemptId(),
                    operation.gameSessionOwnerFence(),
                    OriginalStartSessionCurrentAttemptEvidenceGrpcCodec.fromResponse(
                        OriginalStartSessionCurrentAttemptEvidenceGrpcCodec.fromRequest(
                            message.getRequest()),
                        message),
                    input.canonicalGameInstanceId(),
                    inputJson(input),
                    observationBytes);
          } catch (InvalidProtocolBufferException | IllegalArgumentException malformed) {
            throw new InvalidPreparationEvidenceException(
                "Retained World execution observation is malformed", malformed);
          }
          identity.requireMatches(input, operation, inputJson(input));
          return identity;
        });
  }

  /** The committed result of an identity already verified through authenticated recovery. */
  Result readCommittedResult(Input input, WorldCanonicalInstanceExecutionIdentity identity) {
    return readCommittedResult(
        input,
        readExactExecution(identity)
            .operation()
            .filter(operation -> operation.state() == ExecutionState.COMMITTED)
            .orElseThrow(() ->
                new InvalidPreparationEvidenceException(
                    "Retained World execution is no longer COMMITTED")));
  }

  private Optional<Record> readCommittedCandidate(
      Input input, WorldCanonicalInstancePreparation.OriginalStartSessionOperationInput operation) {
    Objects.requireNonNull(input, "input");
    Objects.requireNonNull(operation, "operation");
    requireNoActiveTransaction("World committed preparation candidate read");
    String exactInput = inputJson(input);
    String inputDigest = digest(exactInput.getBytes(StandardCharsets.UTF_8));
    var evidence = input.gameSessionReadEvidence();
    return Objects.requireNonNull(
        readTransaction.execute(status -> {
          applyDatabaseTimeouts();
          return dsl.select(
                  DSL.field("account_world_participation_id"),
                  DSL.field("account_world_participation_fence"),
                  DSL.field("original_attempt_evidence_bytes"))
              .from("world_canonical_instance_execution")
              .where(
                  "target_namespace=? AND canonical_tenant_id=? AND control_plane_request_id=?"
                      + " AND canonical_game_instance_id=? AND operation_state='COMMITTED'"
                      + " AND original_post_authorization_tuple=?"
                      + " AND original_post_authorization_tuple_sha256=?"
                      + " AND game_session_owner_mutation_id=? AND game_session_owner_attempt_id=?"
                      + " AND game_session_owner_fence=? AND preparation_input_digest=?"
                      + " AND preparation_input_json=? AND original_attempt_evidence_bytes IS NOT NULL",
                  evidence.targetNamespace(),
                  evidence.canonicalTenantId(),
                  evidence.controlPlaneRequestId(),
                  input.canonicalGameInstanceId(),
                  operation.originalPostAuthorizationTuple(),
                  HexFormat.of().formatHex(sha256(operation.originalPostAuthorizationTuple())),
                  operation.gameSessionOwnerMutationId(),
                  operation.gameSessionOwnerAttemptId(),
                  operation.gameSessionOwnerFence(),
                  inputDigest,
                  exactInput)
              .fetchOptional()
              .map(row -> (Record) row);
        }));
  }

  /**
   * Reads the immutable result only when the exact typed operation is already COMMITTED. This
   * read-only historical retry does not require a current installation snapshot; all absent,
   * PENDING and ABORTED operations remain on the installation-guarded materialization path.
   */
  Optional<Result> readRetainedCommittedResult(
      Input input, WorldCanonicalInstancePreparationService.HeldCommitAuthority authority) {
    VerifiedPreparationInput verified =
        verifyPreparationInput(
            input, authority, "Canonical World preparation retained-result read");
    WorldCanonicalInstanceExecutionIdentity executionIdentity = verified.identity();

    Optional<ExecutionOperation> retained = readExactExecution(executionIdentity).operation();
    if (retained.isEmpty() || retained.orElseThrow().state() != ExecutionState.COMMITTED) {
      return Optional.empty();
    }
    return Optional.of(readCommittedResult(input, retained.orElseThrow()));
  }

  private record VerifiedPreparationInput(
      WorldCanonicalInstanceExecutionIdentity identity, String inputJson) {}

  private VerifiedPreparationInput verifyPreparationInput(
      Input input,
      WorldCanonicalInstancePreparationService.HeldCommitAuthority authority,
      String operation) {
    Objects.requireNonNull(input, "input");
    Objects.requireNonNull(authority, "authority");
    requireNoActiveTransaction(operation);
    WorldCanonicalInstanceExecutionIdentity executionIdentity =
        Objects.requireNonNull(
            authority.executionIdentity(),
            "Canonical preparation authority returned no typed World execution identity");
    if (!executionIdentity.hasOriginalAttemptEvidence()) {
      throw new WorldCanonicalInstancePreparationService.PreparationDeniedException(
          "Fresh World admission requires Account's exact original Game Session attempt observation");
    }
    String inputJson = inputJson(input);
    executionIdentity.requireMatches(input, inputJson);
    return new VerifiedPreparationInput(executionIdentity, inputJson);
  }

  /**
   * Runs the one owner transaction, then independently reads its committed immutable result. The
   * Account source-protection handle remains open through the transaction manager's commit path;
   * the stored original Game Session lease is checked separately at actual World admission.
   */
  public Result materialize(
      Input input, WorldCanonicalInstancePreparationService.HeldCommitAuthority authority) {
    VerifiedPreparationInput verified =
        verifyPreparationInput(input, authority, "Canonical World preparation");
    WorldCanonicalInstanceExecutionIdentity executionIdentity = verified.identity();
    String inputJson = verified.inputJson();
    String inputDigest = digest(inputJson.getBytes(StandardCharsets.UTF_8));

    ExecutionLookup lookup = readExactExecution(executionIdentity);
    Optional<ExecutionOperation> retained = lookup.operation();
    if (retained.isPresent()) {
      ExecutionOperation operation = retained.orElseThrow();
      if (operation.state() == ExecutionState.COMMITTED) {
        return readCommittedResult(input, operation);
      }
      if (operation.state() == ExecutionState.ABORTED) {
        throw new ConflictingPreparationException(
            "Exact original World execution is durably ABORTED and cannot be restarted");
      }
      throw new ConflictingPreparationException(
          "Exact original World execution has a retained PENDING intent; only serialized ABORTED recovery may resolve it");
    }

    if (!lookup.originalAuthorizationValidAtRead()) {
      throw new WorldCanonicalInstancePreparationService.PreparationDeniedException(
          "Original StartSession authorization expired; World may only read the exact operation or serialize ABORTED");
    }

    requireExactOriginalBindings(input);
    requireExactFrozenSource(input);
    authority.requireHeld();
    MaterializedInstance committed;
    try {
      long intentFence =
          persistExecutionIntent(inputJson, inputDigest, executionIdentity, authority);
      if (intentFence <= 0L) {
        return recoverSerializedExecution(input, executionIdentity);
      }

      Long claimedFence = claimExecutionIntent(executionIdentity, authority);
      if (claimedFence == null || claimedFence <= 0L || claimedFence != intentFence) {
        return recoverSerializedExecution(input, executionIdentity);
      }

      committed =
          transaction.execute(status -> {
            requireWritableReadCommittedTransaction();
            applyDatabaseTimeouts();
            authority.requireHeld();
            Record beginRow =
                dsl.fetchOne(
                    "SELECT world_begin_canonical_instance_execution_with_original_attempt(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS TIMESTAMPTZ), ?, ?)",
                    inputJson,
                    inputDigest,
                    executionIdentity.originalPostAuthorizationTuple(),
                    executionIdentity.accountWorldParticipationId(),
                    executionIdentity.accountWorldParticipationFence(),
                    executionIdentity.gameSessionOwnerAttemptId(),
                    executionIdentity.gameSessionOwnerFence(),
                    executionIdentity.canonicalGameInstanceId(),
                    intentFence,
                    executionIdentity.gameSessionOwnerMutationId(),
                    executionIdentity.originalAttemptReadRequestId(),
                    OffsetDateTime.ofInstant(
                        executionIdentity.originalGameSessionLeaseExpiresAt(),
                        java.time.ZoneOffset.UTC),
                    executionIdentity.originalAttemptEvidenceBytes(),
                    executionIdentity.originalAttemptEvidenceDigest());
            Long worldExecutionFence = beginRow == null ? null : beginRow.get(0, Long.class);
            if (worldExecutionFence == null || worldExecutionFence <= 0L) {
              return null;
            }
            Record row =
                Objects.requireNonNull(
                    fetchCanonicalPreparation(inputJson, inputDigest),
                    "Canonical preparation owner function returned no row");
            MaterializedInstance materialized =
                new MaterializedInstance(
                    required(row, "world_instance_id", Long.class),
                    required(row, "private_game_instance_key", Long.class));
            WorldCanonicalInstanceAssociation.Claim claim =
                new WorldCanonicalInstanceAssociation.Claim(
                    input.gameSessionReadRequest(),
                    input.gameSessionReadEvidence(),
                    materialized.worldInstanceId(),
                    input.completeLaunchBinding(),
                    input.versionIdentity());
            associationRepository.retainClaimInOwnerTransaction(claim);
            authority.requireHeld();
            dsl.fetch(
                "SELECT world_commit_canonical_instance_execution(?)",
                materialized.worldInstanceId());
            return materialized;
          });
    } catch (RuntimeException outcomeUncertain) {
      return recoverAfterUncertainWrite(input, executionIdentity, outcomeUncertain);
    }

    if (committed == null) {
      ExecutionOperation terminal =
          readExactExecution(executionIdentity)
              .operation()
              .orElseThrow(() ->
                  new InvalidPreparationEvidenceException(
                      "A serialized World execution disappeared before terminal readback"));
      if (terminal.state() == ExecutionState.COMMITTED) {
        return readCommittedResult(input, terminal);
      }
      throw new ConflictingPreparationException(
          "World execution reached a non-committed terminal state before materialization");
    }

    Result result =
        readOwnerPreparation(input)
            .orElseThrow(() ->
                new InvalidPreparationEvidenceException(
                    "Committed canonical World preparation has no independent result readback"));
    if (result.association().worldInstanceId() != committed.worldInstanceId()) {
      throw new InvalidPreparationEvidenceException(
          "Canonical World preparation readback differs from its committed owner row");
    }
    return result;
  }

  /**
   * Retains the full immutable operation identity in a short transaction before materialization.
   * The record is not permission: every new writer still needs a fresh Account participation and
   * must pass the DB-clock authorization and owner-lease checks after all World owner locks are
   * acquired.
   */
  private long persistExecutionIntent(
      String inputJson,
      String inputDigest,
      WorldCanonicalInstanceExecutionIdentity identity,
      WorldCanonicalInstancePreparationService.HeldCommitAuthority authority) {
    Long fence =
        intentTransaction.execute(status -> {
          requireWritableReadCommittedTransaction();
          applyDatabaseTimeouts();
          authority.requireHeld();
          Record intentRow =
              dsl.fetchOne(
                  "SELECT world_persist_canonical_instance_execution_intent_with_original_attempt(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS TIMESTAMPTZ), ?, ?)",
                  inputJson,
                  inputDigest,
                  identity.originalPostAuthorizationTuple(),
                  identity.accountWorldParticipationId(),
                  identity.accountWorldParticipationFence(),
                  identity.gameSessionOwnerAttemptId(),
                  identity.gameSessionOwnerFence(),
                  identity.canonicalGameInstanceId(),
                  identity.gameSessionOwnerMutationId(),
                  identity.originalAttemptReadRequestId(),
                  OffsetDateTime.ofInstant(
                      identity.originalGameSessionLeaseExpiresAt(), java.time.ZoneOffset.UTC),
                  identity.originalAttemptEvidenceBytes(),
                  identity.originalAttemptEvidenceDigest());
          return intentRow == null ? null : intentRow.get(0, Long.class);
        });
    if (fence == null) {
      throw new InvalidPreparationEvidenceException(
          "World execution intent transaction returned no fence result");
    }
    authority.requireHeld();
    return fence;
  }

  private Long claimExecutionIntent(
      WorldCanonicalInstanceExecutionIdentity identity,
      WorldCanonicalInstancePreparationService.HeldCommitAuthority authority) {
    Long fence =
        intentTransaction.execute(status -> {
          requireWritableReadCommittedTransaction();
          applyDatabaseTimeouts();
          authority.requireHeld();
          Record claimRow =
              dsl.fetchOne(
                  "SELECT world_claim_canonical_instance_execution_with_original_attempt(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS TIMESTAMPTZ), ?, ?)",
                  identity.preparationInputJson(),
                  identity.preparationInputDigest(),
                  identity.originalPostAuthorizationTuple(),
                  identity.accountWorldParticipationId(),
                  identity.accountWorldParticipationFence(),
                  identity.gameSessionOwnerAttemptId(),
                  identity.gameSessionOwnerFence(),
                  identity.canonicalGameInstanceId(),
                  identity.gameSessionOwnerMutationId(),
                  identity.originalAttemptReadRequestId(),
                  OffsetDateTime.ofInstant(
                      identity.originalGameSessionLeaseExpiresAt(), java.time.ZoneOffset.UTC),
                  identity.originalAttemptEvidenceBytes(),
                  identity.originalAttemptEvidenceDigest());
          return claimRow == null ? null : claimRow.get(0, Long.class);
        });
    authority.requireHeld();
    return fence;
  }

  /**
   * Exact read-only recovery lookup; it never invokes a writer or reassembles external source data.
   */
  public ExecutionLookup readExactExecution(WorldCanonicalInstanceExecutionIdentity identity) {
    Objects.requireNonNull(identity, "identity");
    requireNoActiveTransaction("World execution terminal read");
    Record row =
        readTransaction.execute(status -> {
          applyDatabaseTimeouts();
          return dsl.fetchOne(
              "SELECT clock.database_now, e.canonical_game_instance_id, original_post_authorization_tuple, "
                  + "original_post_authorization_tuple_sha256, account_world_participation_id, "
                  + "account_world_participation_fence, game_session_owner_attempt_id, "
                  + "game_session_owner_fence, game_session_owner_mutation_id, "
                  + "original_attempt_read_request_id, original_game_session_lease_expires_at, "
                  + "original_attempt_evidence_bytes, original_attempt_evidence_sha256, "
                  + "preparation_input_digest, preparation_input_json, "
                  + "world_execution_fence, operation_state, world_instance_id "
                  + "FROM (SELECT clock_timestamp() AS database_now) clock "
                  + "LEFT JOIN world_canonical_instance_execution e ON e.target_namespace=? "
                  + "AND e.canonical_tenant_id=? AND e.control_plane_request_id=?",
              identity.targetNamespace(),
              identity.canonicalTenantId(),
              identity.controlPlaneRequestId());
        });
    if (row == null) {
      throw new InvalidPreparationEvidenceException(
          "World exact-operation read returned no database-clock result");
    }
    boolean originalAuthorizationValidAtRead =
        identity
            .originalAuthorizationExpiry()
            .isAfter(required(row, "database_now", OffsetDateTime.class).toInstant());
    if (row.get("canonical_game_instance_id", UUID.class) == null) {
      return new ExecutionLookup(Optional.empty(), originalAuthorizationValidAtRead);
    }

    byte[] tupleBytes = required(row, "original_post_authorization_tuple", byte[].class);
    String tupleDigest = required(row, "original_post_authorization_tuple_sha256", String.class);
    if (!identity
            .canonicalGameInstanceId()
            .equals(required(row, "canonical_game_instance_id", UUID.class))
        || !MessageDigest.isEqual(tupleBytes, identity.originalPostAuthorizationTuple())
        || !HexFormat.of().formatHex(sha256(tupleBytes)).equals(tupleDigest)
        || !identity
            .accountWorldParticipationId()
            .equals(required(row, "account_world_participation_id", UUID.class))
        || identity.accountWorldParticipationFence()
            != required(row, "account_world_participation_fence", Long.class)
        || !identity
            .gameSessionOwnerAttemptId()
            .equals(required(row, "game_session_owner_attempt_id", UUID.class))
        || identity.gameSessionOwnerFence() != required(row, "game_session_owner_fence", Long.class)
        || !identity
            .preparationInputDigest()
            .equals(required(row, "preparation_input_digest", String.class))
        || !identity
            .preparationInputJson()
            .equals(required(row, "preparation_input_json", String.class))) {
      throw new ConflictingPreparationException(
          "World execution lookup differs from the exact original full identity");
    }
    UUID retainedMutationId = row.get("game_session_owner_mutation_id", UUID.class);
    UUID retainedObservationRequestId = row.get("original_attempt_read_request_id", UUID.class);
    OffsetDateTime retainedLeaseExpiry =
        row.get("original_game_session_lease_expires_at", OffsetDateTime.class);
    byte[] retainedObservation = row.get("original_attempt_evidence_bytes", byte[].class);
    String retainedObservationDigest = row.get("original_attempt_evidence_sha256", String.class);
    if (identity.hasOriginalAttemptEvidence()) {
      if (!identity.gameSessionOwnerMutationId().equals(retainedMutationId)
          || !identity.originalAttemptReadRequestId().equals(retainedObservationRequestId)
          || !identity
              .originalGameSessionLeaseExpiresAt()
              .equals(retainedLeaseExpiry == null ? null : retainedLeaseExpiry.toInstant())
          || !MessageDigest.isEqual(
              identity.originalAttemptEvidenceBytes(),
              retainedObservation == null ? new byte[0] : retainedObservation)
          || !identity.originalAttemptEvidenceDigest().equals(retainedObservationDigest)) {
        throw new ConflictingPreparationException(
            "World execution lookup differs from the exact Account-returned owner observation");
      }
    }
    long fence = required(row, "world_execution_fence", Long.class);
    String state = required(row, "operation_state", String.class);
    Long worldInstanceId = row.get("world_instance_id", Long.class);
    ExecutionState executionState;
    try {
      executionState = ExecutionState.valueOf(state);
    } catch (IllegalArgumentException unsupported) {
      throw new InvalidPreparationEvidenceException(
          "World execution row has an unsupported durable state", unsupported);
    }
    if ((executionState == ExecutionState.COMMITTED) != (worldInstanceId != null) || fence <= 0L) {
      throw new InvalidPreparationEvidenceException(
          "World execution terminal row has an incomplete result or fence");
    }
    return new ExecutionLookup(
        Optional.of(new ExecutionOperation(executionState, fence, worldInstanceId)),
        originalAuthorizationValidAtRead);
  }

  private Result recoverSerializedExecution(
      Input input, WorldCanonicalInstanceExecutionIdentity identity) {
    ExecutionOperation terminal =
        readExactExecution(identity)
            .operation()
            .orElseThrow(() ->
                new InvalidPreparationEvidenceException(
                    "Serialized World execution disappeared before terminal readback"));
    if (terminal.state() == ExecutionState.ABORTED) {
      throw new ConflictingPreparationException(
          "Exact original World execution is durably ABORTED and cannot be restarted");
    }
    if (terminal.state() != ExecutionState.COMMITTED) {
      throw new ConflictingPreparationException(
          "Exact original World execution remains PENDING and requires durable serialized ABORTED recovery");
    }
    return readCommittedResult(input, terminal);
  }

  private Result recoverAfterUncertainWrite(
      Input input,
      WorldCanonicalInstanceExecutionIdentity identity,
      RuntimeException outcomeUncertain) {
    ExecutionOperation operation;
    try {
      operation = readExactExecution(identity).operation().orElse(null);
    } catch (RuntimeException readFailure) {
      outcomeUncertain.addSuppressed(readFailure);
      throw outcomeUncertain;
    }
    if (operation == null || operation.state() == ExecutionState.PENDING) {
      // Exact readback is not permission to restart. The caller may only resolve this row through
      // the same-lock durable-abort operation.
      throw outcomeUncertain;
    }
    if (operation.state() == ExecutionState.ABORTED) {
      throw new ConflictingPreparationException(
          "Exact original World execution is durably ABORTED after the uncertain write",
          outcomeUncertain);
    }
    return readCommittedResult(input, operation);
  }

  private Result readCommittedResult(Input input, ExecutionOperation terminal) {
    Result result =
        readOwnerPreparation(input)
            .orElseThrow(() ->
                new InvalidPreparationEvidenceException(
                    "Exact COMMITTED World execution has no immutable preparation readback"));
    if (result.association().worldInstanceId() != terminal.worldInstanceId()) {
      throw new InvalidPreparationEvidenceException(
          "Exact COMMITTED World execution differs from its retained terminal result");
    }
    return result;
  }

  /**
   * Serializes an ABORTED terminal against the same request/target execution locks. Lock timeout
   * and transaction uncertainty propagate unchanged and are never converted to ABORTED.
   */
  public ExecutionOperation recordDurableAbort(WorldCanonicalInstanceExecutionIdentity identity) {
    Objects.requireNonNull(identity, "identity");
    requireNoActiveTransaction("World execution abort");
    Record row =
        Objects.requireNonNull(
            abortTransaction.execute(status -> {
              requireWritableReadCommittedTransaction();
              applyDatabaseTimeouts();
              if (identity.hasOriginalAttemptEvidence()) {
                return dsl.fetchOne(
                    "SELECT operation_state, world_execution_fence, world_instance_id "
                        + "FROM world_abort_canonical_instance_execution_with_original_attempt(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS TIMESTAMPTZ), ?, ?)",
                    identity.targetNamespace(),
                    identity.canonicalTenantId(),
                    identity.controlPlaneRequestId(),
                    identity.canonicalGameInstanceId(),
                    identity.preparationInputJson(),
                    identity.preparationInputDigest(),
                    identity.originalPostAuthorizationTuple(),
                    identity.accountWorldParticipationId(),
                    identity.accountWorldParticipationFence(),
                    identity.gameSessionOwnerAttemptId(),
                    identity.gameSessionOwnerFence(),
                    identity.gameSessionOwnerMutationId(),
                    identity.originalAttemptReadRequestId(),
                    OffsetDateTime.ofInstant(
                        identity.originalGameSessionLeaseExpiresAt(), java.time.ZoneOffset.UTC),
                    identity.originalAttemptEvidenceBytes(),
                    identity.originalAttemptEvidenceDigest());
              }
              return dsl.fetchOne(
                  "SELECT operation_state, world_execution_fence, world_instance_id "
                      + "FROM world_abort_canonical_instance_execution(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                  identity.targetNamespace(),
                  identity.canonicalTenantId(),
                  identity.controlPlaneRequestId(),
                  identity.canonicalGameInstanceId(),
                  identity.preparationInputJson(),
                  identity.preparationInputDigest(),
                  identity.originalPostAuthorizationTuple(),
                  identity.accountWorldParticipationId(),
                  identity.accountWorldParticipationFence(),
                  identity.gameSessionOwnerAttemptId(),
                  identity.gameSessionOwnerFence());
            }),
            "World abort transaction did not complete");
    String state = required(row, "operation_state", String.class);
    ExecutionState executionState = ExecutionState.valueOf(state);
    Long worldInstanceId = row.get("world_instance_id", Long.class);
    return new ExecutionOperation(
        executionState, required(row, "world_execution_fence", Long.class), worldInstanceId);
  }

  /** Compares with this database's clock, which also decides whether World admits an execution. */
  boolean databaseTimeReached(Instant instant) {
    return Boolean.TRUE.equals(
        dsl.fetchValue(
            "SELECT CAST(? AS TIMESTAMPTZ) <= clock_timestamp()",
            OffsetDateTime.ofInstant(instant, java.time.ZoneOffset.UTC)));
  }

  public enum ExecutionState {
    PENDING,
    COMMITTED,
    ABORTED
  }

  public record ExecutionOperation(
      ExecutionState state, long worldExecutionFence, Long worldInstanceId) {
    public ExecutionOperation {
      Objects.requireNonNull(state, "state");
      if (worldExecutionFence <= 0L
          || (state == ExecutionState.COMMITTED) != (worldInstanceId != null)) {
        throw new IllegalArgumentException("World execution operation state is incomplete");
      }
    }
  }

  public record ExecutionLookup(
      Optional<ExecutionOperation> operation, boolean originalAuthorizationValidAtRead) {
    public ExecutionLookup {
      Objects.requireNonNull(operation, "operation");
    }
  }

  /**
   * Calls the current guarded owner writer inside its transaction and translates only its explicit
   * canonical-identity conflict signals. Throwing the domain exception here keeps the transaction
   * rollback behavior while leaving unrelated database uniqueness failures visible as such.
   */
  private Record fetchCanonicalPreparation(String inputJson, String inputDigest) {
    try {
      return dsl.fetchOne(
          "SELECT * FROM world_prepare_canonical_instance(?, ?)", inputJson, inputDigest);
    } catch (DuplicateKeyException | org.jooq.exception.DataAccessException exception) {
      throw translateCanonicalPreparationConflict(exception);
    }
  }

  static RuntimeException translateCanonicalPreparationConflict(RuntimeException exception) {
    for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sqlException
          && "23505".equals(sqlException.getSQLState())
          && isCanonicalPreparationConflictMessage(sqlException.getMessage())) {
        return new ConflictingPreparationException(
            "Canonical gameInstanceId is already bound to a different preparation", exception);
      }
    }
    return exception;
  }

  private static boolean isCanonicalPreparationConflictMessage(String message) {
    if (message == null) return false;
    String ownerMessage = message.lines().findFirst().orElse("");
    if (ownerMessage.startsWith("ERROR: ")) ownerMessage = ownerMessage.substring(7);
    return ownerMessage.equals(
            "Canonical gameInstanceId is already bound to a different preparation")
        || ownerMessage.equals("Canonical game instance or request identity is already reserved");
  }

  /** Independent exact read; lifecycle state is intentionally absent from the retained result. */
  public Optional<Result> readOwnerPreparation(Input input) {
    Objects.requireNonNull(input, "input");
    requireNoActiveTransaction("Canonical World preparation readback");
    WorldCanonicalInstancePreparation.requireExactReleaseGraph(
        input.completeLaunchBinding().evidence().releaseAttestation(), input.topologyPlan());
    String inputJson = inputJson(input);
    String inputDigest = digest(inputJson.getBytes(StandardCharsets.UTF_8));
    Record row =
        dsl.fetchOne(
            "SELECT canonical_game_instance_id, capture_id, graph_sha256, input_digest, input_json, "
                + "graph_bytes, world_instance_id, private_game_instance_key, region_count, zone_count, "
                + "room_count, exit_count, storage_status "
                + "FROM world_canonical_instance_preparation WHERE canonical_game_instance_id = ?",
            input.canonicalGameInstanceId());
    if (row == null) return Optional.empty();

    if (!inputDigest.equals(required(row, "input_digest", String.class))
        || !inputJson.equals(required(row, "input_json", String.class))
        || !input.captureId().equals(required(row, "capture_id", java.util.UUID.class))) {
      throw new ConflictingPreparationException(
          "Canonical gameInstanceId is already bound to a different complete preparation input");
    }
    byte[] graphBytes = required(row, "graph_bytes", byte[].class);
    String graphSha256 = required(row, "graph_sha256", String.class);
    if (!HexFormat.of().formatHex(sha256(graphBytes)).equals(graphSha256)) {
      throw new InvalidPreparationEvidenceException(
          "Retained canonical preparation graph bytes differ from their immutable digest");
    }

    WorldCanonicalInstanceAssociation association =
        associationRepository
            .readOwnerAssociation(input.canonicalGameInstanceId())
            .orElseThrow(() ->
                new InvalidPreparationEvidenceException(
                    "Canonical World preparation result lost its exact committed association"));
    if (!association.identity().equals(input.gameSessionReadEvidence().canonicalIdentity())
        || !association.completeLaunchBinding().equals(input.completeLaunchBinding())
        || !association.versionIdentity().equals(input.versionIdentity())
        || association.worldInstanceId() != required(row, "world_instance_id", Long.class)) {
      throw new InvalidPreparationEvidenceException(
          "Canonical World preparation association differs from its complete immutable input");
    }

    int regions = required(row, "region_count", Integer.class);
    int zones = required(row, "zone_count", Integer.class);
    int rooms = required(row, "room_count", Integer.class);
    int exits = required(row, "exit_count", Integer.class);
    if (regions != input.topologyPlan().count(WorldCanonicalAuthoredGraph.Family.REGION)
        || zones != input.topologyPlan().count(WorldCanonicalAuthoredGraph.Family.ZONE)
        || rooms != input.topologyPlan().count(WorldCanonicalAuthoredGraph.Family.ROOM)
        || exits != input.topologyPlan().count(WorldCanonicalAuthoredGraph.Family.ROOM_EXIT)) {
      throw new InvalidPreparationEvidenceException(
          "Canonical World preparation readback omitted or added a selected topology family row");
    }
    var selector =
        input.completeLaunchBinding().evidence().releaseAttestation().worldStartLocationEvidence();
    RoomTemplateRef startLocation = null;
    Long runtimeRoomInstanceId = null;
    if (selector != null) {
      requireExactOriginalSelector(input, graphBytes);
      var receipt = parseStartLocationReceipt(selector.selectorReceiptBytes());
      try {
        runtimeRoomInstanceId =
            WorldCanonicalInstanceStartLocationReadback.requireMappedRoom(
                dsl, association, receipt.startLocation(), selector.canonicalBytes());
      } catch (
          WorldCanonicalInstanceStartLocationReadback.InvalidStartLocationReadbackException
              invalid) {
        throw new InvalidPreparationEvidenceException(invalid.getMessage(), invalid);
      }
      startLocation = receipt.startLocation();
    }
    return Optional.of(
        new Result(
            association,
            input.captureId(),
            graphSha256,
            inputDigest,
            regions,
            zones,
            rooms,
            exits,
            required(row, "storage_status", String.class),
            startLocation,
            runtimeRoomInstanceId));
  }

  private void requireExactFrozenSource(Input input) {
    WorldCanonicalFrozenTopology frozen =
        frozenTopologyRepository
            .readCommitted(input.topologyPlan().sourceBinding())
            .orElseThrow(() ->
                new InvalidPreparationEvidenceException(
                    "Canonical preparation input has no exact committed frozen topology"));
    WorldCanonicalInstanceTopologyPlan reconstructed =
        WorldCanonicalInstanceTopologyPlan.create(frozen);
    if (!frozen.captureId().equals(input.captureId())
        || !matchesCompleteFrozenSource(frozen.request(), input.topologyPlan().sourceBinding())
        || !reconstructed.entries().equals(input.topologyPlan().entries())
        || !reconstructed.regions().equals(input.topologyPlan().regions())
        || !reconstructed.zones().equals(input.topologyPlan().zones())
        || !reconstructed.rooms().equals(input.topologyPlan().rooms())
        || !reconstructed.roomExits().equals(input.topologyPlan().roomExits())
        || !reconstructed.generationRules().equals(input.topologyPlan().generationRules())
        || !reconstructed.spawnBindings().equals(input.topologyPlan().spawnBindings())) {
      throw new InvalidPreparationEvidenceException(
          "Canonical preparation plan differs from the full immutable capture row/payload/revision/source vector");
    }
    WorldCanonicalInstancePreparation.requireGenerationFree(reconstructed);
    WorldCanonicalInstancePreparation.requireExactReleaseGraph(
        input.completeLaunchBinding().evidence().releaseAttestation(), reconstructed);
    requireExactOriginalSelector(input, frozen.graphBytes());
  }

  /** Exact immutable Account/APPLIED/receipt readback; no mutable remote owner read. */
  private void requireExactOriginalSelector(Input input, byte[] graphBytes) {
    var evidence =
        input.completeLaunchBinding().evidence().releaseAttestation().worldStartLocationEvidence();
    if (evidence == null) return;
    var receipt = parseStartLocationReceipt(evidence.selectorReceiptBytes());
    try {
      WorldCanonicalInstanceStartLocationReadback.requireExactOriginalSelector(
          dsl, evidence, receipt, graphBytes);
    } catch (
        WorldCanonicalInstanceStartLocationReadback.InvalidStartLocationReadbackException invalid) {
      throw new InvalidPreparationEvidenceException(invalid.getMessage(), invalid);
    }
  }

  private static WorldDraftStartLocationEvidence parseStartLocationReceipt(byte[] stored) {
    try {
      return WorldDraftStartLocationEvidence.fromStored(stored);
    } catch (IllegalArgumentException invalid) {
      throw new InvalidPreparationEvidenceException(
          "Canonical preparation original selector receipt is invalid", invalid);
    }
  }

  /**
   * Compares every immutable value in a frozen request without relying on the enclosing plan's
   * object identity. The plan intentionally has no value equality of its own.
   */
  static boolean matchesCompleteFrozenSource(Request retained, Request supplied) {
    Objects.requireNonNull(retained, "retained");
    Objects.requireNonNull(supplied, "supplied");
    var retainedPlan = retained.plan();
    var suppliedPlan = supplied.plan();
    var retainedGraph = retainedPlan.graph();
    var suppliedGraph = suppliedPlan.graph();
    return retained.freeze().equals(supplied.freeze())
        && retainedPlan.binding().equals(suppliedPlan.binding())
        && retainedPlan.ownerBinding().equals(suppliedPlan.ownerBinding())
        && retainedGraph.tenantId().equals(suppliedGraph.tenantId())
        && retainedGraph.versionId().equals(suppliedGraph.versionId())
        && retainedGraph.freshGraphDeclaration().equals(suppliedGraph.freshGraphDeclaration())
        && retainedGraph.nodes().equals(suppliedGraph.nodes());
  }

  /** Reloads original World-owned source, launch-pair, and Version rows before allocation. */
  private void requireExactOriginalBindings(Input input) {
    var launch = input.completeLaunchBinding();
    var source = launch.sourceIntakeReceipt();
    var retainedSource =
        sourceIntakeRepository
            .read(source.targetNamespace(), source.intakeRequestId())
            .orElseThrow(() ->
                new InvalidPreparationEvidenceException(
                    "Canonical preparation has no exact committed World source intake"));
    if (!retainedSource.equals(source)) {
      throw new InvalidPreparationEvidenceException(
          "Canonical preparation source differs from its complete original immutable intake row");
    }

    var retainedBinding =
        launchBindingRepository
            .read(
                launch.targetNamespace(),
                launch.canonicalTenantId(),
                launch.controlPlaneRequestId())
            .orElseThrow(() ->
                new InvalidPreparationEvidenceException(
                    "Canonical preparation has no exact committed launch binding"));
    if (!retainedBinding.operationId().equals(launch.operationId())
        || !retainedBinding.targetNamespace().equals(launch.targetNamespace())
        || !retainedBinding.canonicalTenantId().equals(launch.canonicalTenantId())
        || !retainedBinding.worldSlug().equals(launch.worldSlug())
        || !retainedBinding.controlPlaneRequestId().equals(launch.controlPlaneRequestId())
        || !retainedBinding.intakeOperationId().equals(source.operationId())
        || !retainedBinding.intakeRequestId().equals(source.intakeRequestId())
        || retainedBinding.localTenantKey() != source.localTenantKey()
        || !retainedBinding.sourceOperationId().equals(source.sourceOperationId())
        || !retainedBinding.sourceEvidenceDigest().equals(source.sourceEvidenceDigest())
        || !retainedBinding.intakeReceiptDigest().equals(source.receiptDigest())
        || !retainedBinding.descriptorRequestDigest().equals(launch.descriptor().requestDigest())
        || !retainedBinding.descriptorResultDigest().equals(launch.descriptor().resultDigest())
        || !retainedBinding
            .releaseAttestationDigest()
            .equals(launch.evidence().releaseAttestation().evidenceDigest())
        || !retainedBinding.evidence().equals(launch.evidence())) {
      throw new InvalidPreparationEvidenceException(
          "Canonical preparation launch/source bytes differ from the original committed binding");
    }

    var version = input.versionIdentity();
    var retainedVersion =
        versionIdentityRepository
            .readByCanonicalVersion(
                version.targetNamespace(),
                version.canonicalTenantId(),
                version.worldSlug(),
                version.canonicalVersionId())
            .orElseThrow(() ->
                new InvalidPreparationEvidenceException(
                    "Canonical preparation has no exact committed source-qualified Version identity"));
    if (!retainedVersion.equals(version) || !retainedVersion.sourceIntakeReceipt().equals(source)) {
      throw new InvalidPreparationEvidenceException(
          "Canonical preparation Version/source evidence differs from its original immutable row");
    }
    requireExactPublishedTerminal(input);
  }

  /** A fresh preparation consumes only the exact retained PUBLISHED terminal release. */
  private void requireExactPublishedTerminal(Input input) {
    var source = input.topologyPlan().sourceBinding();
    var release = input.completeLaunchBinding().evidence().releaseAttestation();
    var selector = release.worldStartLocationEvidence();
    if (selector == null) {
      throw new InvalidPreparationEvidenceException(
          "Fresh canonical preparation requires the complete published World selector terminal");
    }
    Record row =
        dsl.fetchOne(
            "SELECT * " + "FROM world_design_publication_terminal WHERE publication_fence=?",
            source.freeze().publicationFence());
    if (row == null || !"PUBLISHED".equals(required(row, "outcome", String.class))) {
      throw new InvalidPreparationEvidenceException(
          "Fresh canonical preparation requires an exact PUBLISHED World owner terminal");
    }
    byte[] terminalBytes = required(row, "terminal_evidence_bytes", byte[].class);
    String terminalDigest = required(row, "terminal_evidence_digest", String.class);
    if (!digest(terminalBytes).substring("sha256:".length()).equals(terminalDigest)) {
      throw new InvalidPreparationEvidenceException(
          "Retained Game Design terminal evidence digest differs from its immutable bytes");
    }
    final GameDesignPublicationTerminalEvidence terminal;
    try {
      terminal = GameDesignPublicationTerminalEvidence.fromStored(terminalBytes);
    } catch (IllegalArgumentException invalid) {
      throw new InvalidPreparationEvidenceException(
          "Retained Game Design terminal evidence is not canonical", invalid);
    }
    var terminalRequest = new WorldPublicationTerminal.Request(terminal);
    var worldRequest = selector.request();
    if (terminal.outcome() != GameDesignPublicationTerminalEvidence.Outcome.PUBLISHED
        || !worldRequest.publicationFence().equals(required(row, "publication_fence", UUID.class))
        || !worldRequest.targetNamespace().equals(required(row, "target_namespace", String.class))
        || !worldRequest
            .canonicalTenantId()
            .equals(required(row, "canonical_tenant_id", UUID.class))
        || !worldRequest
            .canonicalVersionId()
            .equals(required(row, "canonical_version_id", UUID.class))
        || !worldRequest
            .publicationRequestId()
            .equals(required(row, "publication_request_id", String.class))
        || !worldRequest.requestDigest().equals(required(row, "request_digest", String.class))
        || !worldRequest
            .publishWorkflowId()
            .equals(required(row, "publish_workflow_id", String.class))
        || worldRequest.versionStateEpoch()
            != required(row, "freeze_version_state_epoch", Long.class)
        || !worldRequest.appliedCommitId().equals(required(row, "applied_commit_id", String.class))
        || !worldRequest.contentDigest().equals(required(row, "content_digest", String.class))
        || worldRequest.digestSchemaVersion()
            != required(row, "digest_schema_version", Integer.class)
        || !terminalRequest
            .releaseBundleRef()
            .equals(required(row, "published_release_bundle_ref", String.class))
        || !terminalRequest
            .releaseBundleDigest()
            .equals(required(row, "published_release_bundle_digest", String.class))
        || !Objects.equals(
            terminalRequest.publicationVersionStateEpoch(),
            required(row, "publication_version_state_epoch", Long.class))
        || !Arrays.equals(
            terminalRequest.operationBytes(), required(row, "operation_bytes", byte[].class))
        || !Arrays.equals(
            terminalRequest.worldEvidenceBytes(),
            required(row, "world_evidence_bytes", byte[].class))
        || !Arrays.equals(
            terminalRequest.releaseContentBytes(),
            required(row, "release_content_bytes", byte[].class))
        || !Arrays.equals(terminal.worldEvidence().canonicalBytes(), selector.canonicalBytes())) {
      throw new InvalidPreparationEvidenceException(
          "Retained terminal differs from the complete original World selector evidence");
    }
    requireExactPublishedRelease(terminal, release);
  }

  private static void requireExactPublishedRelease(
      GameDesignPublicationTerminalEvidence terminal,
      AuthoredWorldReleaseAttestationEvidence release) {
    var bundle = terminal.releaseContent();
    if (!AuthoredWorldReleaseAttestationEvidence.requiresWorldStartLocationEvidence(
            release.schemaVersion())
        || !bundle.canonicalTenantId().equals(release.canonicalTenantId())
        || !bundle.canonicalVersionId().equals(release.canonicalVersionId())
        || !bundle.attestationSchemaVersion().equals("v" + release.schemaVersion())
        || !bundle.publishedReleaseBundleRef().equals(release.publishedReleaseBundleRef())
        || terminal.publicationVersionStateEpoch() > release.versionStateEpoch()
        || !bundle.publishWorkflowId().equals(release.publishWorkflowId())
        || !bundle
            .publishWorkflowId()
            .equals(terminal.worldEvidence().request().publishWorkflowId())
        || !terminal.worldEvidence().request().appliedCommitId().equals(release.commitId())
        || !bundle.manifestHash().equals(release.manifestHash())
        || bundle.manifestSchemaVersion() != release.manifestSchemaVersion()
        || !bundle.requiredManifestAssetKeys().equals(release.requiredManifestAssetKeys())
        || !bundle.artifactDigests().equals(release.artifactDigests())
        || !bundle.commandDefinitions().equals(release.commandDefinitions())
        || !bundle.generationConfigRevision().equals(release.generationConfigRevision())
        || !matchesPublishedParticipants(
            bundle.participantDigests(), release.participantDigests())) {
      throw new InvalidPreparationEvidenceException(
          "Retained terminal ReleaseContent differs from the exact immutable launch release binding");
    }
  }

  private static boolean matchesPublishedParticipants(
      java.util.List<GameDesignPublicationTerminalEvidence.Participant> terminal,
      java.util.List<AuthoredWorldReleaseAttestationEvidence.Participant> release) {
    if (terminal.size() != AuthoredWorldReleaseAttestationEvidence.requiredParticipantOrder().size()
        || release.size() != terminal.size()) return false;
    for (int index = 0; index < terminal.size(); index++) {
      var actual = terminal.get(index);
      var expected = release.get(index);
      if (!actual.participantKey().equals(expected.participantKey())
          || !actual.scopeValue().equals(expected.scopeValue())
          || !Objects.equals(
              actual.baseVersionId(),
              expected.baseVersionIdPresent() ? expected.baseVersionId() : null)
          || !actual.appliedCommitId().equals(expected.appliedCommitId())
          || !actual.contentDigest().equals(expected.contentDigest())
          || actual.digestSchemaVersion() != expected.digestSchemaVersion()
          || !Objects.equals(
              actual.abilitySchemaDigest(),
              expected.abilitySchemaDigestPresent() ? expected.abilitySchemaDigest() : null)
          || actual.errorCode() != null && !actual.errorCode().isEmpty()
          || actual.errorMessage() != null) return false;
    }
    return true;
  }

  static String inputJson(Input input) {
    var request = input.gameSessionReadRequest();
    var evidence = input.gameSessionReadEvidence();
    var launch = input.completeLaunchBinding();
    var source = launch.sourceIntakeReceipt();
    var version = input.versionIdentity();
    var versionState = version.versionStateEvidence();
    var topology = input.topologyPlan();
    var topologySource = topology.sourceBinding();
    var owner = topologySource.plan().ownerBinding();
    var freeze = topologySource.freeze();

    Map<String, Object> root =
        object(
            "schemaVersion",
                launch.evidence().releaseAttestation().worldStartLocationEvidence() == null ? 3 : 4,
            "identity",
                object(
                    "canonicalGameInstanceId", evidence.canonicalGameInstanceId().toString(),
                    "targetNamespace", evidence.targetNamespace(),
                    "canonicalTenantId", evidence.canonicalTenantId().toString(),
                    "worldSlug", evidence.worldSlug(),
                    "playableStateNamespaceId", evidence.playableStateNamespaceId().toString(),
                    "playableStateScope", evidence.playableStateScope(),
                    "publicProduction", evidence.publicProduction(),
                    "canonicalRealmId", evidence.canonicalRealmId().toString(),
                    "catalogRevision", evidence.catalogRevision(),
                    "controlPlaneRequestId", evidence.controlPlaneRequestId()),
            "gameSessionReadRequest",
                object(
                    "targetNamespace", request.targetNamespace(),
                    "canonicalTenantId", request.canonicalTenantId().toString(),
                    "worldSlug", request.worldSlug(),
                    "canonicalGameInstanceId", request.canonicalGameInstanceId().toString(),
                    "controlPlaneRequestId", request.controlPlaneRequestId(),
                    "launchDescriptorId", request.launchDescriptorId(),
                    "expectedDescriptorRequestDigest", request.expectedDescriptorRequestDigest(),
                    "expectedDescriptorResultDigest", request.expectedDescriptorResultDigest(),
                    "expectedReleaseAttestationEvidenceDigest",
                        request.expectedReleaseAttestationEvidenceDigest()),
            "gameSessionReadEvidence",
                object(
                    "targetNamespace", evidence.targetNamespace(),
                    "canonicalTenantId", evidence.canonicalTenantId().toString(),
                    "worldSlug", evidence.worldSlug(),
                    "canonicalGameInstanceId", evidence.canonicalGameInstanceId().toString(),
                    "controlPlaneRequestId", evidence.controlPlaneRequestId(),
                    "launchDescriptorId", evidence.launchDescriptorId(),
                    "descriptorRequestDigest", evidence.descriptorRequestDigest(),
                    "descriptorResultDigest", evidence.descriptorResultDigest(),
                    "releaseAttestationEvidenceDigest", evidence.releaseAttestationEvidenceDigest(),
                    "playableStateNamespaceId", evidence.playableStateNamespaceId().toString(),
                    "playableStateScope", evidence.playableStateScope(),
                    "publicProduction", evidence.publicProduction(),
                    "canonicalRealmId", evidence.canonicalRealmId().toString(),
                    "catalogRevision", evidence.catalogRevision(),
                    "descriptorJson", evidenceJson(evidence.descriptor()),
                    "releaseAttestationJson", evidenceJson(evidence.releaseAttestation())),
            "launchBinding",
                object(
                    "schemaVersion", launch.schemaVersion(),
                    "operationId", launch.operationId().toString(),
                    "targetNamespace", launch.targetNamespace(),
                    "canonicalTenantId", launch.canonicalTenantId().toString(),
                    "worldSlug", launch.worldSlug(),
                    "controlPlaneRequestId", launch.controlPlaneRequestId(),
                    "descriptorRequestDigest", launch.descriptor().requestDigest(),
                    "descriptorResultDigest", launch.descriptor().resultDigest(),
                    "releaseAttestationDigest",
                        launch.evidence().releaseAttestation().evidenceDigest(),
                    "canonicalVersionId",
                        launch.evidence().releaseAttestation().canonicalVersionId().toString(),
                    "localTenantKey", source.localTenantKey(),
                    "intakeOperationId", source.operationId().toString(),
                    "intakeRequestId", source.intakeRequestId().toString(),
                    "sourceOperationId", source.sourceOperationId().toString(),
                    "sourceEvidenceDigest", source.sourceEvidenceDigest(),
                    "intakeRequestDigest", source.requestDigest(),
                    "intakeReceiptDigest", source.receiptDigest()),
            "versionIdentity",
                object(
                    "schemaVersion", version.schemaVersion(),
                    "operationId", version.operationId().toString(),
                    "canonicalVersionId", version.canonicalVersionId().toString(),
                    "localVersionKey", version.localVersionKey(),
                    "gameDesignVersionId", version.gameDesignVersionId(),
                    "versionState", versionState.versionState().name(),
                    "versionStateEpoch", versionState.versionStateEpoch(),
                    "evidenceDigest", versionState.evidenceDigest()),
            "sourceIntake",
                object(
                    "schemaVersion", source.schemaVersion(),
                    "targetNamespace", source.targetNamespace(),
                    "intakeRequestId", source.intakeRequestId().toString(),
                    "operationId", source.operationId().toString(),
                    "canonicalTenantId", source.canonicalTenantId().toString(),
                    "worldSlug", source.worldSlug(),
                    "sourceOperationId", source.sourceOperationId().toString(),
                    "sourceEvidenceDigest", source.sourceEvidenceDigest(),
                    "requestDigest", source.requestDigest(),
                    "receiptDigest", source.receiptDigest(),
                    "localTenantKey", source.localTenantKey(),
                    "sourceEvidence",
                        object(
                            "schemaVersion", source.source().schemaVersion(),
                            "registrationRequestId",
                                source.source().registrationRequestId().toString(),
                            "sourceOperationId", source.source().operationId().toString(),
                            "requestDigest", source.source().requestDigest(),
                            "canonicalTenantId", source.source().canonicalTenantId().toString(),
                            "tenantSlug", source.source().tenantSlug(),
                            "worldSlug", source.source().worldSlug(),
                            "worldDisplayName", source.source().worldDisplayName(),
                            "sourceGameRowId", source.source().sourceGameRowId(),
                            "sourceGameTenantKey", source.source().sourceGameTenantKey(),
                            "provenanceKind", source.source().provenanceKind(),
                            "evidenceDigest", source.source().evidenceDigest())),
            "topology",
                object(
                    "captureId", topology.captureId().toString(),
                    "targetNamespace", owner.targetNamespace(),
                    "canonicalTenantId", owner.canonicalTenantId().toString(),
                    "canonicalVersionId", owner.canonicalVersionId().toString(),
                    "versionIdentityOperationId", owner.versionIdentityOperationId().toString(),
                    "requestId", topologySource.plan().binding().requestId().toString(),
                    "commitId", topologySource.plan().binding().commitId().toString(),
                    "freezeRequestId", freeze.publicationRequestId(),
                    "publicationFence", freeze.publicationFence().toString(),
                    "publicationRequestDigest", freeze.requestDigest(),
                    "appliedCommitId", freeze.appliedCommitId(),
                    "planDigest",
                        topologySource.plan().binding().world().isPresent()
                            ? topologySource.plan().binding().digest()
                            : planDigest(topology.entries()),
                    "regionCount", topology.count(WorldCanonicalAuthoredGraph.Family.REGION),
                    "zoneCount", topology.count(WorldCanonicalAuthoredGraph.Family.ZONE),
                    "roomCount", topology.count(WorldCanonicalAuthoredGraph.Family.ROOM),
                    "exitCount", topology.count(WorldCanonicalAuthoredGraph.Family.ROOM_EXIT),
                    "generationRuleCount", topology.generationRules().size(),
                    "spawnBindingCount", topology.spawnBindings().size()));
    var selector = launch.evidence().releaseAttestation().worldStartLocationEvidence();
    if (selector != null) {
      root.put(
          "worldStartLocationEvidenceBase64",
          Base64.getEncoder().encodeToString(selector.canonicalBytes()));
    }
    try {
      return JSON.writeValueAsString(root);
    } catch (JacksonException exception) {
      throw new InvalidPreparationEvidenceException(
          "Canonical preparation input cannot be serialized exactly", exception);
    }
  }

  private static String planDigest(List<Entry> entries) {
    List<Map<String, Object>> rows = new ArrayList<>(entries.size());
    for (Entry entry : entries) {
      rows.add(
          object(
              "family", entry.identity().family().name(),
              "templateId", entry.identity().templateId().toString(),
              "inputPayload", entry.source().inputPayload(),
              "authoredRevisionBase64",
                  Base64.getEncoder()
                      .encodeToString(entry.source().authoredRevision().toByteArray()),
              "effectiveContentBase64",
                  Base64.getEncoder().encodeToString(entry.source().content().toByteArray())));
    }
    try {
      return digest(JSON.writeValueAsBytes(rows));
    } catch (JacksonException exception) {
      throw new InvalidPreparationEvidenceException(
          "Canonical topology source rows cannot be serialized exactly", exception);
    }
  }

  private static Map<String, Object> object(Object... values) {
    if (values.length % 2 != 0) throw new IllegalArgumentException("Map requires key/value pairs");
    Map<String, Object> result = new LinkedHashMap<>();
    for (int index = 0; index < values.length; index += 2) {
      result.put((String) values[index], values[index + 1]);
    }
    return result;
  }

  /**
   * Full typed evidence serialization, matching the closed World launch-binding persistence codec.
   */
  private static String evidenceJson(Object evidence) {
    try {
      return JSON.writeValueAsString(Objects.requireNonNull(evidence, "evidence"));
    } catch (JacksonException exception) {
      throw new InvalidPreparationEvidenceException(
          "Canonical preparation launch evidence cannot be serialized exactly", exception);
    }
  }

  private static String digest(byte[] bytes) {
    return "sha256:" + HexFormat.of().formatHex(sha256(bytes));
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  private void requireWritableReadCommittedTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Canonical World preparation requires its owner transaction");
    }
    Record state =
        Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT current_setting('transaction_isolation') AS isolation, "
                    + "current_setting('transaction_read_only') AS read_only"),
            "World transaction state query returned no row");
    if (!"read committed".equals(state.get("isolation", String.class))
        || !"off".equals(state.get("read_only", String.class))) {
      throw new IllegalStateException(
          "Canonical World preparation requires writable READ COMMITTED isolation");
    }
  }

  private void applyDatabaseTimeouts() {
    String timeout = transactionTimeoutMillis + "ms";
    dsl.fetchValue("SELECT set_config('statement_timeout', ?, TRUE)", timeout);
    dsl.fetchValue("SELECT set_config('lock_timeout', ?, TRUE)", timeout);
  }

  private static void requireNoActiveTransaction(String label) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(label + " must not join an ambient transaction");
    }
  }

  private static <T> T required(Record row, String name, Class<T> type) {
    T value = row.get(name, type);
    if (value == null) throw new InvalidPreparationEvidenceException("Missing " + name);
    return value;
  }

  private record MaterializedInstance(long worldInstanceId, long privateGameInstanceKey) {}

  public static class ConflictingPreparationException extends IllegalStateException {
    public ConflictingPreparationException(String message) {
      super(message);
    }

    public ConflictingPreparationException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  public static class InvalidPreparationEvidenceException extends IllegalStateException {
    public InvalidPreparationEvidenceException(String message) {
      super(message);
    }

    public InvalidPreparationEvidenceException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
