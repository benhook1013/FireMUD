package net.firedevops.firemud.gamesession.repository;

import java.util.Objects;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingRef;

/** Canonical tenant-tagged gameplay key construction from a persisted repository assignment. */
public final class CanonicalGameplaySessionRedisKeys {
  private CanonicalGameplaySessionRedisKeys() {}

  public static String session(
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayBindingRef expectedBindingRef) {
    requireBinding(assignment, expectedBindingRef);
    return "session:game:{"
        + tag(assignment)
        + "}:"
        + assignment.gameInstanceId()
        + ":"
        + assignment.sessionId();
  }

  public static String characterIndex(
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayBindingRef expectedBindingRef) {
    requireBinding(assignment, expectedBindingRef);
    return "session:game:index:character:{"
        + tag(assignment)
        + "}:"
        + assignment.playableStateNamespaceId()
        + ":"
        + assignment.characterId();
  }

  public static String accountTenantIndex(
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayBindingRef expectedBindingRef) {
    requireBinding(assignment, expectedBindingRef);
    return "session:game:index:account-tenant:{" + tag(assignment) + "}:" + assignment.accountId();
  }

  public static String tenantIndex(
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayBindingRef expectedBindingRef) {
    requireBinding(assignment, expectedBindingRef);
    return "session:game:index:tenant:{" + tag(assignment) + "}";
  }

  /** Builds the future shard-local CLOSED barrier key for an exact frozen SQL target. */
  public static String accountAdmissionBarrier(
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment) {
    Objects.requireNonNull(assignment, "assignment");
    if (assignment.isBindingTransition() || assignment.admissionFenceIntentOperationId() == null) {
      throw new IllegalArgumentException(
          "Account admission barrier keys require a persisted acquisition-intent target");
    }
    return accountAdmissionBarrierKey(assignment);
  }

  /** Builds the same canonical key only for one persisted original-attempt INITIAL target. */
  static String initialAccountAdmissionBarrier(
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      java.util.UUID expectedInitializerId,
      java.util.UUID expectedOriginalRequestId) {
    Objects.requireNonNull(assignment, "assignment");
    Objects.requireNonNull(expectedInitializerId, "expected initializer id");
    Objects.requireNonNull(expectedOriginalRequestId, "expected original request id");
    if (!assignment.isInitialBarrierTarget()
        || !expectedInitializerId.equals(assignment.initialBarrierInitializerId())
        || !expectedOriginalRequestId.equals(assignment.initialBarrierOriginalRequestId())) {
      throw new IllegalArgumentException(
          "INITIAL account admission barrier keys require their persisted original target");
    }
    return accountAdmissionBarrierKey(assignment);
  }

  private static String accountAdmissionBarrierKey(
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment) {
    return "session:game:account-admission:{"
        + tag(assignment)
        + "}:"
        + assignment.accountId()
        + ":"
        + assignment.playableStateNamespaceId();
  }

  private static void requireBinding(
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment,
      CanonicalGameplayBindingRef expectedBindingRef) {
    Objects.requireNonNull(assignment, "assignment");
    Objects.requireNonNull(expectedBindingRef, "expectedBindingRef");
    CanonicalGameplayBindingRef assigned = assignment.bindingRef();
    if (!assignment.isBindingTransition()
        || assigned == null
        || !assigned.equals(expectedBindingRef)
        || !assignment.tenantId().toString().equals(expectedBindingRef.tenantId())) {
      throw new IllegalArgumentException(
          "Canonical gameplay key bindingRef differs from the persisted tenant assignment");
    }
  }

  /** The shard-local original-NEW capacity execution record for one admission attempt. */
  static String capacityExecution(String tenantGameplayTag, java.util.UUID admissionAttemptId) {
    return capacityKey("capacity-execution", tenantGameplayTag, admissionAttemptId);
  }

  static String capacityTransferReceipt(
      String tenantGameplayTag, java.util.UUID admissionAttemptId) {
    return capacityKey("capacity-transfer-receipt", tenantGameplayTag, admissionAttemptId);
  }

  private static String capacityKey(
      String family, String tenantGameplayTag, java.util.UUID admissionAttemptId) {
    CanonicalGameplayTenantGameplayTagRepository.requireCanonicalTag(tenantGameplayTag);
    return "session:game:"
        + family
        + ":{"
        + tenantGameplayTag
        + "}:"
        + java.util.Objects.requireNonNull(admissionAttemptId, "admissionAttemptId");
  }

  private static String tag(CanonicalGameplayTenantGameplayTagRepository.Assignment assignment) {
    String tag = assignment.tenantGameplayTag();
    CanonicalGameplayTenantGameplayTagRepository.requireCanonicalTag(tag);
    return tag;
  }
}
