package net.firedevops.firemud.accountservice.service.session;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionActivationProtectionRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionWorldOriginalAttemptEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionWorldParticipationRepository;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionSettlementInput;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceActivation;
import net.firedevops.firemud.common.world.WorldOriginalStartSessionActivationTerminalReadClient;
import net.firedevops.firemud.common.world.WorldStartSessionExecutionTerminalReadClient;
import org.jooq.DSLContext;
import org.springframework.lang.Nullable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Closes what one ordinary launch still holds at Account after its original authorization ended.
 * World decides each unfinished step under its own lock, and only World's terminal releases it.
 */
final class AccountExpiredLaunchProtections {
  private final DSLContext dsl;
  private final TransactionTemplate transactions;
  private final AccountStartSessionWorldParticipationRepository participations;
  private final AccountStartSessionWorldOriginalAttemptEvidenceRepository attempts;
  private final AccountStartSessionWorldParticipationSettlementService preparationSettlement;
  private final AccountStartSessionActivationProtectionSettlementService activationSettlement;

  AccountExpiredLaunchProtections(
      DSLContext dsl,
      PlatformTransactionManager manager,
      WorldStartSessionExecutionTerminalReadClient preparations,
      WorldOriginalStartSessionActivationTerminalReadClient activations) {
    this.dsl = Objects.requireNonNull(dsl);
    transactions = new TransactionTemplate(Objects.requireNonNull(manager));
    transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    participations = new AccountStartSessionWorldParticipationRepository(dsl);
    attempts = new AccountStartSessionWorldOriginalAttemptEvidenceRepository(dsl);
    preparationSettlement =
        new AccountStartSessionWorldParticipationSettlementService(
            participations, preparations, manager, DevOperatorAction.NAMESPACE);
    activationSettlement =
        new AccountStartSessionActivationProtectionSettlementService(
            new AccountStartSessionActivationProtectionRepository(dsl),
            activations,
            manager,
            DevOperatorAction.NAMESPACE);
  }

  /**
   * Settles this launch's World participation and activation protection, and returns whether World
   * can never activate its instance. It throws while anything could still be acquired or is not
   * decided, so the creator's hold stays.
   */
  boolean settleAndExcludeActivation(String controlPlaneRequestId) {
    Held held = transactions.execute(status -> read(controlPlaneRequestId));
    if (held == null) return true;
    preparationSettlement.settleExpired(
        held.participationId(), held.participationFence(), held.originalAttemptEvidence());
    if (held.protectionId() == null) return true;
    return activationSettlement
            .settleExpired(
                new AccountStartSessionActivationProtectionSettlementInput(
                    DevOperatorAction.NAMESPACE,
                    UUID.randomUUID(),
                    held.protectionId(),
                    held.protectionFence()))
            .terminal()
            .outcome()
        == WorldCanonicalInstanceActivation.Outcome.ABORTED;
  }

  /**
   * Acquiring either protection locks this capture and requires an unexpired authorization. So once
   * the lock is held after expiry, everything acquired is visible and nothing more can be.
   */
  private @Nullable Held read(String request) {
    if (dsl.fetchOne(
            "SELECT 1 FROM account_start_session_authority_captures "
                + "WHERE control_plane_request_id = ? FOR UPDATE",
            request)
        == null) return null;
    var expired =
        dsl.fetchOne(
            "SELECT reference_expires_at <= clock_timestamp() "
                + "FROM account_start_session_operator_authorizations "
                + "WHERE control_plane_request_id = ?",
            request);
    if (expired != null && !Boolean.TRUE.equals(expired.get(0, Boolean.class))) {
      throw new IllegalStateException("Launch authorization has not ended");
    }
    var row =
        dsl.fetchOne(
            "SELECT participation_id, participation_fence "
                + "FROM account_start_session_world_participations "
                + "WHERE control_plane_request_id = ?",
            request);
    if (row == null) return null;
    UUID id = row.get("participation_id", UUID.class);
    long fence = row.get("participation_fence", Long.class);
    byte[] evidence =
        participations
            .findHistoricalExact(id, fence)
            .flatMap(attempts::findHistorical)
            .orElseThrow(() -> new IllegalStateException("Original launch attempt unavailable"))
            .originalResponseBytes();
    var protection =
        dsl.fetchOne(
            "SELECT activation_protection_id, activation_protection_fence "
                + "FROM account_start_session_activation_protections "
                + "WHERE control_plane_request_id = ?",
            request);
    return new Held(
        id,
        fence,
        evidence,
        protection == null ? null : protection.get("activation_protection_id", UUID.class),
        protection == null ? 0L : protection.get("activation_protection_fence", Long.class));
  }

  private record Held(
      UUID participationId,
      long participationFence,
      byte[] originalAttemptEvidence,
      @Nullable UUID protectionId,
      long protectionFence) {}
}
