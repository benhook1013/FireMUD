package net.firedevops.firemud.common.world;

/** Reads one exact immutable original activation terminal from the authenticated World owner. */
public interface WorldOriginalStartSessionActivationTerminalReadClient {
  /**
   * Returns the exact first World receipt; unresolved or unavailable reads propagate their status.
   */
  WorldOriginalStartSessionActivationTerminalEvidence read(
      WorldOriginalStartSessionActivationTerminalReadInput input);

  /**
   * After the original Game Session lease ended, asks World to abort an activation that never
   * finished, or returns its terminal. The answer is World's own durable receipt.
   */
  default WorldOriginalStartSessionActivationTerminalEvidence resolveExpired(
      WorldOriginalStartSessionActivationTerminalReadInput input) {
    throw new UnsupportedOperationException("This reader cannot resolve an expired activation");
  }
}
