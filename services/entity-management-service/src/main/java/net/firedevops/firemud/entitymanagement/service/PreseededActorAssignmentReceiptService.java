package net.firedevops.firemud.entitymanagement.service;

import java.util.Objects;
import java.util.Optional;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import org.springframework.transaction.support.TransactionOperations;

/** Exposes only repository-verified committed receipts for owner-resolved assigned actors. */
public final class PreseededActorAssignmentReceiptService {
  private final CharacterRepository characterRepository;
  private final TransactionOperations reads;

  public PreseededActorAssignmentReceiptService(CharacterRepository characterRepository) {
    this(characterRepository, TransactionOperations.withoutTransaction());
  }

  /** Use an explicit read transaction when the repository runs outside Spring's proxy. */
  public PreseededActorAssignmentReceiptService(
      CharacterRepository characterRepository, TransactionOperations reads) {
    this.characterRepository = Objects.requireNonNull(characterRepository, "characterRepository");
    this.reads = Objects.requireNonNull(reads, "reads");
  }

  /** Game Session's distinct purpose-specific read; does not create or repair projections. */
  public Optional<PreseededActorRuntimeReference> readRuntimeReference(
      PreseededActorAssignmentReceiptRequest request) {
    return reads.execute(status ->
        characterRepository.readPreseededActorRuntimeReference(Objects.requireNonNull(request)));
  }

  public Optional<PreseededActorAssignmentReceipt> read(
      PreseededActorAssignmentReceiptRequest request) {
    Objects.requireNonNull(request, "request");
    return reads.execute(
        status -> characterRepository.readPreseededActorAssignmentReceipt(request));
  }
}
