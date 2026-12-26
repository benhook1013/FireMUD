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

  /** Snapshot taken under a shared lock after the region, session and actor locks. */
  public record IdWindow(Instant databaseNow, Instant refuseBefore, Duration futureAllowance) {
    public IdWindow {
      if (futureAllowance.isNegative()) {
        throw new IllegalArgumentException("Invalid command ID window");
      }
    }

    public boolean accepts(String commandId) {
      if (!isV7(commandId)) {
        return false;
      }
      var created = createdAt(commandId);
      return !created.isBefore(refuseBefore) && !created.isAfter(databaseNow.plus(futureAllowance));
    }

    /** Cleanup must commit this value before considering any deletion. */
    public Instant advancedCutoff(Duration window) {
      if (!window.isPositive()) {
        throw new IllegalArgumentException("Invalid retention window");
      }
      var proposed = databaseNow.minus(window);
      return proposed.isAfter(refuseBefore) ? proposed : refuseBefore;
    }

    public boolean pastCutoff(String commandId) {
      return isV7(commandId) && createdAt(commandId).isBefore(refuseBefore);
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
    STALE_BINDING,
    NOT_OWNER,
    EARLIER_STEP_FAILED,
    ACCEPT;

    /** Only a definitive refusal by the responsible binding can break a path. */
    public boolean breaksPath(boolean dependsOnPlace) {
      return dependsOnPlace && (this == REFUSE || this == EARLIER_STEP_FAILED);
    }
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
        || row.frontEndGeneration() != command.getFrontEndGeneration()) {
      return Admission.STALE_BINDING;
    }
    if (command.getSessionSequence() <= 0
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
