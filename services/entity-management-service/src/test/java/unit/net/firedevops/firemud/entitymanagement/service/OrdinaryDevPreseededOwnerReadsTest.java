package net.firedevops.firemud.entitymanagement.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository.OrdinaryDevAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

class OrdinaryDevPreseededOwnerReadsTest {
  private final CharacterRepository characters = mock(CharacterRepository.class);
  private final PreseededActorAssignmentReceiptService reads =
      new PreseededActorAssignmentReceiptService(
          characters, TransactionOperations.withoutTransaction(), true);
  private final UUID assignment = UUID.randomUUID();
  private final UUID account = UUID.randomUUID();
  private final UUID actor = UUID.randomUUID();
  private final PreseededActorAssignmentExpectedTarget target = target(false);
  private final PreseededActorCorePayload core =
      new PreseededActorCorePayload(PreseededActorCorePayload.ActorKind.PLAYER, "Sora");
  private final PreseededActorAssignmentRequest intent =
      new PreseededActorAssignmentRequest(assignment, account, core, target);
  private final PreseededActorAssignmentReceiptRequest selector =
      new PreseededActorAssignmentReceiptRequest(
          assignment, account, actor, intent.mutationIntentDigest(), target);

  @Test
  void bothPurposesRequireTheSameActualOrdinaryGrantAndExactActorReceipt() {
    var receipt = receipt(actor, "playable-dev");
    var reference = new PreseededActorRuntimeReference(new RuntimeEntityId(71), 1, 1, receipt);
    when(characters.readPreseededActorAssignmentReceipt(selector)).thenReturn(Optional.of(receipt));
    when(characters.readPreseededActorRuntimeReference(selector))
        .thenReturn(Optional.of(reference));
    when(characters.readOrdinaryDevAssignmentByIntent(intent)).thenReturn(Optional.empty());
    assertThat(reads.read(selector)).isEmpty();
    assertThat(reads.readRuntimeReference(selector)).isEmpty();
    when(characters.readOrdinaryDevAssignmentByIntent(intent))
        .thenReturn(
            Optional.of(
                new OrdinaryDevAssignmentReceipt(
                    receipt(UUID.randomUUID(), "playable-dev"), "sha256:" + "a".repeat(64), 1)));
    assertThat(reads.read(selector)).isEmpty();
    assertThat(reads.readRuntimeReference(selector)).isEmpty();
    when(characters.readOrdinaryDevAssignmentByIntent(intent))
        .thenReturn(
            Optional.of(new OrdinaryDevAssignmentReceipt(receipt, "sha256:" + "a".repeat(64), 1)));
    // The original grant's validity deadline governs the original write, not historical reads.
    assertThat(reads.read(selector)).contains(receipt);
    assertThat(reads.readRuntimeReference(selector)).contains(reference);
  }

  @Test
  void wrongActorOrNamespaceDoesNotBecomeOrdinaryEvidence() {
    for (var invalid :
        new PreseededActorAssignmentReceipt[] {
          receipt(UUID.randomUUID(), "playable-dev"), receipt(actor, "dev")
        }) {
      when(characters.readPreseededActorAssignmentReceipt(selector))
          .thenReturn(Optional.of(invalid));
      when(characters.readPreseededActorRuntimeReference(selector))
          .thenReturn(
              Optional.of(
                  new PreseededActorRuntimeReference(new RuntimeEntityId(71), 1, 1, invalid)));
      // The order agrees with the wrong receipt, so only checking the receipt can refuse it.
      when(characters.readOrdinaryDevAssignmentByIntent(intent))
          .thenReturn(
              Optional.of(
                  new OrdinaryDevAssignmentReceipt(invalid, "sha256:" + "a".repeat(64), 1)));
      assertThat(reads.read(selector)).isEmpty();
      assertThat(reads.readRuntimeReference(selector)).isEmpty();
    }
  }

  @Test
  void fixtureSelectorNeverReachesTheRepository() {
    var fixture =
        new PreseededActorAssignmentReceiptRequest(
            assignment, account, actor, intent.mutationIntentDigest(), target(true));
    assertThat(reads.read(fixture)).isEmpty();
    assertThat(reads.readRuntimeReference(fixture)).isEmpty();
    verifyNoInteractions(characters);
  }

  private PreseededActorAssignmentReceipt receipt(UUID character, String namespace) {
    return new PreseededActorAssignmentReceipt(
        assignment,
        account,
        character,
        intent.mutationIntentDigest(),
        target,
        core,
        1,
        namespace,
        23L,
        "ACCOUNT_REPOSITORY_INSERT",
        PreseededActorAssignmentOwnerEvidence.Eligibility.ELIGIBLE,
        Instant.EPOCH,
        9L,
        "b".repeat(64),
        "c".repeat(64),
        PreseededActorAssignmentOwnerEvidence.AccountPurpose.PRESEEDED_ACTOR_STAGING,
        PreseededActorAssignmentOwnerEvidence.AccountCurrentness.CURRENT_AT_REVALIDATION,
        "d".repeat(64),
        target.publishedReleaseBundleRef(),
        "PRESEEDED_ONLY",
        "ASSIGNED");
  }

  private static PreseededActorAssignmentExpectedTarget target(boolean fixture) {
    return new PreseededActorAssignmentExpectedTarget(
        UUID.randomUUID(),
        UUID.randomUUID(),
        "earth",
        "main",
        UUID.randomUUID().toString(),
        1L,
        UUID.randomUUID(),
        "a".repeat(64),
        UUID.randomUUID(),
        fixture ? null : "release:test",
        PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
        fixture
            ? new PreseededActorAssignmentExpectedTarget.FixturePolicySeal(
                UUID.randomUUID(), "sha256:" + "a".repeat(64))
            : null);
  }
}
