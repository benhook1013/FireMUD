package net.firedevops.firemud.gamesession.repository;

import com.google.protobuf.InvalidProtocolBufferException;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayRegionCustody.Region;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.jooq.DSLContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Ends the move that keeps an ended admission from being torn down, when no executor runs its
 * region here. After a restart nobody else would: the executor starts only with the next admission,
 * and the player of the unfinished move cannot be admitted before teardown.
 */
final class OrdinaryFirstWalkMovementSettlement {
  private final DSLContext dsl;
  private final OrdinaryGameplayRegionCustody custody;
  private final OrdinaryFirstWalkRegionServing serving;
  private final CanonicalMovementReceiptRecoveryOwner recovery;
  private final Clock clock;

  OrdinaryFirstWalkMovementSettlement(
      DSLContext dsl,
      OrdinaryGameplayRegionCustody custody,
      OrdinaryFirstWalkRegionServing serving,
      CanonicalMovementReceiptRecoveryOwner recovery,
      Clock clock) {
    this.dsl = Objects.requireNonNull(dsl);
    this.custody = Objects.requireNonNull(custody);
    this.serving = Objects.requireNonNull(serving);
    this.recovery = Objects.requireNonNull(recovery);
    this.clock = Objects.requireNonNull(clock);
  }

  /** Does nothing while the region's executor runs or when no selected move is open. */
  void settle(UUID transitionId) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Move settlement requires no ambient transaction");
    }
    var open =
        dsl.fetchOne(
            """
            SELECT batch.batch_id, batch.tenant_id, batch.game_instance_id, batch.region_id,
                   bridge.movement_placement_request
            FROM game_session_canonical_movement_batch batch
            JOIN game_session_canonical_binding_region_bridge_obligation bridge
              ON bridge.transition_id = batch.admission_transition_id
             AND bridge.tenant_id = batch.tenant_id
             AND bridge.game_instance_id = batch.game_instance_id
             AND bridge.region_id = batch.region_id AND bridge.region_epoch = batch.region_epoch
            WHERE batch.admission_transition_id = ? AND batch.cleared_at IS NULL
            """,
            transitionId);
    if (open == null) return;
    var region =
        new Region(
            open.get("tenant_id", UUID.class),
            open.get("game_instance_id", UUID.class),
            open.get("region_id", UUID.class));
    if (serving.executing(region)) return;
    var installation =
        custody.recover(
            region,
            transitionId,
            placement(open.get("movement_placement_request", byte[].class)),
            clock.millis()
                + CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_OPERATION_MILLIS);
    // An executor may have started since the check above and selected another player's move, so
    // only the move that was found is settled.
    recovery.recoverSelected(
        open.get("batch_id", UUID.class),
        installation.serving(transitionId),
        installation.movementDeadline());
  }

  private static CanonicalInitialPlayerLocationRequest placement(byte[] retained) {
    try {
      if (retained != null) return CanonicalInitialPlayerLocationRequest.parseFrom(retained);
    } catch (InvalidProtocolBufferException malformed) {
      // Refused below: the region lease owner also compares it with World's own placement.
    }
    throw new IllegalStateException("The open move has no retained placement");
  }
}
