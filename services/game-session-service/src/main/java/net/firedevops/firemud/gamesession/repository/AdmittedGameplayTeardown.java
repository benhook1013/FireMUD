package net.firedevops.firemud.gamesession.repository;

import java.util.UUID;

/** Ends one admitted gameplay binding for LOGOUT, a closed connection, or ended continuity. */
@FunctionalInterface
public interface AdmittedGameplayTeardown {
  enum Outcome {
    /** No committed admission exists for this transition, so there is nothing to end. */
    NOT_ADMITTED,
    /** The binding can never serve again, but a selected effect or index still has to settle. */
    CLOSING,
    /** The character can PLAY again as a new admission. */
    ENDED
  }

  /**
   * Repeating the same transition resumes its durable progress. An exception means the outcome is
   * unknown to this caller; whatever was already retained is resumed by the owner.
   */
  Outcome end(UUID transitionId);
}
