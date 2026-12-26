package net.firedevops.firemud.gamesession.repository;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionAcquisitionGrpcCodec;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionAcquisitionInput;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRefusal;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.AttemptClaim;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.lang.Nullable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Durable resume evidence of one ordinary first-walk launch: its original owner attempt, the exact
 * World activation input before it is sent, and the terminal receipt. It grants no authority.
 */
public final class OrdinaryFirstWalkLaunchRepository {
  private static final String TABLE = "game_session_ordinary_first_walk_launch";
  private static final String REFUSALS = "game_session_refused_first_walk_launch";
  private static final String NAMESPACE = OrdinaryFirstWalkLaunchRequest.NAMESPACE;

  private final DSLContext dsl;
  private final GameSessionStartSessionOperatorAttemptRepository attempts;
  private final TransactionTemplate write;

  public OrdinaryFirstWalkLaunchRepository(
      DSLContext dsl,
      GameSessionStartSessionOperatorAttemptRepository attempts,
      PlatformTransactionManager transactions) {
    this.dsl = Objects.requireNonNull(dsl, "dsl");
    this.attempts = Objects.requireNonNull(attempts, "attempts");
    write = new TransactionTemplate(Objects.requireNonNull(transactions, "transactions"));
    write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /**
   * Retains the launch under its live original claim, whose authorized action must be exactly this
   * request's, or returns the identical retained launch.
   */
  public Launch open(AttemptClaim claim, OrdinaryFirstWalkLaunchRequest request) {
    Objects.requireNonNull(claim, "claim");
    Objects.requireNonNull(request, "request");
    requireIndependent();
    write.executeWithoutResult(status -> {
      var attempt = attempts.validateCurrentClaim(claim);
      var tuple =
          StartSessionPostAuthorizationExecutionTuple.decode(
              attempt.postAuthorizationExecutionTuple());
      if (!NAMESPACE.equals(attempt.targetNamespace())
          || attempt.accountRedemptionProjection() == null
          || !request.controlPlaneRequestId().equals(tuple.controlPlaneRequestId())
          || !request.startSessionAction().equals(tuple.preAuthorizationTuple().action())) {
        throw unavailable();
      }
      dsl.execute(
          "INSERT INTO "
              + TABLE
              + " (operator_operation_id, target_namespace, control_plane_request_id,"
              + " request_bytes, original_tuple_bytes, owner_attempt_id, owner_fence)"
              + " VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
          request.operatorOperationId(),
          NAMESPACE,
          request.controlPlaneRequestId(),
          request.canonicalBytes(),
          attempt.postAuthorizationExecutionTuple(),
          attempt.ownerAttemptId(),
          attempt.ownerFence());
    });
    var retained =
        read(request.operatorOperationId())
            .orElseThrow(OrdinaryFirstWalkLaunchRepository::unavailable);
    if (!retained.request().equals(request)
        || !retained.ownerAttemptId().equals(claim.ownerAttemptId())
        || retained.ownerFence() != claim.ownerFence()) {
      throw unavailable();
    }
    return retained;
  }

  public Optional<Launch> read(UUID operatorOperationId) {
    DraftAuthorizationFenceBinding.requireUuid(operatorOperationId);
    requireIndependent();
    return Optional.ofNullable(
            dsl.fetchOne(
                "SELECT * FROM " + TABLE + " WHERE operator_operation_id = ?", operatorOperationId))
        .map(OrdinaryFirstWalkLaunchRepository::decode);
  }

  /** The permanent refusal of an operation whose permission expired without a launch, if any. */
  public Optional<OrdinaryFirstWalkLaunchRefusal> readRefusal(UUID operatorOperationId) {
    DraftAuthorizationFenceBinding.requireUuid(operatorOperationId);
    requireIndependent();
    return Optional.ofNullable(
            dsl.fetchOne(
                "SELECT * FROM " + REFUSALS + " WHERE operator_operation_id = ?",
                operatorOperationId))
        .map(row ->
            new OrdinaryFirstWalkLaunchRefusal(
                row.get("operator_operation_id", UUID.class),
                row.get("request_digest", String.class),
                row.get("grant_digest", String.class),
                row.get("expired_grant_epoch_millis", Long.class)));
  }

  /**
   * Refuses an expired operation for good, unless its launch has finished. The database excludes a
   * later launch, and refuses this while the grant is current or a launch may still go on. {@code
   * activationExcluded} says that World can never activate the instance of a started launch.
   */
  public void refuseExpired(OrdinaryFirstWalkLaunchRefusal refusal, boolean activationExcluded) {
    Objects.requireNonNull(refusal, "refusal");
    var launch = read(refusal.operatorOperationId()).orElse(null);
    if (launch != null) {
      if (!launch.request().digest().equals(refusal.requestDigest())) throw unavailable();
      if (launch.receipt() != null) return;
    }
    if (readRefusal(refusal.operatorOperationId()).isEmpty()) {
      write.executeWithoutResult(status ->
          dsl.execute(
              "INSERT INTO "
                  + REFUSALS
                  + " (operator_operation_id, request_digest, grant_digest,"
                  + " expired_grant_epoch_millis, activation_excluded)"
                  + " VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
              refusal.operatorOperationId(),
              refusal.requestDigest(),
              refusal.originalGrantDigest(),
              refusal.expiredGrantEpochMillis(),
              activationExcluded));
    }
    if (!readRefusal(refusal.operatorOperationId()).filter(refusal::equals).isPresent()) {
      throw unavailable();
    }
  }

  /** Retains the exact activation input before its first dispatch; a different one refuses. */
  public AccountStartSessionActivationProtectionAcquisitionInput retainActivation(
      UUID operatorOperationId, AccountStartSessionActivationProtectionAcquisitionInput input) {
    byte[] bytes = wire(input);
    setOnce(operatorOperationId, "activation_input_bytes", bytes);
    var retained = read(operatorOperationId).map(Launch::activation).orElse(null);
    if (retained == null || !Arrays.equals(bytes, wire(retained))) throw unavailable();
    return retained;
  }

  /** Retains the terminal receipt once; a different one refuses. */
  public void complete(UUID operatorOperationId, byte[] receipt) {
    setOnce(operatorOperationId, "receipt_bytes", receipt);
    if (!Arrays.equals(
        receipt, read(operatorOperationId).map(Launch::receipt).orElseGet(() -> new byte[0]))) {
      throw unavailable();
    }
  }

  private void setOnce(UUID operatorOperationId, String column, byte[] bytes) {
    requireIndependent();
    write.executeWithoutResult(status ->
        dsl.execute(
            "UPDATE "
                + TABLE
                + " SET "
                + column
                + " = ? WHERE operator_operation_id = ? AND "
                + column
                + " IS NULL",
            bytes,
            operatorOperationId));
  }

  private static Launch decode(Record row) {
    var request = OrdinaryFirstWalkLaunchRequest.decode(row.get("request_bytes", byte[].class));
    if (!request.operatorOperationId().equals(row.get("operator_operation_id", UUID.class))
        || !request
            .controlPlaneRequestId()
            .equals(row.get("control_plane_request_id", String.class))
        || !NAMESPACE.equals(row.get("target_namespace", String.class))) {
      throw unavailable();
    }
    byte[] activation = row.get("activation_input_bytes", byte[].class);
    return new Launch(
        request,
        StartSessionPostAuthorizationExecutionTuple.decode(
            row.get("original_tuple_bytes", byte[].class)),
        row.get("owner_attempt_id", UUID.class),
        row.get("owner_fence", Long.class),
        activation == null
            ? null
            : AccountStartSessionActivationProtectionAcquisitionGrpcCodec.fromRequestWireBytes(
                activation, NAMESPACE),
        row.get("receipt_bytes", byte[].class));
  }

  private static byte[] wire(AccountStartSessionActivationProtectionAcquisitionInput input) {
    return AccountStartSessionActivationProtectionAcquisitionGrpcCodec.toRequest(input, NAMESPACE)
        .toByteArray();
  }

  private static void requireIndependent() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw unavailable();
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact retained ordinary first-walk launch unavailable");
  }

  /** The retained launch; activation and receipt are absent until their step has been reached. */
  public record Launch(
      OrdinaryFirstWalkLaunchRequest request,
      StartSessionPostAuthorizationExecutionTuple originalTuple,
      UUID ownerAttemptId,
      long ownerFence,
      @Nullable AccountStartSessionActivationProtectionAcquisitionInput activation,
      @Nullable byte[] receipt) {
    public Launch {
      receipt = receipt == null ? null : receipt.clone();
    }

    @Override
    @Nullable
    public byte[] receipt() {
      return receipt == null ? null : receipt.clone();
    }
  }
}
