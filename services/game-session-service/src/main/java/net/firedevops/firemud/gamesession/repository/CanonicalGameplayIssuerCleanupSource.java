package net.firedevops.firemud.gamesession.repository;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionAbortSource;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingInventoryEntry;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot;
import net.firedevops.firemud.gamesession.binding.CanonicalIssuerPartitionReservation;

/**
 * Purpose-preserving union of actual positive-operation abort, never-admitted negative proof, the
 * settlement of an expired attempt, and the retained teardown of an admitted binding. An admitted
 * end stays COMMITTED: its cleanup identity is the logout identity and it is never described as an
 * abort.
 */
final class CanonicalGameplayIssuerCleanupSource {
  private final CanonicalGameplayAdmissionAbortSource positive;
  private final CanonicalGameplayOriginalNewAbandonmentSource negative;
  private final AdmittedTeardown admitted;
  private final SettledAttempt settled;

  /** Read from one transaction over the retained teardown and its original admission rows. */
  record AdmittedTeardown(
      UUID logoutId,
      CanonicalGameplayAdmissionDecision originalDecision,
      CanonicalGameplayBindingTransitionSnapshot transition,
      CanonicalGameplayBindingInventoryEntry candidate,
      CanonicalIssuerPartitionReservation reservation) {
    AdmittedTeardown {
      Objects.requireNonNull(logoutId);
      Objects.requireNonNull(originalDecision);
      if (transition.status() != CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED
          || !transition.transitionId().equals(originalDecision.bindingDecisionId())
          || !candidate.transitionId().equals(transition.transitionId())
          || !candidate.identity().equals(originalDecision.candidate())
          || !candidate.issuerReservationId().equals(reservation.reservationId())
          || !reservation.transitionId().equals(transition.transitionId())) {
        throw new IllegalArgumentException("Exact retained admitted teardown required");
      }
    }
  }

  /**
   * An expired attempt that Game Session permanently excluded from FINAL. {@code unbound} means
   * that its issuer binding was never issued, so only its reserved place has to be given back.
   */
  record SettledAttempt(
      UUID settlementId,
      boolean unbound,
      CanonicalGameplayBindingTransitionSnapshot transition,
      CanonicalGameplayBindingInventoryEntry candidate,
      CanonicalIssuerPartitionReservation reservation) {
    SettledAttempt {
      Objects.requireNonNull(settlementId);
      if (transition.status() != CanonicalGameplayBindingTransitionSnapshot.Status.ABORTED
          || transition.expectedPriorBindingRef() != null
          || !candidate.transitionId().equals(transition.transitionId())
          || !candidate.issuerReservationId().equals(reservation.reservationId())
          || !reservation.transitionId().equals(transition.transitionId())) {
        throw new IllegalArgumentException("Exact settled expired attempt required");
      }
    }
  }

  private CanonicalGameplayIssuerCleanupSource(
      CanonicalGameplayAdmissionAbortSource positive,
      CanonicalGameplayOriginalNewAbandonmentSource negative,
      AdmittedTeardown admitted,
      SettledAttempt settled) {
    this.positive = positive;
    this.negative = negative;
    this.admitted = admitted;
    this.settled = settled;
  }

  static CanonicalGameplayIssuerCleanupSource settled(SettledAttempt source) {
    return new CanonicalGameplayIssuerCleanupSource(
        null, null, null, Objects.requireNonNull(source));
  }

  static CanonicalGameplayIssuerCleanupSource admitted(AdmittedTeardown source) {
    return new CanonicalGameplayIssuerCleanupSource(
        null, null, Objects.requireNonNull(source), null);
  }

  static CanonicalGameplayIssuerCleanupSource positive(
      CanonicalGameplayAdmissionAbortSource source) {
    return new CanonicalGameplayIssuerCleanupSource(
        Objects.requireNonNull(source), null, null, null);
  }

  static CanonicalGameplayIssuerCleanupSource negative(
      CanonicalGameplayOriginalNewAbandonmentSource source) {
    Objects.requireNonNull(source);
    if (source.transition().status() != CanonicalGameplayBindingTransitionSnapshot.Status.ABORTED
        || source.state()
            != CanonicalGameplayOriginalNewAbandonmentSource.State.NEVER_ADMITTED_CLOSED
        || source.negativeResolutionId() == null
        || source.orphanCleanupId() == null) {
      throw new IllegalArgumentException(
          "Issuer negative cleanup requires attributable Account terminal evidence");
    }
    return new CanonicalGameplayIssuerCleanupSource(null, source, null, null);
  }

  boolean neverAdmitted() {
    return negative != null || (settled != null && settled.unbound());
  }

  boolean isSettledExpiry() {
    return settled != null;
  }

  boolean cleanupComplete() {
    if (settled != null)
      return settled.candidate().lifecycle()
          == CanonicalGameplayBindingInventoryEntry.Lifecycle.TERMINAL;
    if (admitted != null)
      return admitted.candidate().lifecycle()
          == CanonicalGameplayBindingInventoryEntry.Lifecycle.TERMINAL;
    return negative != null && negative.cleanupComplete();
  }

  CanonicalGameplayAdmissionAbortSource positiveSource() {
    if (positive == null)
      throw new IllegalStateException("This cleanup is not a positive abort source");
    return positive;
  }

  CanonicalGameplayBindingTransitionSnapshot transition() {
    if (settled != null) return settled.transition();
    if (admitted != null) return admitted.transition();
    return positive != null ? positive.transition() : negative.transition();
  }

  CanonicalGameplayBindingInventoryEntry candidate() {
    if (settled != null) return settled.candidate();
    if (admitted != null) return admitted.candidate();
    return positive != null ? positive.candidate() : negative.inventory();
  }

  CanonicalIssuerPartitionReservation reservation() {
    if (settled != null) return settled.reservation();
    if (admitted != null) return admitted.reservation();
    return positive != null ? positive.reservation() : negative.reservation();
  }

  UUID orphanCleanupId() {
    if (settled != null) return settled.settlementId();
    if (admitted != null) return admitted.logoutId();
    return positive != null ? positive.orphanCleanupId() : negative.orphanCleanupId();
  }

  /** The retained decision that ended this binding: an exact abort, or an admitted teardown. */
  boolean hasTerminalDecision() {
    if (admitted != null || settled != null) return true;
    return isAccountAborted()
        && transition().status() == CanonicalGameplayBindingTransitionSnapshot.Status.ABORTED;
  }

  boolean isAccountAborted() {
    if (admitted != null || settled != null) return false;
    return positive != null ? positive.isAccountAborted() : negative.negativeResolutionId() != null;
  }

  /** A settled attempt may retain no lease decision; its settlement is then its whole identity. */
  boolean sameOriginalDecision(CanonicalGameplayIssuerCleanupSource other) {
    if (settled != null || other.settled != null) {
      return settled != null
          && other.settled != null
          && settled.settlementId().equals(other.settled.settlementId())
          && settled.unbound() == other.settled.unbound();
    }
    var expected = originalDecision();
    var actual = other.originalDecision();
    return expected.requestId().equals(actual.requestId())
        && expected.leaseId().equals(actual.leaseId())
        && expected.leaseEvidenceJson().equals(actual.leaseEvidenceJson())
        && expected.targetEvidence().equals(actual.targetEvidence());
  }

  CanonicalGameplayAdmissionDecision originalDecision() {
    if (settled != null)
      throw new IllegalStateException("A settled expired attempt supplies no admission decision");
    if (admitted != null) return admitted.originalDecision();
    return positive != null
        ? positive.originalDecision()
        : new CanonicalGameplayAdmissionDecision(
            negative.candidate().bindingDecisionId(),
            negative.candidate().leaseEvidence(),
            negative.candidate().bindingIdentity(),
            negative.candidate().transition().bindingGeneration(),
            null,
            negative.candidate().targetEvidence());
  }
}
