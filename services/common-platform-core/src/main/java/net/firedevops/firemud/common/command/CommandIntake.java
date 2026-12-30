package net.firedevops.firemud.common.command;

import com.google.protobuf.ByteString;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
    REFUSED_ID,
    GAP,
    REPEATED,
    INVALID_INPUT,
    NO_PLACE,
    STALE_BINDING,
    NOT_OWNER,
    EARLIER_STEP_FAILED,
    ACCEPT;

    public boolean settlesSequence() {
      return switch (this) {
        case ACCEPT, RETURN_EXISTING, REFUSED_ID, NO_PLACE, EARLIER_STEP_FAILED -> true;
        case NOT_OWNER, STALE_BINDING, GAP, REPEATED, INVALID_INPUT -> false;
      };
    }

    public boolean breaksPath(boolean dependsOnPlace) {
      return dependsOnPlace
          && (this == REFUSED_ID || this == NO_PLACE || this == EARLIER_STEP_FAILED);
    }
  }

  /** The lookup key is (tenant, instance, command ID), independent of current routing. */
  @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "Protobuf ByteString is immutable.")
  public record Binding(String subject, String actor, ByteString fingerprint) {
    public static Binding of(ForwardedCommand command) {
      return new Binding(
          command.getPlayer().getAccountId(),
          command.getPlayer().getCharacterId(),
          command.getContentFingerprint());
    }
  }

  public static ByteString fingerprint(ByteString normalizedRequest) {
    try {
      return ByteString.copyFrom(
          MessageDigest.getInstance("SHA-256").digest(normalizedRequest.toByteArray()));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** Current actor and session after locking. A closed binding has no open generation. */
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable values.")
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
    if (!row.owner().equals(command.getExpectedOwner())) {
      return Admission.NOT_OWNER;
    }
    if (!row.served()
        || row.openGeneration().filter(command.getBindingGeneration()::equals).isEmpty()
        || row.frontEndGeneration() != command.getFrontEndGeneration()) {
      return Admission.STALE_BINDING;
    }
    long sequence = command.getSessionSequence();
    if (sequence <= 0 || command.getPathNumber() <= 0) {
      return Admission.INVALID_INPUT;
    }
    if (sequence <= row.lastSettledSequence()) {
      return Admission.REPEATED;
    }
    if (sequence != row.lastSettledSequence() + 1) {
      return Admission.GAP;
    }
    if (!validRequest(window, command)) {
      return Admission.REFUSED_ID;
    }
    if (known.isPresent()) {
      return known.get().equals(Binding.of(command))
          ? Admission.RETURN_EXISTING
          : Admission.REFUSED_ID;
    }
    if (dependsOnPlace && command.getPathNumber() <= row.brokenPath()) {
      return Admission.EARLIER_STEP_FAILED;
    }
    return row.free() > 0 ? Admission.ACCEPT : Admission.NO_PLACE;
  }

  public enum RepeatAnswer {
    RETURN_EXISTING,
    REFUSED_NEVER_SAVED,
    EXPIRED_UNKNOWN,
    REFUSED_ID
  }

  /** Use the same locked sequence and scoped working/history lookup as admission. No writes. */
  public static RepeatAnswer repeatedAnswer(
      IdWindow window, ForwardedCommand command, Optional<Binding> known, Locked row) {
    if (admission(window, command, false, known, row) != Admission.REPEATED) {
      throw new IllegalArgumentException(
          "Only the governing binding can replay a settled sequence");
    }
    if (!validLookup(command)) {
      return RepeatAnswer.REFUSED_ID;
    }
    // A matching settled record is read-only replay, even if the database
    // clock has moved back past its original admission time.
    if (known.isPresent()) {
      return known.get().equals(Binding.of(command))
          ? RepeatAnswer.RETURN_EXISTING
          : RepeatAnswer.REFUSED_ID;
    }
    boolean expired = window.pastCutoff(command.getCommandId());
    if (!expired && !window.accepts(command.getCommandId())) {
      return RepeatAnswer.REFUSED_ID;
    }
    return expired ? RepeatAnswer.EXPIRED_UNKNOWN : RepeatAnswer.REFUSED_NEVER_SAVED;
  }

  /** After the cutoff commits, read the whole range and its references in one consistent view. */
  public record HistoryPiece(
      Instant exclusiveEnd,
      Optional<Instant> newestFinish,
      boolean working,
      boolean effect,
      boolean recovery,
      boolean hold) {
    public boolean canDrop(IdWindow committed, Duration keepResults, boolean reconciled) {
      if (!reconciled
          || !keepResults.isPositive()
          || exclusiveEnd.isAfter(committed.refuseBefore())
          || working
          || effect
          || recovery
          || hold) {
        return false;
      }
      return newestFinish
          .map(finish -> !finish.isAfter(committed.databaseNow().minus(keepResults)))
          .orElse(true);
    }
  }

  /** A retained result still requires a matching binding, even for a well-formed lookup. */
  public static boolean validLookup(ForwardedCommand command) {
    return isV7(command.getCommandId()) && validContent(command);
  }

  private static boolean validRequest(IdWindow window, ForwardedCommand command) {
    return window.accepts(command.getCommandId()) && validContent(command);
  }

  private static boolean validContent(ForwardedCommand command) {
    return !command.getNormalizedRequest().isEmpty()
        && command.getContentFingerprint().equals(fingerprint(command.getNormalizedRequest()));
  }
}
