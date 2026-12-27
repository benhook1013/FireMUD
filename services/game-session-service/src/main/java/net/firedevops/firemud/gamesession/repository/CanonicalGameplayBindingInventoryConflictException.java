package net.firedevops.firemud.gamesession.repository;

/** Exact transition identity or compare-tuple conflicts never fall back to a new operation. */
public class CanonicalGameplayBindingInventoryConflictException extends RuntimeException {
  public CanonicalGameplayBindingInventoryConflictException(String message) {
    super(message);
  }

  public CanonicalGameplayBindingInventoryConflictException(String message, Throwable cause) {
    super(message, cause);
  }

  /** Another connection of the same account still plays this character. */
  public static final class CharacterInPlay
      extends CanonicalGameplayBindingInventoryConflictException {
    CharacterInPlay() {
      super("First binding cannot proceed while an active controller exists");
    }
  }
}
