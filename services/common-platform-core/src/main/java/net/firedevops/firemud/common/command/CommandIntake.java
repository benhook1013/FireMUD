package net.firedevops.firemud.common.command;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.gamesession.v1.ForwardedCommand;
import net.firedevops.firemud.gamesession.v1.RegionOwner;

/** Game Session's admission decisions. No clock reads: the reference instant is the database's. */
public final class CommandIntake {
  private CommandIntake() {}

  public enum PreviousGroup {
    SETTLED,
    SKIPPED,
    UNKNOWN;

    public boolean permitsNext() {
      return this == SETTLED;
    }
  }

  public record IdWindow(Instant databaseNow, Duration maxAge, Duration futureAllowance) {
    public IdWindow {
      if (!maxAge.isPositive() || futureAllowance.isNegative()) {
        throw new IllegalArgumentException("Invalid command ID window");
      }
    }

    public boolean accepts(String commandId) {
      if (!isV7(commandId)) {
        return false;
      }
      var created = createdAt(commandId);
      return !created.isBefore(databaseNow.minus(maxAge))
          && !created.isAfter(databaseNow.plus(futureAllowance));
    }

    public boolean pastRetention(String commandId, Duration margin) {
      return margin.isPositive()
          && isV7(commandId)
          && createdAt(commandId).isBefore(databaseNow.minus(maxAge).minus(margin));
    }

    private static Instant createdAt(String id) {
      return Instant.ofEpochMilli(UUID.fromString(id).getMostSignificantBits() >>> 16);
    }
  }

  static boolean isV7(String text) {
    try {
      var id = UUID.fromString(text);
      return id.version() == 7 && id.variant() == 2 && id.toString().equals(text);
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  public enum Admission {
    RETURN_EXISTING,
    REFUSE,
    NOT_OWNER,
    EARLIER_STEP_FAILED,
    ACCEPT
  }

  /** The lookup key is (tenant, instance, command ID), independent of current routing. */
  public record Binding(String subject, String actor, String fingerprint) {
    public static Binding of(ForwardedCommand command) {
      return new Binding(
          command.getPlayer().getAccountId(),
          command.getPlayer().getCharacterId(),
          command.getContentFingerprint());
    }
  }

  /** Current actor and session after locking. A closed binding has no open generation. */
  public record Locked(
      RegionOwner owner,
      Optional<String> openGeneration,
      long frontEndGeneration,
      long lastSettledSequence,
      boolean served,
      int free,
      long brokenPath) {}

  public static Admission admission(
      IdWindow window,
      ForwardedCommand command,
      boolean dependsOnPlace,
      Optional<Binding> known,
      Locked row) {
    if (!window.accepts(command.getCommandId())) {
      return Admission.REFUSE;
    }
    if (known.isPresent()) {
      return known.get().equals(Binding.of(command)) ? Admission.RETURN_EXISTING : Admission.REFUSE;
    }
    if (!row.owner().equals(command.getExpectedOwner())) {
      return Admission.NOT_OWNER;
    }
    if (!row.served()
        || row.openGeneration().filter(command.getBindingGeneration()::equals).isEmpty()
        || row.frontEndGeneration() != command.getFrontEndGeneration()
        || command.getSessionSequence() <= 0
        || command.getSessionSequence() != row.lastSettledSequence() + 1
        || command.getPathNumber() <= 0) {
      return Admission.REFUSE;
    }
    if (dependsOnPlace && command.getPathNumber() <= row.brokenPath()) {
      return Admission.EARLIER_STEP_FAILED;
    }
    return row.free() > 0 ? Admission.ACCEPT : Admission.REFUSE;
  }
}
