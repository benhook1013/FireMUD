package net.firedevops.firemud.entitymanagement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import net.firedevops.firemud.entitymanagement.entity.EntityMutationEffect;
import net.firedevops.firemud.entitymanagement.repository.EntityMutationEffectRepository;
import net.firedevops.firemud.entitymanagement.v1.InventoryItem;
import net.firedevops.firemud.entitymanagement.v1.PickupItemFromRoomResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

class EntityMutationEffectReplayServiceTest {
  private static final String DIGEST = "a".repeat(64);
  private final EntityMutationEffectRepository repository =
      Mockito.mock(EntityMutationEffectRepository.class);
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final EntityMutationEffectReplayService service =
      new EntityMutationEffectReplayService(repository, meterRegistry);

  @Test
  void executeRejectsMissingOrBlankEffectIdBeforeMutation() {
    AtomicBoolean mutationCalled = new AtomicBoolean(false);
    Supplier<PickupItemFromRoomResponse> mutation =
        () -> {
          mutationCalled.set(true);
          return pickupResponse("Torch");
        };

    for (String effectId : new String[] {null, "", " \t "}) {
      assertThatThrownBy(() ->
              service.execute(
                  1L,
                  effectId,
                  "PickupItemFromRoom",
                  DIGEST,
                  mutation,
                  PickupItemFromRoomResponse::parseFrom))
          .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
          .hasMessageContaining("Effect id is required");
    }

    assertThat(mutationCalled).isFalse();
    Mockito.verifyNoInteractions(repository);
  }

  @Test
  void executeReplaysStoredAppliedResponseWithoutCallingMutation() {
    EntityMutationEffect effect = new EntityMutationEffect();
    effect.setTenantId(1L);
    effect.setEffectId("effect-1");
    effect.setOperationName("PickupItemFromRoom");
    effect.setRequestDigest(DIGEST);
    effect.setStatus("APPLIED");
    effect.setResponsePayload(pickupResponse("Torch").toByteArray());
    when(repository.findByTenantIdAndEffectId(1L, "effect-1")).thenReturn(Optional.of(effect));
    AtomicBoolean mutationCalled = new AtomicBoolean(false);
    Supplier<PickupItemFromRoomResponse> mutation =
        () -> {
          mutationCalled.set(true);
          return pickupResponse("Wrong");
        };

    PickupItemFromRoomResponse response =
        service.execute(
            1L,
            "effect-1",
            "PickupItemFromRoom",
            DIGEST,
            mutation,
            PickupItemFromRoomResponse::parseFrom);

    assertThat(response.getInventoryItem().getItemName()).isEqualTo("Torch");
    assertThat(mutationCalled).isFalse();
    assertThat(
            meterRegistry
                .get("entitymanagement.mutation.effect.execution")
                .tag("operation", "PickupItemFromRoom")
                .tag("effect_status", "REPLAY_NOOP")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void executeStoresFirstAppliedResponse() {
    EntityMutationEffect effect = new EntityMutationEffect();
    effect.setTenantId(1L);
    effect.setEffectId("effect-1");
    effect.setOperationName("PickupItemFromRoom");
    effect.setRequestDigest(DIGEST);
    effect.setStatus("IN_PROGRESS");
    when(repository.tryClaim(1L, "effect-1", "PickupItemFromRoom", DIGEST))
        .thenReturn(Optional.of(effect));
    PickupItemFromRoomResponse expected = pickupResponse("Lantern");

    PickupItemFromRoomResponse response =
        service.execute(
            1L,
            "effect-1",
            "PickupItemFromRoom",
            DIGEST,
            () -> expected,
            PickupItemFromRoomResponse::parseFrom);

    assertThat(response).isSameAs(expected);
    ArgumentCaptor<EntityMutationEffect> captor =
        ArgumentCaptor.forClass(EntityMutationEffect.class);
    verify(repository).complete(captor.capture());
    assertThat(captor.getValue().getStatus()).isEqualTo("APPLIED");
    assertThat(captor.getValue().getResponsePayload()).isEqualTo(expected.toByteArray());
    assertThat(
            meterRegistry
                .get("entitymanagement.mutation.effect.execution")
                .tag("operation", "PickupItemFromRoom")
                .tag("effect_status", "APPLIED")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void changedOperationCannotReuseEvenAnIdenticalDigest() {
    var effect = new EntityMutationEffect();
    effect.setOperationName("DropItemToRoom");
    effect.setRequestDigest(DIGEST);
    effect.setStatus("APPLIED");
    effect.setResponsePayload(pickupResponse("Torch").toByteArray());
    when(repository.findByTenantIdAndEffectId(1L, "effect-1")).thenReturn(Optional.of(effect));

    assertThatThrownBy(() ->
            service.execute(
                1L,
                "effect-1",
                "PickupItemFromRoom",
                DIGEST,
                () -> {
                  throw new AssertionError("must not apply");
                },
                PickupItemFromRoomResponse::parseFrom))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("different mutation");
  }

  @Test
  void changedDigestCannotReuseTheSameOperation() {
    var effect = new EntityMutationEffect();
    effect.setOperationName("PickupItemFromRoom");
    effect.setRequestDigest(DIGEST);
    effect.setStatus("APPLIED");
    effect.setResponsePayload(pickupResponse("Torch").toByteArray());
    String changedDigest = "b".repeat(64);
    when(repository.tryClaim(1L, "effect-1", "PickupItemFromRoom", changedDigest))
        .thenReturn(Optional.empty());
    when(repository.findByTenantIdAndEffectId(1L, "effect-1")).thenReturn(Optional.of(effect));
    AtomicBoolean mutationCalled = new AtomicBoolean(false);

    assertThatThrownBy(() ->
            service.execute(
                1L,
                "effect-1",
                "PickupItemFromRoom",
                changedDigest,
                () -> {
                  mutationCalled.set(true);
                  return pickupResponse("Wrong");
                },
                PickupItemFromRoomResponse::parseFrom))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("different mutation");

    assertThat(mutationCalled).isFalse();
    verify(repository, Mockito.never()).complete(Mockito.any());
  }

  private PickupItemFromRoomResponse pickupResponse(String itemName) {
    return PickupItemFromRoomResponse.newBuilder()
        .setInventoryItem(InventoryItem.newBuilder().setItemId("7").setItemName(itemName).build())
        .build();
  }
}
