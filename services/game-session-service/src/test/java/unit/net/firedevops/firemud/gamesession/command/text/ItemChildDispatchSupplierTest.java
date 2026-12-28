package net.firedevops.firemud.gamesession.command.text;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import net.firedevops.firemud.entitymanagement.v1.ContainerItem;
import net.firedevops.firemud.entitymanagement.v1.EquipmentItem;
import net.firedevops.firemud.entitymanagement.v1.InventoryItem;
import net.firedevops.firemud.entitymanagement.v1.ListContainerContentsResponse;
import net.firedevops.firemud.entitymanagement.v1.ListEquipmentResponse;
import net.firedevops.firemud.entitymanagement.v1.PutItemIntoContainerResponse;
import net.firedevops.firemud.entitymanagement.v1.QueryInventoryResponse;
import net.firedevops.firemud.entitymanagement.v1.RemoveEquipmentResponse;
import net.firedevops.firemud.entitymanagement.v1.TakeItemFromContainerResponse;
import net.firedevops.firemud.entitymanagement.v1.WearEquipmentItemResponse;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.service.SessionContext;
import net.firedevops.firemud.gamesession.test.GameplayCommandTestFixtures;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Tests the durable dispatch marker at the actual equipment and container handler boundary. */
class ItemChildDispatchSupplierTest {
  private static final String EFFECT_ID = "effect-dispatch";
  private static final String CHEST = "container-10";
  private static final InventoryItem TORCH =
      InventoryItem.newBuilder()
          .setItemId("3")
          .setItemInstanceId("3")
          .setItemName("Torch")
          .setQuantity(1)
          .build();
  private static final EquipmentItem WORN =
      EquipmentItem.newBuilder().setItemId("3").setItemName("Torch").setSlot("HEAD").build();
  private static final InventoryItem CONTAINER =
      InventoryItem.newBuilder()
          .setItemId("10")
          .setItemName("Chest")
          .setContainerInstanceId(CHEST)
          .setQuantity(1)
          .build();
  private static final ContainerItem STORED =
      ContainerItem.newBuilder()
          .setContainerInstanceId(CHEST)
          .setItemId("3")
          .setItemName("Torch")
          .setQuantity(1)
          .build();

  private final GameLogicClient client = mock(GameLogicClient.class);
  private final SessionContext context = GameplayCommandTestFixtures.inventoryEmberline();
  private final EquipmentCommandHandler equipment = new EquipmentCommandHandler(client);
  private final ContainerCommandHandler container = new ContainerCommandHandler(client);
  private final List<String> events = new ArrayList<>();

  @ParameterizedTest
  @EnumSource(
      value = TextCommandType.class,
      names = {"WEAR", "REMOVE", "PUT", "TAKE"})
  void lookupFailureNeverRecordsDispatchOrCallsMutation(TextCommandType type) {
    stubLookups(type, false);
    var result =
        handle(
            type,
            () -> {
              throw new AssertionError("Dispatch must not be evaluated after a failed lookup");
            });

    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(events).containsExactlyElementsOf(lookupEvents(type));
    verifyLookups(type, false);
    verifyNoMoreInteractions(client);
  }

  @ParameterizedTest
  @EnumSource(
      value = TextCommandType.class,
      names = {"WEAR", "REMOVE", "PUT", "TAKE"})
  void recordsDispatchExactlyOnceAfterLookupsAndBeforeEffectAwareMutation(TextCommandType type) {
    stubLookups(type, true);
    stubMutation(type);
    var result =
        handle(
            type,
            () -> {
              events.add("dispatch");
              return EFFECT_ID;
            });

    assertThat(result.commandResult().accepted()).isTrue();
    List<String> expected = new ArrayList<>(lookupEvents(type));
    expected.add("dispatch");
    expected.add("mutation");
    if (isContainer(type)) {
      expected.add("contents");
    }
    assertThat(events).containsExactlyElementsOf(expected);
    verifyLookups(type, true);
    switch (type) {
      case WEAR -> verify(client).wearEquipment(context, "3", "3", EFFECT_ID);
      case REMOVE -> verify(client).removeEquipment(context, "HEAD", EFFECT_ID);
      case PUT ->
          verify(client).putItemIntoContainer(context, CHEST, "3", null, null, 1, EFFECT_ID);
      case TAKE ->
          verify(client).takeItemFromContainer(context, CHEST, "3", null, null, 1, EFFECT_ID);
      default -> throw new AssertionError(type);
    }
    verifyNoMoreInteractions(client);
  }

  @ParameterizedTest
  @EnumSource(
      value = TextCommandType.class,
      names = {"WEAR", "REMOVE", "PUT", "TAKE"})
  void dispatchFailurePreventsMutation(TextCommandType type) {
    stubLookups(type, true);
    var failure = new IllegalStateException("synthetic dispatch failure");
    Supplier<String> dispatch =
        () -> {
          events.add("dispatch");
          throw failure;
        };
    if (isContainer(type)) {
      var result = handle(type, dispatch);
      assertThat(result.commandResult().accepted()).isFalse();
      assertThat(result.commandResult().errorCode()).isEqualTo("CONTAINER_UNAVAILABLE");
    } else {
      assertThat(assertThrows(IllegalStateException.class, () -> handle(type, dispatch)))
          .isSameAs(failure);
    }
    List<String> expected = new ArrayList<>(lookupEvents(type));
    expected.add("dispatch");
    assertThat(events).containsExactlyElementsOf(expected);
    verifyLookups(type, false);
    verifyNoMoreInteractions(client);
  }

  private void stubLookups(TextCommandType type, boolean itemPresent) {
    if (type == TextCommandType.REMOVE) {
      when(client.listEquipment(context))
          .thenAnswer(call -> {
            events.add("equipment");
            return itemPresent
                ? ListEquipmentResponse.newBuilder().addItems(WORN).build()
                : ListEquipmentResponse.getDefaultInstance();
          });
      return;
    }
    when(client.queryInventory(context))
        .thenAnswer(call -> {
          events.add("inventory");
          var inventory = QueryInventoryResponse.newBuilder();
          if (isContainer(type)) {
            inventory.addItems(CONTAINER);
          }
          if (itemPresent && type != TextCommandType.TAKE) {
            inventory.addItems(TORCH);
          }
          return inventory.build();
        });
    if (isContainer(type)) {
      when(client.listContainerContents(context, CHEST))
          .thenAnswer(call -> {
            events.add("contents");
            return itemPresent
                ? ListContainerContentsResponse.newBuilder().addItems(STORED).build()
                : ListContainerContentsResponse.getDefaultInstance();
          });
    }
  }

  private void stubMutation(TextCommandType type) {
    switch (type) {
      case WEAR ->
          when(client.wearEquipment(context, "3", "3", EFFECT_ID))
              .thenAnswer(call -> {
                events.add("mutation");
                return WearEquipmentItemResponse.newBuilder().setEquipmentItem(WORN).build();
              });
      case REMOVE ->
          when(client.removeEquipment(context, "HEAD", EFFECT_ID))
              .thenAnswer(call -> {
                events.add("mutation");
                return RemoveEquipmentResponse.newBuilder().setEquipmentItem(WORN).build();
              });
      case PUT ->
          when(client.putItemIntoContainer(context, CHEST, "3", null, null, 1, EFFECT_ID))
              .thenAnswer(call -> {
                events.add("mutation");
                return PutItemIntoContainerResponse.newBuilder().setContainerItem(STORED).build();
              });
      case TAKE ->
          when(client.takeItemFromContainer(context, CHEST, "3", null, null, 1, EFFECT_ID))
              .thenAnswer(call -> {
                events.add("mutation");
                return TakeItemFromContainerResponse.newBuilder().setInventoryItem(TORCH).build();
              });
      default -> throw new AssertionError(type);
    }
  }

  private void verifyLookups(TextCommandType type, boolean success) {
    if (type == TextCommandType.REMOVE) {
      verify(client).listEquipment(context);
      return;
    }
    verify(client).queryInventory(context);
    int contents = (type == TextCommandType.TAKE ? 1 : 0) + (success && isContainer(type) ? 1 : 0);
    if (contents > 0) {
      verify(client, times(contents)).listContainerContents(context, CHEST);
    }
  }

  private static List<String> lookupEvents(TextCommandType type) {
    return switch (type) {
      case REMOVE -> List.of("equipment");
      case TAKE -> List.of("inventory", "contents");
      default -> List.of("inventory");
    };
  }

  private TextCommandInterpretationResult handle(TextCommandType type, Supplier<String> dispatch) {
    List<String> args =
        switch (type) {
          case PUT -> List.of("torch", "INTO", "chest");
          case TAKE -> List.of("torch", "FROM", "chest");
          default -> List.of("torch");
        };
    var command = new TextCommand(type, args, type.name() + " " + String.join(" ", args));
    return isContainer(type)
        ? container.handle(context, command, dispatch)
        : equipment.handle(context, command, dispatch);
  }

  private static boolean isContainer(TextCommandType type) {
    return type == TextCommandType.PUT || type == TextCommandType.TAKE;
  }
}
