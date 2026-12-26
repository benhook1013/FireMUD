package net.firedevops.firemud.entitymanagement.service;

import java.util.Objects;
import java.util.Optional;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/** Exposes only repository-verified committed receipts for owner-resolved assigned actors. */
public final class PreseededActorAssignmentReceiptService {
  private final CharacterRepository characterRepository;
  private final TransactionOperations reads;
  private final boolean ordinaryOnly;

  public PreseededActorAssignmentReceiptService(CharacterRepository characterRepository) {
    this(characterRepository, TransactionOperations.withoutTransaction());
  }

  /** Use an explicit read transaction when the repository runs outside Spring's proxy. */
  public PreseededActorAssignmentReceiptService(
      CharacterRepository characterRepository, TransactionOperations reads) {
    this(characterRepository, reads, false);
  }

  PreseededActorAssignmentReceiptService(
      CharacterRepository characterRepository, TransactionOperations reads, boolean ordinaryOnly) {
    this.characterRepository = Objects.requireNonNull(characterRepository, "characterRepository");
    this.reads = Objects.requireNonNull(reads, "reads");
    this.ordinaryOnly = ordinaryOnly;
  }

  /**
   * Ordinary reads use one actual read-only snapshot for receipt, projection and grant provenance.
   */
  public static PreseededActorAssignmentReceiptService ordinaryDev(
      CharacterRepository characters, PlatformTransactionManager transactions) {
    var snapshot = new TransactionTemplate(Objects.requireNonNull(transactions));
    snapshot.setReadOnly(true);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return new PreseededActorAssignmentReceiptService(characters, snapshot, true);
  }

  /** Game Session's distinct purpose-specific read; does not create or repair projections. */
  public Optional<PreseededActorRuntimeReference> readRuntimeReference(
      PreseededActorAssignmentReceiptRequest request) {
    Objects.requireNonNull(request, "request");
    return reads.execute(status -> {
      if (ordinaryOnly && request.expectedTarget().fixturePolicySeal() != null)
        return Optional.empty();
      return characterRepository
          .readPreseededActorRuntimeReference(request)
          .filter(
              reference -> !ordinaryOnly || exactOrdinary(request, reference.assignmentReceipt()));
    });
  }

  public Optional<PreseededActorAssignmentReceipt> read(
      PreseededActorAssignmentReceiptRequest request) {
    Objects.requireNonNull(request, "request");
    return reads.execute(status -> {
      if (ordinaryOnly && request.expectedTarget().fixturePolicySeal() != null)
        return Optional.empty();
      return characterRepository
          .readPreseededActorAssignmentReceipt(request)
          .filter(receipt -> !ordinaryOnly || exactOrdinary(request, receipt));
    });
  }

  private boolean exactOrdinary(
      PreseededActorAssignmentReceiptRequest selector, PreseededActorAssignmentReceipt receipt) {
    if (receipt.fixtureSource() != null
        || receipt.target().fixturePolicySeal() != null
        || !"playable-dev".equals(receipt.accountIdentityTargetNamespace())
        || !selector.assignmentUuid().equals(receipt.assignmentUuid())
        || !selector.canonicalAccountUuid().equals(receipt.canonicalAccountUuid())
        || !selector.characterUuid().equals(receipt.characterUuid())
        || !selector.intentDigest().equals(receipt.intentDigest())
        || !selector.expectedTarget().equals(receipt.target())) {
      return false;
    }
    // The same actual owner row must retain V1028 ordinary grant provenance. A legacy/fake
    // published receipt without that exact retained grant is not accepted as ordinary authority.
    var intent =
        new PreseededActorAssignmentRequest(
            receipt.assignmentUuid(),
            receipt.canonicalAccountUuid(),
            receipt.corePayload(),
            receipt.target());
    return characterRepository
        .readOrdinaryDevAssignmentByIntent(intent)
        .map(retained -> receipt.equals(retained.receipt()))
        .orElse(false);
  }
}
