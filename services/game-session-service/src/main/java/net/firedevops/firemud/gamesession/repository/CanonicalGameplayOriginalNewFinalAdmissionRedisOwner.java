package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.Selector;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unregistered manual Redis owner for the final original-NEW session compare-and-set.
 *
 * <p>The caller supplies the complete flow evidence. This owner checks its exact target and OPEN
 * source values, performs one seven-key tenant-slot CAS, then independently reads back the
 * finalized session, three installed indexes, and both unchanged OPEN barriers. A script reply
 * alone never yields a {@link Readback}; this component does not prove the complete Account or
 * issuer flow.
 */
final class CanonicalGameplayOriginalNewFinalAdmissionRedisOwner {
  private static final Logger LOG =
      LoggerFactory.getLogger(CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.class);
  static final long CAPACITY_EXECUTION_AUTHORIZED = 3L;
  static final long CAPACITY_EXECUTION_CLOSED = 4L;
  static final long CAPACITY_EXECUTION_FENCED_INDETERMINATE = 5L;
  static final long CAPACITY_EXECUTION_AUTHORIZED_OBSERVED = 6L;
  static final long CAPACITY_EXECUTION_CLOSED_OBSERVED = 7L;
  static final long CAPACITY_EXECUTION_FENCED_INDETERMINATE_OBSERVED = 8L;
  static final long CAPACITY_EXECUTION_COMMITTED_OBSERVED = 9L;
  private static final long TRANSFER_RECEIPT_PREPARED = 1L;
  private static final long TRANSFER_RECEIPT_PREPARATION_OBSERVED = 2L;
  private static final long TRANSFER_RECEIPT_SEALED_CLOSED = 10L;
  private static final long TRANSFER_RECEIPT_SEALED_COMMITTED = 11L;

  private static final String PRINCIPAL = "gamesession_coord_app";
  private static final int MAX_SCRIPT_BYTES = 48 * 1024;
  private static final int MAX_BARRIER_JSON_BYTES = 16 * 1024;
  private static final long COMMAND_TIMEOUT_MILLIS = 5_000L;
  private static final long MAX_CANONICAL_SESSION_DURATION_MILLIS =
      CanonicalGameplayOriginalNewAuthenticatedSession.MAX_CANONICAL_SESSION_DURATION_MILLIS;
  private static final int MAX_ISSUER_PAYLOAD_BYTES =
      CanonicalGameplayIssuerAdmissionBarrierValue.MAX_BYTES;
  private static final String SESSION_PREFIX = "session:game:";
  private static final String ACCOUNT_PREFIX = "session:game:account-admission:";
  private static final String ISSUER_PREFIX = "session:game:issuer-admission:";
  private static final Set<String> ACCOUNT_FIELDS =
      CanonicalGameplayAccountInitialBarrierValue.FIELDS;
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private static final List<RedisScriptDescriptor.KeySpec> EXPECTED_KEYS =
      List.of(
          key("session", SESSION_PREFIX),
          key("characterIndex", "session:game:index:character:"),
          key("accountTenantIndex", "session:game:index:account-tenant:"),
          key("tenantIndex", "session:game:index:tenant:"),
          key("accountAdmissionBarrier", ACCOUNT_PREFIX),
          key("issuerAdmissionBarrier", ISSUER_PREFIX),
          key("capacityExecution", "session:game:capacity-execution:"));
  private static final List<RedisScriptDescriptor.ArgumentSpec> EXPECTED_ARGUMENTS =
      List.of(
          argument("tenantId"),
          argument("accountId"),
          argument("playableStateNamespaceId"),
          argument("characterId"),
          argument("gameInstanceId"),
          argument("sessionId"),
          argument("bindingGeneration"),
          argument("tenantGameplayTag"),
          argument("candidateBytes"),
          argument("characterProjectionBytes"),
          argument("templateBytes"),
          argument("canonicalSessionDurationMillis"),
          argument("accountOpenFieldsJSON"),
          argument("issuerOpenFieldsJSON"),
          argument("absoluteDeadlineMillis"),
          argument("issuerPayloadBytes"),
          argument("capacityExecutionBytes"),
          argument("capacityAction"),
          argument("capacityExecutionDigest"),
          argument("finalAdmissionAtMillis"),
          argument("finalContinuityExpiresAtMillis"));
  private static final List<RedisScriptDescriptor.OutcomeSpec> EXPECTED_OUTCOMES =
      List.of(
          outcome(
              "FINAL_ADMISSION_CREATED",
              RedisScriptDescriptor.OutcomeCategory.SUCCESS,
              RedisScriptDescriptor.MutationEffect.MUTATING),
          outcome(
              "FINAL_ADMISSION_REPLAY",
              RedisScriptDescriptor.OutcomeCategory.REPLAY,
              RedisScriptDescriptor.MutationEffect.NON_MUTATING),
          outcome(
              "CAPACITY_EXECUTION_AUTHORIZED",
              RedisScriptDescriptor.OutcomeCategory.SUCCESS,
              RedisScriptDescriptor.MutationEffect.MUTATING),
          outcome(
              "CAPACITY_EXECUTION_CLOSED",
              RedisScriptDescriptor.OutcomeCategory.SUCCESS,
              RedisScriptDescriptor.MutationEffect.MUTATING),
          outcome(
              "CAPACITY_EXECUTION_FENCED_INDETERMINATE",
              RedisScriptDescriptor.OutcomeCategory.SUCCESS,
              RedisScriptDescriptor.MutationEffect.MUTATING),
          outcome(
              "CAPACITY_EXECUTION_AUTHORIZED_OBSERVED",
              RedisScriptDescriptor.OutcomeCategory.REPLAY,
              RedisScriptDescriptor.MutationEffect.NON_MUTATING),
          outcome(
              "CAPACITY_EXECUTION_CLOSED_OBSERVED",
              RedisScriptDescriptor.OutcomeCategory.REPLAY,
              RedisScriptDescriptor.MutationEffect.NON_MUTATING),
          outcome(
              "CAPACITY_EXECUTION_FENCED_INDETERMINATE_OBSERVED",
              RedisScriptDescriptor.OutcomeCategory.REPLAY,
              RedisScriptDescriptor.MutationEffect.NON_MUTATING),
          outcome(
              "CAPACITY_EXECUTION_COMMITTED_OBSERVED",
              RedisScriptDescriptor.OutcomeCategory.REPLAY,
              RedisScriptDescriptor.MutationEffect.NON_MUTATING),
          outcome(
              "CURRENT_PHYSICAL_STATE_REFUSED",
              RedisScriptDescriptor.OutcomeCategory.STALE,
              RedisScriptDescriptor.MutationEffect.NON_MUTATING),
          outcome(
              "INVALID_ARGUMENTS",
              RedisScriptDescriptor.OutcomeCategory.VALIDATION_FAILURE,
              RedisScriptDescriptor.MutationEffect.NON_MUTATING));

  private final io.lettuce.core.RedisClient redisClient;
  private final RedisScriptCatalog catalog;
  private final Clock clock;
  private final CanonicalGameplayTenantGameplayTagRepository tenantTags;
  private final java.util.function.Supplier<StatefulRedisConnection<byte[], byte[]>>
      scopedConnection;
  private final java.util.function.LongSupplier remainingCommandMillis;
  private final OperationDeadline operationDeadline;
  private final OriginCustody originCustody;
  private final java.util.function.Consumer<java.util.concurrent.CompletableFuture<Void>>
      scopedClose;

  CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
      io.lettuce.core.RedisClient redisClient,
      RedisScriptCatalog catalog,
      Clock clock,
      CanonicalGameplayTenantGameplayTagRepository tenantTags) {
    this(redisClient, catalog, clock, tenantTags, null, null, null);
  }

  CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
      io.lettuce.core.RedisClient redisClient,
      RedisScriptCatalog catalog,
      Clock clock,
      CanonicalGameplayTenantGameplayTagRepository tenantTags,
      java.util.function.Supplier<StatefulRedisConnection<byte[], byte[]>> scopedConnection,
      java.util.function.LongSupplier remainingCommandMillis,
      java.util.function.Consumer<java.util.concurrent.CompletableFuture<Void>> scopedClose) {
    this(
        redisClient,
        catalog,
        clock,
        tenantTags,
        scopedConnection,
        remainingCommandMillis,
        scopedClose,
        null,
        null);
  }

  private CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
      io.lettuce.core.RedisClient redisClient,
      RedisScriptCatalog catalog,
      Clock clock,
      CanonicalGameplayTenantGameplayTagRepository tenantTags,
      java.util.function.Supplier<StatefulRedisConnection<byte[], byte[]>> scopedConnection,
      java.util.function.LongSupplier remainingCommandMillis,
      java.util.function.Consumer<java.util.concurrent.CompletableFuture<Void>> scopedClose,
      OperationDeadline operationDeadline,
      OriginCustody originCustody) {
    this.operationDeadline = operationDeadline;
    this.originCustody = originCustody;
    if ((scopedConnection == null) != (remainingCommandMillis == null)
        || (scopedConnection == null) != (scopedClose == null))
      throw new IllegalArgumentException(
          "Scoped connection, command budget and close must be supplied together");
    this.scopedConnection = scopedConnection;
    this.remainingCommandMillis = remainingCommandMillis;
    this.scopedClose = scopedClose;
    this.redisClient = Objects.requireNonNull(redisClient, "Configured Redis client is required");
    this.catalog = Objects.requireNonNull(catalog, "Manual Redis script catalog is required");
    this.clock = Objects.requireNonNull(clock, "Clock is required");
    this.tenantTags = Objects.requireNonNull(tenantTags, "Persisted tenant-tag owner is required");
  }

  /** Manual receiving composition only; never supplies authority from a fresh owner reread. */
  CanonicalGameplayOriginalNewFinalAdmissionRedisOwner forOrigin(
      CanonicalGameplayCapacityOrigin origin,
      CanonicalGameplayCapacityOriginRepository.Retained custody) {
    Objects.requireNonNull(origin);
    Objects.requireNonNull(custody);
    if (custody.state() != CanonicalGameplayCapacityOrigin.State.DISPATCH_CLAIMED
        && custody.state() != CanonicalGameplayCapacityOrigin.State.CLOSURE_CLAIMED)
      throw unavailable();
    return new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
        redisClient,
        catalog,
        clock,
        tenantTags,
        scopedConnection,
        remainingCommandMillis,
        scopedClose,
        operationDeadline,
        new OriginCustody(origin, custody));
  }

  private record OriginCustody(
      CanonicalGameplayCapacityOrigin origin,
      CanonicalGameplayCapacityOriginRepository.Retained custody) {}

  /**
   * Applies the provisional source's final tenant-slot CAS or recovers a committed source by exact
   * read-only physical inspection. Only independently verified postimages produce a private
   * readback capability.
   */
  Readback finalizeOriginalNewOnce(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayOriginalNewAuthenticatedSession.Template template,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen,
      OriginalNewCapacityExecution execution,
      long absoluteDeadlineMillis) {
    return finalizeOriginalNewOnce(
        source,
        template,
        accountOpen,
        issuerOpen,
        execution,
        OperationDeadline.start(clock, absoluteDeadlineMillis),
        null);
  }

  Readback finalizeOriginalNewOnce(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayOriginalNewAuthenticatedSession.Template template,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen,
      OriginalNewCapacityExecution execution,
      OperationDeadline deadline,
      CanonicalGameplayRegionLeaseOwner.OriginalNewFinalBindingCurrentness regionCurrent) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(deadline, "FINAL operation deadline");
    OperationDeadline grantDeadline = regionCurrent == null ? null : regionCurrent.grantDeadline();
    if (scopedConnection != null) {
      return boundedTo(deadline)
          .finalizeScoped(source, template, accountOpen, issuerOpen, execution, grantDeadline);
    }
    var privateTemplate =
        Objects.requireNonNull(template, "Authenticated session template is required")
            .copyForBoundedFinal();
    var templateClaimed = new java.util.concurrent.atomic.AtomicBoolean();
    try {
      return CanonicalGameplayOriginalNewCapacityExecutionBudget.runOwned(
          clock,
          deadline,
          budget -> {
            if (!templateClaimed.compareAndSet(false, true)) throw unavailable();
            try (privateTemplate) {
              return new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                      redisClient,
                      catalog,
                      clock,
                      tenantTags.forCapacityExecution(budget),
                      () ->
                          CanonicalGameplayOriginalNewCapacityExecutionOwner.connectForRead(
                              redisClient, budget),
                      budget::remainingMillis,
                      budget::awaitAsyncClose,
                      budget.deadline(),
                      originCustody)
                  .finalizeScoped(
                      source, privateTemplate, accountOpen, issuerOpen, execution, grantDeadline);
            }
          },
          Readback::close);
    } finally {
      if (templateClaimed.compareAndSet(false, true)) privateTemplate.close();
    }
  }

  private Readback finalizeScoped(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayOriginalNewAuthenticatedSession.Template template,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen,
      OriginalNewCapacityExecution execution,
      OperationDeadline grantDeadline) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(execution, "Exact Account capacity execution is required");
    Objects.requireNonNull(source, "Durable original NEW final-admission source is required");
    Objects.requireNonNull(template, "Authenticated session template is required");
    Objects.requireNonNull(accountOpen, "Current Account INITIAL OPEN proof is required");
    Objects.requireNonNull(issuerOpen, "Current issuer OPEN readback is required");

    byte[] candidateBytes = null;
    byte[] characterBytes = null;
    byte[] templateBytes = null;
    byte[] accountJson = null;
    byte[] issuerJson = null;
    byte[] issuerPayload = null;
    byte[] script = null;
    CanonicalGameplayOriginalNewAuthenticatedSession.Finalized finalized = null;
    try {
      CanonicalGameplayOriginalNewCandidate candidate = requireSource(source);
      requireExecutionBinding(source, execution);
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment =
          tenantTags.assignmentForTransition(candidate.transition().transitionId());
      requireAssignment(assignment, candidate);
      Keys keys = requireKeys(candidate, assignment, accountOpen.key(), execution);
      CanonicalGameplayIssuerAdmissionBarrierValue issuerValue =
          requireIssuerOpen(issuerOpen, candidate, assignment, keys.issuerAdmissionBarrier());
      requireAccountOpen(accountOpen, candidate, assignment, keys.accountAdmissionBarrier());

      long durationMillis = template.canonicalSessionDurationMillis();
      requireDuration(durationMillis);
      long nowMillis = clock.millis();
      if (operationDeadline.isExpired()) throw unavailable();
      requireCurrentOpenWindow(accountOpen, nowMillis);

      candidateBytes = candidate.canonicalBytes();
      if (candidateBytes.length == 0
          || candidateBytes.length > CanonicalGameplayOriginalNewCandidateCodec.MAX_CANDIDATE_BYTES
          || !candidate.exactlyMatches(candidateBytes)
          || !CanonicalGameplayOriginalNewCandidate.parseCanonical(candidateBytes)
              .equals(candidate)) {
        throw unavailable();
      }
      characterBytes = characterProjection(candidate);
      templateBytes = template.finalCasTemplateBytes();
      if (templateBytes.length == 0
          || templateBytes.length
              > CanonicalGameplayOriginalNewAuthenticatedSession.MAX_SESSION_BYTES) {
        throw unavailable();
      }
      accountJson = canonicalJson(accountOpen.exactFields());
      issuerJson = issuerMetadataJson(issuerValue);
      issuerPayload = issuerOpen.exactPhysicalPayload();
      if (issuerPayload.length == 0
          || issuerPayload.length > MAX_ISSUER_PAYLOAD_BYTES
          || !Arrays.equals(issuerPayload, issuerValue.exactBytes())) {
        throw unavailable();
      }

      byte[] finalBytes;
      if (source.transitionStatus()
          == net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot
              .Status.COMMITTED) {
        // A committed source has an immutable SQL final receipt. It can only recover the exact
        // complete session read-only; it must never recreate or replace from historical bytes.
        finalBytes =
            readExactPostimages(
                keys, candidate, accountOpen, issuerValue, characterBytes, execution);
      } else {
        RedisScriptDescriptor descriptor = requireDescriptor();
        script = scriptSource(descriptor);
        long result =
            execute(
                script,
                keys,
                candidate,
                assignment,
                candidateBytes,
                characterBytes,
                templateBytes,
                durationMillis,
                accountJson,
                issuerJson,
                issuerPayload,
                execution,
                "FINAL",
                () -> openMutationDeadline(accountOpen, grantDeadline),
                null,
                command -> {
                  requireCurrentOpenWindow(accountOpen, clock.millis());
                  return command.get();
                });
        if (result != 1L && result != 2L) throw unavailable();
        // FINAL already verified the two OPEN records in the atomic effect. Their later closure
        // must still allow exact positive-effect retention, before the coordinator checks serving.
        finalBytes = readExactPostimages(keys, candidate, null, null, characterBytes, execution);
      }
      try {
        if (operationDeadline.isExpired()) throw unavailable();
        // FINAL already checked the OPEN cutoff before writing. For a new effect, return the
        // exact postimage for durable retention even if OPEN expires before this read finishes.
        // The coordinator still checks currentness before confirmation or serving.
        if (source.transitionStatus()
            == net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot
                .Status.COMMITTED) {
          requireCurrentOpenWindow(accountOpen, clock.millis());
        }
        finalized = template.requireFinalizedReadback(finalBytes);
        String finalizedSessionSha256 = digest("SHA-256", finalBytes);
        if (!candidate.equals(finalized.candidate())
            || finalized.canonicalSessionDurationMillis() != durationMillis) {
          throw unavailable();
        }
        if (source.transitionStatus()
            == net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot
                .Status.COMMITTED) {
          CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionReceipt receipt =
              source
                  .finalReceipt()
                  .orElseThrow(CanonicalGameplayOriginalNewFinalAdmissionRedisOwner::unavailable);
          if (!receipt.finalSessionSha256().equals(finalizedSessionSha256)
              || receipt.admissionAtMillis() != finalized.admissionAtMillis()
              || receipt.continuityExpiresAtMillis() != finalized.continuityExpiresAtMillis()
              || receipt.sessionDurationMillis() != finalized.canonicalSessionDurationMillis()) {
            throw unavailable();
          }
        }
        Readback readback = new Readback(source, finalized, execution, finalizedSessionSha256);
        finalized = null;
        return readback;
      } finally {
        wipe(finalBytes);
      }
    } catch (RuntimeException failure) {
      if (finalized != null) finalized.close();
      throw unavailable(failure);
    } finally {
      wipe(candidateBytes);
      wipe(characterBytes);
      wipe(templateBytes);
      wipe(accountJson);
      wipe(issuerJson);
      wipe(issuerPayload);
      wipe(script);
    }
  }

  /**
   * Recovers only an already-applied original effect for durable SQL receipt/retention. Unlike
   * admission, recovery requires no fresh OPEN barrier, credential, or live private region grant.
   * It cannot submit Lua or make the recovered session newly admissible.
   */
  Readback readCommittedForRetention(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      OriginalNewCapacityExecution execution) {
    requireNoAmbientTransaction();
    var candidate = requireSource(source);
    requireExecutionBinding(source, execution);
    var assignment =
        tenantTags.readAssignmentForRetainedCapacityExecution(
            execution.transitionId(), execution.request().targetNamespace());
    requireAssignment(assignment, candidate);
    String accountKey =
        ACCOUNT_PREFIX
            + "{"
            + assignment.tenantGameplayTag()
            + "}:"
            + assignment.accountId()
            + ":"
            + assignment.playableStateNamespaceId();
    var keys = requireKeys(candidate, assignment, accountKey, execution);
    byte[] bytes =
        readExactPostimages(keys, candidate, null, null, characterProjection(candidate), execution);
    CanonicalGameplayOriginalNewAuthenticatedSession.Finalized finalized = null;
    try {
      finalized = CanonicalGameplayOriginalNewAuthenticatedSession.parseFinalized(bytes, clock);
      if (!candidate.equals(finalized.candidate())) throw unavailable();
      Readback readback = new Readback(source, finalized, execution, digest("SHA-256", bytes));
      finalized = null;
      return readback;
    } catch (RuntimeException failure) {
      throw unavailable(failure);
    } finally {
      if (finalized != null) finalized.close();
      wipe(bytes);
    }
  }

  long closeCapacityExecutionOnce(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment) {
    return closeCapacityExecutionOnce(
        execution, candidate, assignment, Math.addExact(clock.millis(), COMMAND_TIMEOUT_MILLIS));
  }

  /** Normal-handoff future exclusion only. A result is not an execution outcome. */
  PreparedTransferReceipt prepareTransferReceipt(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      long deadline) {
    return prepareTransferReceipt(
        execution, candidate, assignment, dispatch, OperationDeadline.start(clock, deadline));
  }

  PreparedTransferReceipt prepareTransferReceipt(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      OperationDeadline deadline) {
    return withinConnectionBudget(
        deadline,
        owner -> {
          ReceiptResult observed =
              owner.receiptAction(
                  "PREPARE", execution, candidate, assignment, dispatch, null, null);
          return new PreparedTransferReceipt(
              execution.digest(),
              dispatch.receiptId(),
              observed.nonce(),
              dispatch.incarnationDigest(),
              false,
              owner.operationDeadline);
        });
  }

  long applyTransferReceipt(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      long deadline) {
    return applyTransferReceipt(
        execution, candidate, assignment, dispatch, OperationDeadline.start(clock, deadline));
  }

  long applyTransferReceipt(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      OperationDeadline deadline) {
    return applyTransferReceipt(execution, candidate, assignment, dispatch, deadline, null);
  }

  long applyTransferReceipt(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      OperationDeadline deadline,
      Supplier<OperationDeadline> beforeApply) {
    if (!dispatch.sealed()) throw unavailable();
    return withinConnectionBudget(
        deadline,
        owner ->
            owner
                .receiptAction(
                    "APPLY_ONCE", execution, candidate, assignment, dispatch, null, beforeApply)
                .code());
  }

  static TransferReceiptReader retainedTransferReceiptReader(
      StatefulRedisConnection<byte[], byte[]> connection) {
    return new TransferReceiptReader(connection);
  }

  /** Owned by one transfer readback scope and never reused across physical connections. */
  static final class TransferReceiptReader {
    private final StatefulRedisConnection<byte[], byte[]> connection;
    private String scriptSha;

    private TransferReceiptReader(StatefulRedisConnection<byte[], byte[]> connection) {
      this.connection = Objects.requireNonNull(connection);
    }
  }

  long observeAppliedTransferReceipt(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      String expectedCommittedMetadata,
      long deadline,
      TransferReceiptReader retainedReader) {
    return observeAppliedTransferReceipt(
        execution,
        candidate,
        assignment,
        dispatch,
        expectedCommittedMetadata,
        OperationDeadline.start(clock, deadline),
        retainedReader);
  }

  long observeAppliedTransferReceipt(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      String expectedCommittedMetadata,
      OperationDeadline deadline,
      TransferReceiptReader retainedReader) {
    ReceiptResult result =
        withinConnectionBudget(
            deadline,
            owner ->
                owner.receiptAction(
                    "OBSERVE", execution, candidate, assignment, dispatch, retainedReader, null));
    byte[] expected = expectedCommittedMetadata == null ? null : ascii(expectedCommittedMetadata);
    if (!Arrays.equals(expected, result.committedMetadata())) throw unavailable();
    return result.code();
  }

  private ReceiptResult receiptAction(
      String action,
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      TransferReceiptReader retainedReader,
      Supplier<OperationDeadline> beforeApply) {
    requireNoAmbientTransaction();
    if (retainedReader != null && !"OBSERVE".equals(action)) throw unavailable();
    requireAssignment(assignment, candidate);
    requireExecutionBinding(candidate, execution);
    StatefulRedisConnection<byte[], byte[]> connection = null;
    Throwable operationFailure = null;
    try {
      commandWaitMillis();
      connection = retainedReader != null ? retainedReader.connection : scopedConnection.get();
      var commands = requireCommands(connection);
      requireNonReconnecting(connection);
      String sha;
      if (retainedReader != null && retainedReader.scriptSha != null) {
        sha = retainedReader.scriptSha;
      } else {
        sha = loadTransferReceiptScript(commands);
        if (retainedReader != null) retainedReader.scriptSha = sha;
      }
      String tenantGameplayTag = assignment.tenantGameplayTag();
      UUID admissionAttemptId = execution.request().admissionAttemptId();
      String actualAction = action;
      OperationDeadline mutationDeadline =
          "PREPARE".equals(action) || "APPLY_ONCE".equals(action)
              ? transferMutationDeadline(dispatch)
              : null;
      long wireDeadline = 1L; // Read-only receipt actions do not admit Redis mutations.
      UUID nonce;
      if ("PREPARE".equals(action)) {
        // Preparation uses one SQL-issued nonce and the original observation, without Redis TIME.
        long sampledAt = System.nanoTime();
        long remaining = mutationDeadline.remainingNanos();
        if (remaining <= TimeUnit.MILLISECONDS.toNanos(1)) throw unavailable();
        var submission =
            dispatch.issuePreparation(sampledAt + remaining - TimeUnit.MILLISECONDS.toNanos(1));
        if (submission == null) {
          nonce = dispatch.receiptId();
          actualAction = "READ_PREPARED";
        } else {
          nonce = submission.takeSubmission(dispatch.receiptItem(), dispatch.receiptId());
        }
      } else {
        nonce = dispatch.sealedNonce();
        if ("APPLY_ONCE".equals(action)) {
          // A closed mutation cutoff still permits exact inspection under the original operation.
          actualAction = "OBSERVE";
        }
      }
      byte[][] keys =
          new byte[][] {
            ascii(
                CanonicalGameplaySessionRedisKeys.capacityExecution(
                    tenantGameplayTag, admissionAttemptId)),
            ascii(
                CanonicalGameplaySessionRedisKeys.capacityTransferReceipt(
                    tenantGameplayTag, admissionAttemptId))
          };
      byte[][] arguments =
          new byte[][] {
            ascii(actualAction),
            execution.canonicalBytes(),
            ascii(execution.digest()),
            ascii(dispatch.receiptId().toString()),
            ascii(dispatch.incarnationDigest()),
            ascii(nonce.toString()),
            ascii(Long.toString(wireDeadline)),
            ascii(assignment.tenantGameplayTag()),
            ascii(assignment.tenantId().toString())
          };
      ApplyAdmission admission = null;
      if ("APPLY_ONCE".equals(action)
          && hasExactPreparedTransferReceipt(
              commands, sha, keys, arguments, nonce, mutationDeadline)) {
        admission = claimTransferApplyCutoff(commands, dispatch, mutationDeadline, beforeApply);
        if (admission != null) {
          actualAction = "APPLY";
          arguments[0] = ascii(actualAction);
          arguments[6] = ascii(Long.toString(admission.redisCutoff()));
        }
      }
      final String submittedAction = actualAction;
      final OperationDeadline admittedDeadline =
          admission == null ? mutationDeadline : admission.deadline();
      Object result =
          awaitCommand(() -> {
            // Check the identical admitted observation at dispatch, not just at
            // the SQL nonce/claim. Exact readback remains available without it.
            if (("PREPARE".equals(submittedAction) || "APPLY".equals(submittedAction))
                && admittedDeadline.isExpiredIncludingWallCutoff(clock)) {
              throw unavailable();
            }
            return commands.evalsha(sha, ScriptOutputType.MULTI, keys, arguments);
          });
      if (!(result instanceof List<?> values)
          || values.size() < 3
          || !(values.get(0) instanceof Long code)
          || !(values.get(1) instanceof byte[] nonceBytes)
          || !(values.get(2) instanceof byte[] stateBytes)) throw unavailable();
      byte[] committedMetadata = null;
      if ("OBSERVE".equals(submittedAction) && code == CAPACITY_EXECUTION_COMMITTED_OBSERVED) {
        if (values.size() != 4 || !(values.get(3) instanceof byte[] metadata)) throw unavailable();
        committedMetadata = metadata;
      } else if (values.size() != 3) {
        throw unavailable();
      }
      String returnedNonce = new String(nonceBytes, StandardCharsets.US_ASCII);
      UUID winner;
      try {
        winner = UUID.fromString(returnedNonce);
      } catch (IllegalArgumentException invalid) {
        throw unavailable();
      }
      if (!winner.toString().equals(returnedNonce) || winner.equals(new UUID(0, 0)))
        throw unavailable();
      String state = new String(stateBytes, StandardCharsets.US_ASCII);
      if ("PREPARE".equals(submittedAction) || "READ_PREPARED".equals(submittedAction)) {
        boolean created =
            "PREPARE".equals(submittedAction)
                && code == TRANSFER_RECEIPT_PREPARED
                && winner.equals(nonce);
        if (!"PREPARED".equals(state)
            || (!created && code != TRANSFER_RECEIPT_PREPARATION_OBSERVED)) throw unavailable();
        return new ReceiptResult(code, winner);
      }
      if (!"APPLIED".equals(state) || !winner.equals(nonce)) throw unavailable();
      if ("APPLY".equals(submittedAction)) {
        if (code == TRANSFER_RECEIPT_SEALED_CLOSED) code = CAPACITY_EXECUTION_CLOSED_OBSERVED;
        else if (code == TRANSFER_RECEIPT_SEALED_COMMITTED)
          code = CAPACITY_EXECUTION_COMMITTED_OBSERVED;
        else if (code == CAPACITY_EXECUTION_FENCED_INDETERMINATE)
          return new ReceiptResult(code, winner);
      } else if (!"OBSERVE".equals(submittedAction)) {
        throw unavailable();
      }
      if (code != CAPACITY_EXECUTION_CLOSED_OBSERVED
          && code != CAPACITY_EXECUTION_FENCED_INDETERMINATE_OBSERVED
          && code != CAPACITY_EXECUTION_COMMITTED_OBSERVED) throw unavailable();
      return new ReceiptResult(code, winner, committedMetadata);
    } catch (RuntimeException | Error failure) {
      operationFailure = failure;
      throw failure;
    } finally {
      if (connection != null && retainedReader == null) {
        var acquiredConnection = connection;
        closeTransferReceiptConnection(
            () ->
                scopedClose.accept(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.startRedisClose(
                        acquiredConnection)),
            operationFailure);
      }
    }
  }

  private boolean hasExactPreparedTransferReceipt(
      RedisAsyncCommands<byte[], byte[]> commands,
      String sha,
      byte[][] keys,
      byte[][] observationArguments,
      UUID sealedNonce,
      OperationDeadline mutationDeadline) {
    if (mutationDeadline.isExpiredIncludingWallCutoff(clock)) return false;
    byte[][] probeArguments = observationArguments.clone();
    probeArguments[0] = ascii("READ_PREPARED");
    Object readback;
    try {
      readback =
          boundedTo(mutationDeadline)
              .awaitCommand(
                  () -> commands.evalsha(sha, ScriptOutputType.MULTI, keys, probeArguments));
    } catch (IllegalStateException refusal) {
      if (!Thread.currentThread().isInterrupted()
          && mutationDeadline.isExpiredIncludingWallCutoff(clock)) return false;
      throw refusal;
    }
    return readback instanceof List<?> values
        && values.size() == 3
        && Long.valueOf(TRANSFER_RECEIPT_PREPARATION_OBSERVED).equals(values.get(0))
        && values.get(1) instanceof byte[] winner
        && Arrays.equals(winner, ascii(sealedNonce.toString()))
        && values.get(2) instanceof byte[] state
        && Arrays.equals(state, ascii("PREPARED"));
  }

  private String loadTransferReceiptScript(RedisAsyncCommands<byte[], byte[]> commands) {
    RedisScriptDescriptor descriptor = catalog.require("game-session.region-transfer-receipt.v1");
    if (!"game-session-service".equals(descriptor.owner())
        || !PRINCIPAL.equals(descriptor.principal())
        || descriptor.role() != RedisScriptDescriptor.RedisRole.COORDINATION
        || !"redis/lua/game-session-region-transfer-receipt.lua".equals(descriptor.resourcePath())
        || !List.of(
                key("capacityExecution", "session:game:capacity-execution:"),
                key("transferReceipt", "session:game:capacity-transfer-receipt:"))
            .equals(descriptor.keys())
        || !List.of(
                argument("action"),
                argument("capacityExecutionBytes"),
                argument("executionDigest"),
                argument("dispatchId"),
                argument("incarnationDigest"),
                argument("preparationNonce"),
                argument("absoluteDeadlineMillis"),
                argument("tenantGameplayTag"),
                argument("tenantId"))
            .equals(descriptor.arguments())
        || descriptor.category() != RedisScriptDescriptor.ScriptCategory.SESSION_CAS
        || descriptor.resetSensitivity() != RedisScriptDescriptor.ResetSensitivity.CLUSTER
        || descriptor.lossClass()
            != RedisScriptDescriptor.LossClass.EMPTY_REDIS_COLD_START_OR_RESET) throw unavailable();
    byte[] script = scriptSource(descriptor);
    try {
      requirePrincipal(awaitCommand(commands::aclWhoami));
      String sha = awaitCommand(() -> commands.scriptLoad(script));
      if (!digest("SHA-1", script).equals(sha)) throw unavailable();
      return sha;
    } finally {
      wipe(script);
    }
  }

  private record ApplyAdmission(long redisCutoff, OperationDeadline deadline) {}

  private ApplyAdmission claimTransferApplyCutoff(
      RedisAsyncCommands<byte[], byte[]> commands,
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch,
      OperationDeadline mutationDeadline,
      Supplier<OperationDeadline> beforeApply) {
    long oneMillisecond = TimeUnit.MILLISECONDS.toNanos(1);
    if (mutationDeadline.remainingNanos() <= oneMillisecond) return null;
    // Qualify the exact grant once, then preserve its remaining bound through
    // tenant TIME, the locked claim, commit admission, and dispatch.
    var admissionDeadline =
        beforeApply == null
            ? mutationDeadline
            : mutationDeadline.withLimit(Objects.requireNonNull(beforeApply.get()));
    if (admissionDeadline.remainingNanos() <= oneMillisecond) return null;
    long beforeSample = System.nanoTime();
    List<byte[]> time;
    try {
      time = boundedTo(admissionDeadline).awaitCommand(commands::time);
    } catch (IllegalStateException failedSample) {
      if (!Thread.currentThread().isInterrupted()
          && (admissionDeadline.isExpiredIncludingWallCutoff(clock)
              || admissionDeadline.remainingNanos() <= oneMillisecond)) {
        // No APPLY was claimed; the original operation may still observe the exact receipt.
        return null;
      }
      throw failedSample;
    }
    long redisNow = redisTimeMillis(time);
    long redisCutoff;
    try {
      redisCutoff = admissionDeadline.toRedisCutoff(clock, () -> redisNow);
    } catch (IllegalStateException elapsed) {
      // TIME was read successfully, but no whole mutation millisecond remains.
      return null;
    }
    long windowMillis = redisCutoff - redisNow;
    if (windowMillis <= 1L) return null;
    // Reserve the truncated fraction from Redis TIME when qualifying the durable claim.
    long claimCutoffNanos = beforeSample + TimeUnit.MILLISECONDS.toNanos(windowMillis - 1L);
    if (admissionDeadline.isExpiredIncludingWallCutoff(clock)
        || !dispatch.claimApply(claimCutoffNanos, admissionDeadline)
        || admissionDeadline.isExpiredIncludingWallCutoff(clock)) return null;
    return new ApplyAdmission(redisCutoff, admissionDeadline);
  }

  private OperationDeadline transferMutationDeadline(
      CanonicalGameplayRegionOwnerTransferRepository.FenceDispatch dispatch) {
    return operationDeadline
        .withLimit(dispatch.observationDeadline())
        .withWallLimit(clock, dispatch.observationExpiry());
  }

  static void closeTransferReceiptConnection(Runnable close, Throwable operationFailure) {
    try {
      close.run();
    } catch (RuntimeException | Error closeFailure) {
      if (operationFailure == null) throw closeFailure;
      if (operationFailure != closeFailure) operationFailure.addSuppressed(closeFailure);
    }
  }

  private static long redisTimeMillis(List<byte[]> reply) {
    if (reply == null || reply.size() != 2 || reply.get(0) == null || reply.get(1) == null) {
      throw unavailable();
    }
    try {
      long seconds = Long.parseLong(new String(reply.get(0), StandardCharsets.US_ASCII));
      long microseconds = Long.parseLong(new String(reply.get(1), StandardCharsets.US_ASCII));
      if (seconds <= 0 || microseconds < 0 || microseconds >= 1_000_000L) throw unavailable();
      return Math.addExact(Math.multiplyExact(seconds, 1_000L), microseconds / 1_000L);
    } catch (NumberFormatException | ArithmeticException invalid) {
      throw unavailable();
    }
  }

  private record ReceiptResult(long code, UUID nonce, byte[] committedMetadata) {
    private ReceiptResult(long code, UUID nonce) {
      this(code, nonce, null);
    }
  }

  static final class PreparedTransferReceipt {
    private final String executionDigest;
    private final UUID dispatchId;
    private final UUID nonce;
    private final String incarnation;
    private final boolean applied;
    private final OperationDeadline deadline;

    private PreparedTransferReceipt(
        String executionDigest,
        UUID dispatchId,
        UUID nonce,
        String incarnation,
        boolean applied,
        OperationDeadline deadline) {
      this.executionDigest = executionDigest;
      this.dispatchId = dispatchId;
      this.nonce = nonce;
      this.incarnation = incarnation;
      this.applied = applied;
      this.deadline = deadline;
    }

    void requireExact(OriginalNewCapacityExecution execution, UUID id, String expectedIncarnation) {
      if (!execution.digest().equals(executionDigest)
          || !dispatchId.equals(id)
          || !incarnation.equals(expectedIncarnation)
          || deadline.isExpired()) throw unavailable();
    }

    UUID nonce() {
      return nonce;
    }

    boolean applied() {
      return applied;
    }
  }

  long fenceCapacityExecutionOnce(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      UUID dispatchId,
      long deadline) {
    return fenceCapacityExecutionOnce(
        execution, candidate, assignment, dispatchId, OperationDeadline.start(clock, deadline));
  }

  long fenceCapacityExecutionOnce(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      UUID dispatchId,
      OperationDeadline deadline) {
    return fenceCapacityExecutionOnce(execution, candidate, assignment, dispatchId, deadline, null);
  }

  long fenceCapacityExecutionOnce(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      UUID dispatchId,
      OperationDeadline deadline,
      Runnable beforeFence) {
    return withinConnectionBudget(
        deadline,
        owner ->
            owner.terminalCapacityMutation(
                execution,
                candidate,
                assignment,
                "FENCE",
                dispatchId.toString(),
                beforeFence,
                Supplier::get));
  }

  long closeCapacityExecutionOnce(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      long deadline) {
    return closeCapacityExecutionOnce(
        execution, candidate, assignment, OperationDeadline.start(clock, deadline));
  }

  long closeCapacityExecutionOnce(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      OperationDeadline deadline) {
    return closeCapacityExecutionOnce(execution, candidate, assignment, deadline, Supplier::get);
  }

  long closeCapacityExecutionOnce(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      OperationDeadline deadline,
      Function<Supplier<RedisFuture<Long>>, RedisFuture<Long>> submit) {
    return withinConnectionBudget(
        deadline,
        owner ->
            owner.terminalCapacityMutation(
                execution, candidate, assignment, "CLOSE", "closure", null, submit));
  }

  private long terminalCapacityMutation(
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      String action,
      String payload,
      Runnable beforeMutation,
      Function<Supplier<RedisFuture<Long>>, RedisFuture<Long>> submit) {
    requireNoAmbientTransaction();
    requireAssignment(assignment, candidate);
    requireExecutionBinding(candidate, execution);
    String accountKey =
        ACCOUNT_PREFIX
            + "{"
            + assignment.tenantGameplayTag()
            + "}:"
            + assignment.accountId()
            + ":"
            + assignment.playableStateNamespaceId();
    var keys = requireKeys(candidate, assignment, accountKey, execution);
    byte[] script = scriptSource(requireDescriptor());
    try {
      return execute(
          script,
          keys,
          candidate,
          assignment,
          candidate.canonicalBytes(),
          characterProjection(candidate),
          ascii("{}"),
          1,
          ascii("{}"),
          ascii("{}"),
          ascii(payload),
          execution,
          action,
          () -> operationDeadline,
          beforeMutation,
          submit);
    } finally {
      wipe(script);
    }
  }

  PreparedCapacityInstall prepareCapacityInstall(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayOriginalNewAuthenticatedSession.Template template,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen,
      OriginalNewCapacityExecution execution,
      OperationDeadline deadline) {
    return boundedTo(Objects.requireNonNull(deadline, "INSTALL operation deadline"))
        .prepareCapacityInstallScoped(source, template, accountOpen, issuerOpen, execution);
  }

  private PreparedCapacityInstall prepareCapacityInstallScoped(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayOriginalNewAuthenticatedSession.Template template,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen,
      OriginalNewCapacityExecution execution) {
    PreparedInstall prepared = prepareInstall(source, template, accountOpen, issuerOpen, execution);
    byte[] script = scriptSource(requireDescriptor());
    byte[] templateBytes = null;
    StatefulRedisConnection<byte[], byte[]> connection = null;
    boolean preparedSuccessfully = false;
    try {
      templateBytes = template.finalCasTemplateBytes();
      byte[] candidateBytes = prepared.candidate().canonicalBytes();
      byte[] characterBytes = characterProjection(prepared.candidate());
      byte[] accountJson = canonicalJson(accountOpen.exactFields());
      byte[] issuerJson = issuerMetadataJson(prepared.issuerValue());
      byte[] issuerPayload = issuerOpen.exactPhysicalPayload();
      long durationMillis = template.canonicalSessionDurationMillis();
      commandWaitMillis();
      connection = scopedConnection.get();
      var commands = requireCommands(connection);
      String sha = loadScript(commands, script);
      requireNonReconnecting(connection);
      OperationDeadline mutationDeadline =
          openMutationDeadline(accountOpen, null)
              .withWallLimit(clock, execution.reservation().expiresAt().toEpochMilli());
      var sampleStarted = Deadline.after(0, TimeUnit.NANOSECONDS);
      long redisNow = redisTimeMillis(boundedTo(mutationDeadline).awaitCommand(commands::time));
      long wireDeadline = mutationDeadline.toRedisCutoff(clock, () -> redisNow);
      // Redis sampled TIME after this local anchor. Account for the wire cutoff's millisecond
      // rounding as well, so SQL cannot commit custody after the projected dispatch window.
      var readinessDeadline =
          mutationDeadline.withLimit(
              sampleStarted.offset(wireDeadline - redisNow - 1L, TimeUnit.MILLISECONDS));
      byte[] retainedTemplateBytes = templateBytes;
      var install =
          new PreparedCapacityInstall(
              connection,
              retainedTemplateBytes,
              readinessDeadline,
              accountOpen,
              () ->
                  executeLoaded(
                      commands,
                      sha,
                      prepared.keys(),
                      prepared.candidate(),
                      prepared.assignment(),
                      candidateBytes,
                      characterBytes,
                      retainedTemplateBytes,
                      durationMillis,
                      accountJson,
                      issuerJson,
                      wireDeadline,
                      0L,
                      0L,
                      issuerPayload,
                      execution,
                      "INSTALL",
                      readinessDeadline,
                      Supplier::get));
      preparedSuccessfully = true;
      return install;
    } catch (RuntimeException preparationFailure) {
      throw unavailable(preparationFailure);
    } finally {
      wipe(script);
      if (!preparedSuccessfully) {
        wipe(templateBytes);
        if (connection != null) closeScopedConnection(connection);
      }
    }
  }

  final class PreparedCapacityInstall implements AutoCloseable {
    private final StatefulRedisConnection<byte[], byte[]> connection;
    private final byte[] templateBytes;
    private final OperationDeadline mutationDeadline;
    private final CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen;
    private final java.util.function.LongSupplier command;

    private PreparedCapacityInstall(
        StatefulRedisConnection<byte[], byte[]> connection,
        byte[] templateBytes,
        OperationDeadline mutationDeadline,
        CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
        java.util.function.LongSupplier command) {
      this.connection = connection;
      this.templateBytes = templateBytes;
      this.mutationDeadline = mutationDeadline;
      this.accountOpen = accountOpen;
      this.command = command;
    }

    void requireReady() {
      if (!connection.isOpen() || mutationDeadline.isExpiredIncludingWallCutoff(clock)) {
        throw unavailable();
      }
      requireCurrentOpenWindow(accountOpen, clock.millis());
    }

    long dispatch() {
      requireNoAmbientTransaction();
      try {
        requireReady();
        return command.getAsLong();
      } catch (RuntimeException dispatchFailure) {
        throw unavailable(dispatchFailure);
      }
    }

    @Override
    public void close() {
      wipe(templateBytes);
      closeScopedConnection(connection);
    }
  }

  private PreparedInstall prepareInstall(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayOriginalNewAuthenticatedSession.Template template,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen,
      OriginalNewCapacityExecution execution) {
    requireNoAmbientTransaction();
    if (template == null
        || accountOpen == null
        || issuerOpen == null
        || execution == null
        || operationDeadline.isExpired()) throw unavailable();
    var candidate = requireSource(source);
    requireExecutionBinding(source, execution);
    var assignment = tenantTags.assignmentForTransition(candidate.transition().transitionId());
    requireAssignment(assignment, candidate);
    Keys keys = requireKeys(candidate, assignment, accountOpen.key(), execution);
    requireAccountOpen(accountOpen, candidate, assignment, keys.accountAdmissionBarrier());
    requireCurrentOpenWindow(accountOpen, clock.millis());
    CanonicalGameplayIssuerAdmissionBarrierValue issuerValue =
        requireIssuerOpen(issuerOpen, candidate, assignment, keys.issuerAdmissionBarrier());
    template.requireCapacityExecutionBinding(candidate, execution);
    return new PreparedInstall(candidate, assignment, keys, issuerValue);
  }

  static void requireExecutionBinding(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      OriginalNewCapacityExecution execution) {
    requireExecutionBinding(
        source.candidate(),
        source.candidateDigest(),
        source.regionAcknowledgement().executorFence().longValueExact(),
        execution);
  }

  static void requireExecutionBinding(
      CanonicalGameplayBindingInventoryRepository.OriginalNewRegionTopologyObservation source,
      OriginalNewCapacityExecution execution) {
    requireExecutionBinding(
        source.candidate(),
        source.candidateDigest(),
        source.regionAcknowledgement().executorFence().longValueExact(),
        execution);
  }

  private static void requireExecutionBinding(
      CanonicalGameplayOriginalNewCandidate candidate,
      String candidateDigest,
      long executorFence,
      OriginalNewCapacityExecution execution) {
    requireExecutionBinding(candidate, execution);
    if (!candidateDigest.equals(execution.candidateDigest())
        || execution.selectedOwnerFence() != executorFence) {
      throw unavailable();
    }
  }

  private static void requireExecutionBinding(
      CanonicalGameplayOriginalNewCandidate candidate, OriginalNewCapacityExecution execution) {
    if (!candidate.bindingDecisionId().equals(execution.transitionId())
        || !candidate.bindingIdentity().tenantId().equals(execution.request().identity().tenantId())
        || !execution
            .candidateDigest()
            .equals(CanonicalGameplayIssuerMemberV2Codec.sha256(candidate.canonicalBytes())))
      throw unavailable();
  }

  private CanonicalGameplayOriginalNewCandidate requireSource(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source) {
    CanonicalGameplayOriginalNewCandidate candidate = source.candidate();
    if (source.candidateInstallationProvenance()
            != CanonicalGameplayBindingInventoryRepository
                .OriginalNewCandidateInstallationProvenance.HISTORICAL_READBACK_CONFIRMED
        || !candidate.bindingDecisionId().equals(candidate.transition().transitionId())
        || candidate.leaseEvidence().leaseKind()
            != net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence
                .LeaseKind.NEW_BINDING
        || !"PUBLIC_PRODUCTION".equals(candidate.leaseEvidence().carrier().get("mode"))) {
      throw unavailable();
    }
    byte[] bytes = candidate.canonicalBytes();
    try {
      if (bytes.length == 0
          || bytes.length > CanonicalGameplayOriginalNewCandidateCodec.MAX_CANDIDATE_BYTES
          || !source.candidateDigest().equals(CanonicalGameplayIssuerMemberV2Codec.sha256(bytes))
          || !candidate.equals(CanonicalGameplayOriginalNewCandidate.parseCanonical(bytes))) {
        throw unavailable();
      }
      boolean committed =
          source.transitionStatus()
              == net.firedevops.firemud.gamesession.binding
                  .CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED;
      if (committed != source.finalReceipt().isPresent()) throw unavailable();
      return candidate;
    } finally {
      wipe(bytes);
    }
  }

  private static void requireAssignment(
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayOriginalNewCandidate candidate) {
    CanonicalGameplayBindingIdentity binding = candidate.bindingIdentity();
    try {
      CanonicalGameplayTenantGameplayTagRepository.requireCanonicalTag(
          assignment.tenantGameplayTag());
    } catch (RuntimeException invalid) {
      throw unavailable();
    }
    if (!assignment.isBindingTransition()
        || !candidate.transition().transitionId().equals(assignment.transitionId())
        || !assignment.tenantId().equals(binding.tenantId())
        || !assignment.accountId().equals(binding.accountId())
        || !assignment.playableStateNamespaceId().equals(binding.playableStateNamespaceId())
        || !assignment.characterId().equals(binding.characterId())
        || !assignment.gameInstanceId().equals(binding.gameInstanceId())
        || !assignment.sessionId().equals(binding.sessionId())
        || !assignment.bindingRef().equals(binding.bindingRef())) {
      throw unavailable();
    }
  }

  private static Keys requireKeys(
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      String exactAccountOpenKey,
      OriginalNewCapacityExecution execution) {
    CanonicalGameplayBindingIdentity binding = candidate.bindingIdentity();
    String session = CanonicalGameplaySessionRedisKeys.session(assignment, binding.bindingRef());
    String character =
        CanonicalGameplaySessionRedisKeys.characterIndex(assignment, binding.bindingRef());
    String accountTenant =
        CanonicalGameplaySessionRedisKeys.accountTenantIndex(assignment, binding.bindingRef());
    String tenant = CanonicalGameplaySessionRedisKeys.tenantIndex(assignment, binding.bindingRef());
    String issuerBarrier =
        CanonicalGameplayIssuerAdmissionBarrierKey.forTarget(binding.issuerId(), assignment);
    String accountBarrier =
        ACCOUNT_PREFIX
            + "{"
            + assignment.tenantGameplayTag()
            + "}:"
            + binding.accountId()
            + ":"
            + binding.playableStateNamespaceId();
    if (!accountBarrier.equals(exactAccountOpenKey)
        || !assignment.isBindingTransition()
        || !candidate.transition().transitionId().equals(assignment.transitionId())) {
      throw unavailable();
    }
    return new Keys(
        session,
        character,
        accountTenant,
        tenant,
        exactAccountOpenKey,
        issuerBarrier,
        CanonicalGameplaySessionRedisKeys.capacityExecution(
            assignment.tenantGameplayTag(), execution.request().admissionAttemptId()));
  }

  private static void requireAccountOpen(
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen proof,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      String expectedKey) {
    CanonicalGameplayBindingIdentity binding = candidate.bindingIdentity();
    Map<String, String> fields = proof.exactFields();
    if (!proof.key().equals(expectedKey)
        || !expectedKey.startsWith(ACCOUNT_PREFIX)
        || !proof.accountId().equals(binding.accountId())
        || !proof.tenantId().equals(binding.tenantId())
        || !proof.playableStateNamespaceId().equals(binding.playableStateNamespaceId())
        || !fields.keySet().equals(ACCOUNT_FIELDS)
        || !CanonicalGameplayAccountInitialBarrierValue.SCHEMA.equals(fields.get("schema"))
        || !CanonicalGameplayAccountInitialBarrierValue.OPEN.equals(fields.get("state"))
        || !binding.accountId().toString().equals(fields.get("accountId"))
        || !binding.tenantId().toString().equals(fields.get("tenantId"))
        || !binding
            .playableStateNamespaceId()
            .toString()
            .equals(fields.get("playableStateNamespaceId"))
        || !assignment.tenantGameplayTag().equals(fields.get("tenantGameplayTag"))
        || !proof.initializerId().toString().equals(fields.get("ownerOperationId"))
        || !proof.sourceControlEpoch().toString().equals(fields.get("ownerFenceEpoch"))
        || !proof.incarnationDigest().equals(fields.get("incarnationDigest"))
        || proof.inventorySnapshotRevision().signum() <= 0) {
      throw unavailable();
    }
  }

  private void requireCurrentOpenWindow(
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen proof, long nowMillis) {
    if (proof.observationDeadline().isExpired()
        || nowMillis < proof.issuedAtEpochMillis()
        || nowMillis >= proof.expiresAtEpochMillis()) {
      throw unavailable();
    }
  }

  private OperationDeadline openMutationDeadline(
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      OperationDeadline grantDeadline) {
    long nowMillis = clock.millis();
    requireCurrentOpenWindow(accountOpen, nowMillis);
    var deadline =
        operationDeadline
            .withWallLimit(clock, accountOpen.expiresAtEpochMillis())
            .withLimit(accountOpen.observationDeadline());
    return grantDeadline == null ? deadline : deadline.withLimit(grantDeadline);
  }

  private static CanonicalGameplayIssuerAdmissionBarrierValue requireIssuerOpen(
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback readback,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      String expectedKey) {
    CanonicalGameplayIssuerAdmissionBarrierValue value = readback.value();
    CanonicalGameplayIssuerAdmissionBarrierValue.Initializer initializer = value.initializer();
    CanonicalGameplayBindingIdentity binding = candidate.bindingIdentity();
    byte[] expectedPayload = null;
    byte[] actualPayload = null;
    try {
      expectedPayload = value.exactBytes();
      actualPayload = readback.exactPhysicalPayload();
      // A tenant OPEN initializer is retained and reused by later exact NEW bindings.
      // Its originating account/transition is not the new candidate's identity; the
      // candidate's own issuer acknowledgement is proved by the durable source owner.
      if (value.state() != CanonicalGameplayIssuerAdmissionBarrierValue.State.OPEN
          || initializer == null
          || !CanonicalGameplayIssuerAdmissionBarrierKey.forTarget(binding.issuerId(), assignment)
              .equals(expectedKey)
          || !CanonicalGameplayIssuerAdmissionBarrierKey.forTarget(
                  value.issuerId(),
                  value.tenantId(),
                  value.playableStateNamespaceId(),
                  value.tenantGameplayTag())
              .equals(expectedKey)
          || !binding.issuerId().equals(value.issuerId())
          || !binding.tenantId().equals(value.tenantId())
          || !binding.playableStateNamespaceId().equals(value.playableStateNamespaceId())
          || !assignment.tenantGameplayTag().equals(value.tenantGameplayTag())
          || !value.ownerOperationId().equals(initializer.operationId())
          || !value.admissionEpoch().equals(initializer.admissionEpoch())
          || !candidate
              .reservation()
              .reservationId()
              .equals(candidate.transition().issuerReservationId())
          || !candidate.reservation().transitionId().equals(candidate.transition().transitionId())
          || !candidate
              .reservation()
              .reservationFence()
              .equals(candidate.transition().reservationFence())
          || !candidate.reservation().ownerBindingRef().equals(binding.bindingRef())
          || !candidate
              .reservation()
              .bindingGeneration()
              .equals(candidate.transition().bindingGeneration())
          || !Arrays.equals(expectedPayload, actualPayload)) {
        throw unavailable();
      }
      return value;
    } finally {
      wipe(expectedPayload);
      wipe(actualPayload);
    }
  }

  private static byte[] characterProjection(CanonicalGameplayOriginalNewCandidate candidate) {
    CanonicalGameplayBindingIdentity binding = candidate.bindingIdentity();
    String value =
        "{\"sessionId\":\""
            + binding.sessionId()
            + "\",\"gameInstanceId\":\""
            + binding.gameInstanceId()
            + "\",\"bindingGeneration\":\""
            + candidate.transition().bindingGeneration()
            + "\"}";
    return ascii(value);
  }

  private static byte[] canonicalJson(Object value) {
    try {
      byte[] result = Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value));
      if (result.length == 0 || result.length > MAX_BARRIER_JSON_BYTES) {
        wipe(result);
        throw unavailable();
      }
      return result;
    } catch (IOException | RuntimeException failure) {
      throw unavailable(failure);
    }
  }

  private static byte[] issuerMetadataJson(CanonicalGameplayIssuerAdmissionBarrierValue value) {
    Map<String, byte[]> physical =
        CanonicalGameplayIssuerAdmissionBarrierRedisOwner.physicalFields(value);
    Map<String, String> metadata = new LinkedHashMap<>();
    try {
      if (physical.size() != 13 || !physical.containsKey("payload")) throw unavailable();
      for (Map.Entry<String, byte[]> entry : physical.entrySet()) {
        if (!"payload".equals(entry.getKey())) {
          metadata.put(entry.getKey(), strictAscii(entry.getValue()));
        }
      }
      return canonicalJson(metadata);
    } finally {
      wipe(physical);
    }
  }

  private RedisScriptDescriptor requireDescriptor() {
    try {
      String expectedId =
          originCustody == null
              ? CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution.SCRIPT_ID
              : "game-session.original-new-origin-final-admission.v1";
      var expectedKeys = new java.util.ArrayList<>(EXPECTED_KEYS);
      var expectedArguments = new java.util.ArrayList<>(EXPECTED_ARGUMENTS);
      if (originCustody != null) {
        expectedKeys.add(key("capacityOrigin", "session:game:capacity-origin:"));
        expectedArguments.add(argument("originDigest"));
        expectedArguments.add(argument("custodyOwnerId"));
        expectedArguments.add(argument("custodyOwnerFence"));
      }
      RedisScriptDescriptor descriptor = catalog.require(expectedId);
      if (!expectedId.equals(descriptor.scriptId())
          || !CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution.RESOURCE_PATH
              .equals(descriptor.resourcePath())
          || !"game-session-service".equals(descriptor.owner())
          || !PRINCIPAL.equals(descriptor.principal())
          || descriptor.role() != RedisScriptDescriptor.RedisRole.COORDINATION
          || !expectedKeys.equals(descriptor.keys())
          || !expectedArguments.equals(descriptor.arguments())
          || descriptor.category() != RedisScriptDescriptor.ScriptCategory.SESSION_CAS
          || !EXPECTED_OUTCOMES.equals(descriptor.outcomes())
          || descriptor.resetSensitivity() != RedisScriptDescriptor.ResetSensitivity.CLUSTER
          || descriptor.lossClass()
              != RedisScriptDescriptor.LossClass.EMPTY_REDIS_COLD_START_OR_RESET
          || descriptor.compatibilityLevel()
              != RedisScriptDescriptor.CompatibilityLevel.REQUIRES_CLUSTER_RESET
          || !descriptor
              .supportedCoexistence()
              .equals(List.of(new RedisScriptDescriptor.SupportedCoexistence("v1", "none")))
          || descriptor.legacyPayloadShape() != null) {
        throw unavailable();
      }
      return descriptor;
    } catch (RuntimeException failure) {
      throw unavailable(failure);
    }
  }

  private static byte[] scriptSource(RedisScriptDescriptor descriptor) {
    try (InputStream input =
        CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.class
            .getClassLoader()
            .getResourceAsStream(descriptor.resourcePath())) {
      if (input == null) throw unavailable();
      byte[] bytes = input.readNBytes(MAX_SCRIPT_BYTES + 1);
      if (bytes.length == 0
          || bytes.length > MAX_SCRIPT_BYTES
          || !descriptor.sha256().equals(digest("SHA-256", bytes))) {
        wipe(bytes);
        throw unavailable();
      }
      return bytes;
    } catch (IOException | RuntimeException failure) {
      throw unavailable(failure);
    }
  }

  private long execute(
      byte[] script,
      Keys keys,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      byte[] candidateBytes,
      byte[] characterBytes,
      byte[] templateBytes,
      long durationMillis,
      byte[] accountJson,
      byte[] issuerJson,
      byte[] issuerPayload,
      OriginalNewCapacityExecution execution,
      String action,
      Supplier<OperationDeadline> mutationDeadline,
      Runnable beforeMutation,
      Function<Supplier<RedisFuture<Long>>, RedisFuture<Long>> submit) {
    requireNoAmbientTransaction();
    StatefulRedisConnection<byte[], byte[]> connection = null;
    try {
      commandWaitMillis();
      connection = scopedConnection.get();
      RedisAsyncCommands<byte[], byte[]> commands = requireCommands(connection);
      String sha = loadScript(commands, script);
      // Receipt/FINAL readback uses the operation. This child bounds only dispatch.
      requireNonReconnecting(connection);
      OperationDeadline cutoff = mutationDeadline.get();
      // Use the admitted sample on the same connection to freeze FINAL's stored times.
      var sampledRedisMillis = new java.util.concurrent.atomic.AtomicLong();
      long wireDeadlineMillis =
          cutoff.toRedisCutoffWithBudget(
              clock,
              sampled -> {
                long redisNow = redisTimeMillis(boundedTo(sampled).awaitCommand(commands::time));
                sampledRedisMillis.set(redisNow);
                return redisNow;
              });
      long finalAdmissionAtMillis = "FINAL".equals(action) ? sampledRedisMillis.get() : 0L;
      long finalContinuityExpiresAtMillis =
          "FINAL".equals(action) ? Math.addExact(finalAdmissionAtMillis, durationMillis) : 0L;
      if (beforeMutation != null) beforeMutation.run();
      if (cutoff.isExpiredIncludingWallCutoff(clock)) throw unavailable();
      return executeLoaded(
          commands,
          sha,
          keys,
          candidate,
          assignment,
          candidateBytes,
          characterBytes,
          templateBytes,
          durationMillis,
          accountJson,
          issuerJson,
          wireDeadlineMillis,
          finalAdmissionAtMillis,
          finalContinuityExpiresAtMillis,
          issuerPayload,
          execution,
          action,
          cutoff,
          submit);
    } catch (RuntimeException failure) {
      throw unavailable(failure);
    } finally {
      if (connection != null) closeScopedConnection(connection);
    }
  }

  private String loadScript(RedisAsyncCommands<byte[], byte[]> commands, byte[] script) {
    requirePrincipal(awaitCommand(commands::aclWhoami));
    String sha = awaitCommand(() -> commands.scriptLoad(script));
    if (!digest("SHA-1", script).equals(sha)) throw unavailable();
    return sha;
  }

  private long executeLoaded(
      RedisAsyncCommands<byte[], byte[]> commands,
      String sha,
      Keys keys,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      byte[] candidateBytes,
      byte[] characterBytes,
      byte[] templateBytes,
      long durationMillis,
      byte[] accountJson,
      byte[] issuerJson,
      long wireDeadlineMillis,
      long finalAdmissionAtMillis,
      long finalContinuityExpiresAtMillis,
      byte[] issuerPayload,
      OriginalNewCapacityExecution execution,
      String action,
      OperationDeadline cutoff,
      Function<Supplier<RedisFuture<Long>>, RedisFuture<Long>> submit) {
    byte[][] commandKeys = keyBytes(keys);
    java.util.List<byte[]> arguments =
        new java.util.ArrayList<>(
            java.util.Arrays.asList(
                ascii(assignment.tenantId().toString()),
                ascii(assignment.accountId().toString()),
                ascii(assignment.playableStateNamespaceId().toString()),
                ascii(candidate.bindingIdentity().characterId().toString()),
                ascii(assignment.gameInstanceId().toString()),
                ascii(assignment.sessionId()),
                ascii(candidate.transition().bindingGeneration().toString()),
                ascii(assignment.tenantGameplayTag()),
                candidateBytes,
                characterBytes,
                templateBytes,
                ascii(Long.toString(durationMillis)),
                accountJson,
                issuerJson,
                ascii(Long.toString(wireDeadlineMillis)),
                issuerPayload,
                execution.canonicalBytes(),
                ascii(action),
                ascii(execution.digest()),
                ascii(Long.toString(finalAdmissionAtMillis)),
                ascii(Long.toString(finalContinuityExpiresAtMillis))));
    if (originCustody != null) {
      var origin = originCustody.origin();
      if (!java.util.Arrays.equals(
              net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest.preimage(
                  execution.request()),
              net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest.preimage(
                  origin.request()))
          || !execution.transitionId().equals(origin.transitionId())
          || !execution.candidateDigest().equals(origin.candidateDigest())
          || !execution.selectedOwnerId().equals(origin.selectedOwnerId())
          || execution.selectedOwnerFence() != origin.selectedOwnerFence()) throw unavailable();
      commandKeys = java.util.Arrays.copyOf(commandKeys, 8);
      commandKeys[7] = ascii(origin.redisKey());
      arguments.add(ascii(origin.digest()));
      arguments.add(ascii(originCustody.custody().ownerId()));
      arguments.add(ascii(Long.toString(originCustody.custody().ownerFence())));
    }
    final byte[][] exactKeys = commandKeys;
    final byte[][] exactArguments = arguments.toArray(byte[][]::new);
    return awaitCommand(() ->
        submit.apply(() -> {
          if (cutoff.isExpiredIncludingWallCutoff(clock)) throw unavailable();
          return commands.evalsha(sha, ScriptOutputType.INTEGER, exactKeys, exactArguments);
        }));
  }

  private void closeScopedConnection(StatefulRedisConnection<byte[], byte[]> connection) {
    try {
      scopedClose.accept(
          CanonicalGameplayOriginalNewCapacityExecutionBudget.startRedisClose(connection));
    } catch (RuntimeException cleanupFailure) {
      throw unavailable();
    }
  }

  private <T> T withinConnectionBudget(
      OperationDeadline deadline,
      java.util.function.Function<CanonicalGameplayOriginalNewFinalAdmissionRedisOwner, T>
          operation) {
    requireNoAmbientTransaction();
    if (scopedConnection != null) return operation.apply(boundedTo(deadline));
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
        clock, deadline, budget -> scopedTo(budget, operation));
  }

  /** Like withinConnectionBudget, but disposes a result the caller never receives. */
  private <T> T withinConnectionBudget(
      OperationDeadline deadline,
      java.util.function.Function<CanonicalGameplayOriginalNewFinalAdmissionRedisOwner, T>
          operation,
      java.util.function.Consumer<T> disposeAbandoned) {
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runOwned(
        clock, deadline, budget -> scopedTo(budget, operation), disposeAbandoned);
  }

  private <T> T scopedTo(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      java.util.function.Function<CanonicalGameplayOriginalNewFinalAdmissionRedisOwner, T>
          operation) {
    return operation.apply(
        new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
            redisClient,
            catalog,
            clock,
            tenantTags,
            () ->
                CanonicalGameplayOriginalNewCapacityExecutionOwner.connectForRead(
                    redisClient, budget),
            budget::remainingMillis,
            budget::awaitAsyncClose,
            budget.deadline(),
            originCustody));
  }

  private CanonicalGameplayOriginalNewFinalAdmissionRedisOwner boundedTo(
      OperationDeadline deadline) {
    return new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
        redisClient,
        catalog,
        clock,
        tenantTags,
        scopedConnection,
        remainingCommandMillis,
        scopedClose,
        operationDeadline == null ? deadline : deadline.withLimit(operationDeadline),
        originCustody);
  }

  private long commandWaitMillis() {
    long remaining =
        remainingCommandMillis == null
            ? COMMAND_TIMEOUT_MILLIS
            : remainingCommandMillis.getAsLong();
    if (operationDeadline != null) {
      long operationWaitMillis = TimeUnit.NANOSECONDS.toMillis(operationDeadline.remainingNanos());
      if (operationWaitMillis <= 0) throw new OperationCommandBudgetExpired();
      remaining = Math.min(remaining, operationWaitMillis);
    }
    if (remaining <= 0) throw unavailable();
    return Math.min(COMMAND_TIMEOUT_MILLIS, remaining);
  }

  private <T> T awaitCommand(java.util.function.Supplier<RedisFuture<T>> command) {
    long beforeSubmission = commandWaitMillis();
    RedisFuture<T> future = command.get();
    if (future == null) throw unavailable();
    T result = null;
    boolean handedOff = false;
    try {
      result = future.get(Math.min(beforeSubmission, commandWaitMillis()), TimeUnit.MILLISECONDS);
      commandWaitMillis();
      handedOff = true;
      return result;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw unavailable();
    } catch (ExecutionException | TimeoutException failure) {
      // A submitted write is indeterminate. Neither a timeout nor cleanup permits a retry.
      throw unavailable(failure);
    } finally {
      // A result not handed to the caller (for example a session read that misses its
      // deadline) is wiped now or whenever it completes.
      if (!handedOff)
        future.thenAccept(CanonicalGameplayOriginalNewFinalAdmissionRedisOwner::wipeAbandoned);
    }
  }

  private static void wipeAbandoned(Object abandoned) {
    if (abandoned instanceof byte[] bytes) Arrays.fill(bytes, (byte) 0);
  }

  private byte[] readExactPostimages(
      Keys keys,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayIssuerAdmissionBarrierValue issuerOpen,
      byte[] expectedCharacter,
      OriginalNewCapacityExecution execution) {
    requireNoAmbientTransaction();
    if (scopedConnection == null) {
      // The finalized session copy is wiped if the caller never receives it.
      return withinConnectionBudget(
          OperationDeadline.start(clock, Long.MAX_VALUE),
          owner ->
              owner.readExactPostimages(
                  keys, candidate, accountOpen, issuerOpen, expectedCharacter, execution),
          (byte[] abandoned) -> wipe(abandoned));
    }
    byte[] sessionKey = ascii(keys.session());
    byte[] characterKey = ascii(keys.characterIndex());
    byte[] accountTenantKey = ascii(keys.accountTenantIndex());
    byte[] tenantKey = ascii(keys.tenantIndex());
    byte[] accountBarrierKey = ascii(keys.accountAdmissionBarrier());
    byte[] issuerBarrierKey = ascii(keys.issuerAdmissionBarrier());
    byte[] sessionBytes = null;
    byte[] readback = null;
    Map<String, byte[]> issuerFields = null;
    Map<String, byte[]> accountFields = new HashMap<>();
    if ((accountOpen == null) != (issuerOpen == null)) throw unavailable();
    if (accountOpen != null)
      for (Map.Entry<String, String> entry : accountOpen.exactFields().entrySet()) {
        accountFields.put(entry.getKey(), ascii(entry.getValue()));
      }
    StatefulRedisConnection<byte[], byte[]> connection = null;
    try {
      if (issuerOpen != null)
        issuerFields = CanonicalGameplayIssuerAdmissionBarrierRedisOwner.physicalFields(issuerOpen);
      connection = scopedConnection.get();
      RedisAsyncCommands<byte[], byte[]> commands = requireCommands(connection);
      requirePrincipal(awaitCommand(commands::aclWhoami));
      if (!persistentString(commands, sessionKey)
          || !persistentString(commands, characterKey)
          || !Arrays.equals(expectedCharacter, awaitCommand(() -> commands.get(characterKey)))
          || !persistentMember(
              commands, accountTenantKey, ascii(candidate.bindingIdentity().sessionId()))
          || !persistentMember(
              commands, tenantKey, ascii(candidate.bindingIdentity().sessionId()))) {
        throw unavailable();
      }
      sessionBytes = awaitCommand(() -> commands.get(sessionKey));
      if (sessionBytes == null
          || sessionBytes.length == 0
          || sessionBytes.length
              > CanonicalGameplayOriginalNewAuthenticatedSession.MAX_SESSION_BYTES) {
        throw unavailable();
      }
      Map<String, byte[]> capacityFields = new LinkedHashMap<>();
      capacityFields.put("binding", execution.canonicalBytes());
      capacityFields.put("digest", ascii(execution.digest()));
      capacityFields.put("state", ascii("COMMITTED"));
      capacityFields.put("sessionSha1", ascii(digest("SHA-1", sessionBytes)));
      try (var parsed =
          CanonicalGameplayOriginalNewAuthenticatedSession.parseFinalized(sessionBytes, clock)) {
        capacityFields.put("admissionAt", ascii(Long.toString(parsed.admissionAtMillis())));
        capacityFields.put(
            "continuityExpiresAt", ascii(Long.toString(parsed.continuityExpiresAtMillis())));
      }
      try {
        requireExactHash(commands, ascii(keys.capacityExecution()), capacityFields);
      } finally {
        wipe(capacityFields);
      }
      if (accountOpen != null) {
        requireExactHash(commands, accountBarrierKey, accountFields);
        requireExactHash(commands, issuerBarrierKey, issuerFields);
      }
      readback = sessionBytes.clone();
      return readback;
    } catch (RuntimeException failure) {
      throw unavailable(failure);
    } finally {
      wipe(sessionBytes);
      wipe(issuerFields);
      wipe(accountFields);
      wipe(sessionKey);
      wipe(characterKey);
      wipe(accountTenantKey);
      wipe(tenantKey);
      wipe(accountBarrierKey);
      wipe(issuerBarrierKey);
      if (connection != null) {
        var acquiredConnection = connection;
        closeReadbackOrWipe(
            () ->
                scopedClose.accept(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.startRedisClose(
                        acquiredConnection)),
            readback);
      }
    }
  }

  static void closeReadbackOrWipe(Runnable close, byte[] readback) {
    try {
      close.run();
    } catch (RuntimeException | Error closeFailure) {
      wipe(readback);
      throw closeFailure;
    }
  }

  private boolean persistentString(RedisAsyncCommands<byte[], byte[]> commands, byte[] key) {
    return "string".equals(awaitCommand(() -> commands.type(key)))
        && Long.valueOf(-1L).equals(awaitCommand(() -> commands.pttl(key)));
  }

  private boolean persistentMember(
      RedisAsyncCommands<byte[], byte[]> commands, byte[] key, byte[] member) {
    return "set".equals(awaitCommand(() -> commands.type(key)))
        && Long.valueOf(-1L).equals(awaitCommand(() -> commands.pttl(key)))
        && Boolean.TRUE.equals(awaitCommand(() -> commands.sismember(key, member)));
  }

  private void requireExactHash(
      RedisAsyncCommands<byte[], byte[]> commands, byte[] key, Map<String, byte[]> expected) {
    if (!"hash".equals(awaitCommand(() -> commands.type(key)))
        || !Long.valueOf(-1L).equals(awaitCommand(() -> commands.pttl(key)))) {
      throw unavailable();
    }
    Long length = awaitCommand(() -> commands.hlen(key));
    if (length == null || length != expected.size()) throw unavailable();
    Map<byte[], byte[]> raw = awaitCommand(() -> commands.hgetall(key));
    if (raw == null || raw.size() != expected.size()) throw unavailable();
    Map<String, byte[]> actual = new HashMap<>();
    try {
      for (Map.Entry<byte[], byte[]> entry : raw.entrySet()) {
        String field = strictAscii(entry.getKey());
        if (!expected.containsKey(field)
            || actual.putIfAbsent(field, entry.getValue().clone()) != null) {
          throw unavailable();
        }
      }
      if (actual.size() != expected.size()) throw unavailable();
      for (Map.Entry<String, byte[]> entry : expected.entrySet()) {
        if (!Arrays.equals(entry.getValue(), actual.get(entry.getKey()))) throw unavailable();
      }
    } finally {
      wipe(actual);
      for (Map.Entry<byte[], byte[]> entry : raw.entrySet()) wipe(entry.getValue());
    }
  }

  private static byte[][] keyBytes(Keys keys) {
    return new byte[][] {
      ascii(keys.session()),
      ascii(keys.characterIndex()),
      ascii(keys.accountTenantIndex()),
      ascii(keys.tenantIndex()),
      ascii(keys.accountAdmissionBarrier()),
      ascii(keys.issuerAdmissionBarrier()),
      ascii(keys.capacityExecution())
    };
  }

  private static void requireNonReconnecting(StatefulRedisConnection<byte[], byte[]> connection) {
    var options = connection.getOptions();
    if (options == null || options.isAutoReconnect()) throw unavailable();
  }

  private static RedisAsyncCommands<byte[], byte[]> requireCommands(
      StatefulRedisConnection<byte[], byte[]> connection) {
    if (connection == null || !connection.isOpen()) throw unavailable();
    RedisAsyncCommands<byte[], byte[]> commands = connection.async();
    if (commands == null) throw unavailable();
    return commands;
  }

  private static <T> T await(RedisFuture<T> future) {
    if (future == null) throw unavailable();
    try {
      T result = future.get(COMMAND_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
      return result;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw unavailable();
    } catch (ExecutionException | TimeoutException failure) {
      throw unavailable(failure);
    }
  }

  private static void requirePrincipal(String actual) {
    if (!PRINCIPAL.equals(actual)) throw unavailable();
  }

  private static void requireNoAmbientTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw unavailable();
    }
  }

  private static void requireDuration(long durationMillis) {
    if (durationMillis <= 0L || durationMillis > MAX_CANONICAL_SESSION_DURATION_MILLIS) {
      throw unavailable();
    }
  }

  private static String strictAscii(byte[] value) {
    if (value == null) throw unavailable();
    for (byte item : value) if ((item & 0x80) != 0) throw unavailable();
    return new String(value, StandardCharsets.US_ASCII);
  }

  private static byte[] ascii(String value) {
    if (value == null) throw unavailable();
    byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
    if (!value.equals(new String(bytes, StandardCharsets.US_ASCII))) throw unavailable();
    return bytes;
  }

  private static String digest(String algorithm, byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
    } catch (Exception failure) {
      throw unavailable(failure);
    }
  }

  private static RedisScriptDescriptor.KeySpec key(String name, String prefix) {
    return new RedisScriptDescriptor.KeySpec(
        name, prefix, RedisScriptDescriptor.HashTagDeclaration.REQUIRED);
  }

  private static RedisScriptDescriptor.ArgumentSpec argument(String name) {
    return new RedisScriptDescriptor.ArgumentSpec(name);
  }

  private static RedisScriptDescriptor.OutcomeSpec outcome(
      String code,
      RedisScriptDescriptor.OutcomeCategory category,
      RedisScriptDescriptor.MutationEffect effect) {
    return new RedisScriptDescriptor.OutcomeSpec(code, category, effect);
  }

  private static void wipe(byte[] value) {
    if (value != null) Arrays.fill(value, (byte) 0);
  }

  private static void wipe(Map<String, byte[]> values) {
    if (values != null)
      values.values().forEach(CanonicalGameplayOriginalNewFinalAdmissionRedisOwner::wipe);
  }

  private static final String UNAVAILABLE_MESSAGE =
      "Original NEW final admission Redis readback is unavailable";

  /** A refusal of this class's own. The log names the step that refused, never a key or value. */
  private static IllegalStateException unavailable() {
    LOG.warn(
        "{}: refused at {}",
        UNAVAILABLE_MESSAGE,
        StackWalker.getInstance()
            .walk(
                frames ->
                    frames
                        .filter(frame -> !"unavailable".equals(frame.getMethodName()))
                        .findFirst()
                        .map(frame -> frame.getMethodName() + ":" + frame.getLineNumber())
                        .orElse("an unknown step")));
    return new IllegalStateException(UNAVAILABLE_MESSAGE);
  }

  /** The caller learns nothing about the cause. The log gets its type, never a key or value. */
  private static IllegalStateException unavailable(Throwable failure) {
    boolean outOfTime = failure instanceof OperationCommandBudgetExpired;
    if (outOfTime || !UNAVAILABLE_MESSAGE.equals(failure.getMessage())) {
      var cause = failure.getCause();
      LOG.warn(
          "{}: {} caused by {}",
          UNAVAILABLE_MESSAGE,
          failure.getClass().getSimpleName(),
          cause == null ? "nothing further" : cause.getClass().getSimpleName());
    }
    return new IllegalStateException(UNAVAILABLE_MESSAGE);
  }

  /** The existing command wait has no whole millisecond left on the operation deadline. */
  static final class OperationCommandBudgetExpired extends IllegalStateException {
    private OperationCommandBudgetExpired() {
      super(UNAVAILABLE_MESSAGE);
    }
  }

  private record Keys(
      String session,
      String characterIndex,
      String accountTenantIndex,
      String tenantIndex,
      String accountAdmissionBarrier,
      String issuerAdmissionBarrier,
      String capacityExecution) {}

  private record PreparedInstall(
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      Keys keys,
      CanonicalGameplayIssuerAdmissionBarrierValue issuerValue) {}

  /**
   * Private-constructor capability tied to this owner's exact seven-key physical readback. Closing
   * it clears the finalized session and opaque-handle copies held by its typed value.
   */
  static final class Readback implements AutoCloseable {
    private final CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
        source;
    private CanonicalGameplayOriginalNewAuthenticatedSession.Finalized session;
    private final String finalSessionSha256;
    private final OriginalNewCapacityExecution execution;

    private Readback(
        CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
        CanonicalGameplayOriginalNewAuthenticatedSession.Finalized session,
        OriginalNewCapacityExecution execution,
        String finalSessionSha256) {
      this.execution = Objects.requireNonNull(execution);
      this.source = Objects.requireNonNull(source, "durable final-admission source");
      this.session = Objects.requireNonNull(session, "finalized session");
      if (!execution.digest().equals(session.capacityExecutionDigest())) throw unavailable();
      this.finalSessionSha256 = Objects.requireNonNull(finalSessionSha256);
    }

    CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source() {
      return source;
    }

    CanonicalGameplayOriginalNewAuthenticatedSession.Finalized session() {
      if (session == null) throw new IllegalStateException("Final admission readback is closed");
      return session;
    }

    OriginalNewCapacityExecution execution() {
      return execution;
    }

    String finalSessionSha256() {
      return finalSessionSha256;
    }

    Selector finalAdmissionReadSelector() {
      var finalized = session();
      var candidate = source.candidate();
      var lease = candidate.leaseEvidence();
      var carrier = lease.carrier();
      var identity = candidate.bindingIdentity();
      byte[] handle = finalized.opaqueRebindHandle();
      try {
        return new Selector(
            UUID.fromString((String) carrier.get("requestId")),
            identity.accountId(),
            identity.tenantId(),
            UUID.fromString(identity.sessionId()),
            candidate.bindingDecisionId(),
            UUID.fromString((String) carrier.get("leaseId")),
            lease.leaseFence().longValueExact(),
            lease.sha256(),
            finalized.authTokenHash(),
            Long.parseLong(finalized.tokenGeneration()),
            Long.parseLong(finalized.issuanceFence()),
            CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.canonicalJsonSha256(
                carrier.get("bindingScope")),
            CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.canonicalJsonSha256(
                carrier.get("membershipBaseline")),
            CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.canonicalJsonSha256(
                carrier.get("outboxCheckpoints")),
            digest("SHA-256", handle));
      } finally {
        wipe(handle);
      }
    }

    long admissionAtMillis() {
      return session().admissionAtMillis();
    }

    long continuityExpiresAtMillis() {
      return session().continuityExpiresAtMillis();
    }

    long canonicalSessionDurationMillis() {
      return session().canonicalSessionDurationMillis();
    }

    byte[] exactCanonicalBytes() {
      return session().canonicalBytes();
    }

    @Override
    public void close() {
      if (session != null) {
        session.close();
        session = null;
      }
    }

    @Override
    public String toString() {
      return "CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.Readback[physical,redacted]";
    }
  }
}
