package net.firedevops.firemud.gamelogic.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.GET_LAMP;
import static net.firedevops.firemud.common.command.RegionCommandExamples.PICKUP;
import static net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder.HOLDER_CARRIED;
import static net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder.HOLDER_CONTAINER;
import static net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder.HOLDER_GROUND;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import net.firedevops.firemud.common.command.ItemBatchContract;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;
import org.junit.jupiter.api.Test;

class ItemPlannerTest {
  static final ItemFact LAMP =
      ItemFact.newBuilder()
          .setHolder(HOLDER_GROUND)
          .setItemId(PICKUP.getItem().getItemId())
          .setQuantity(1)
          .setKind(
              ItemKind.newBuilder()
                  .setKindId(PICKUP.getItem().getKindId())
                  .setName("a brass lamp")
                  .setPlural("brass lamps")
                  .addWords("light")
                  .setCanCarry(true))
          .build();
  static final ItemFact COINS =
      item(2, "a copper coin", "copper coins")
          .setQuantity(12)
          .setKind(
              ItemKind.newBuilder()
                  .setKindId(id(2))
                  .setName("a copper coin")
                  .setPlural("copper coins")
                  .setStacks(true)
                  .setCanCarry(true))
          .build();
  private static final ItemFact BAG =
      item(3, "a canvas bag", "canvas bags")
          .setVersion(7)
          .setKind(
              ItemKind.newBuilder()
                  .setKindId(id(3))
                  .setName("a canvas bag")
                  .setPlural("canvas bags")
                  .setHolds(4)
                  .setCanCarry(true))
          .build();
  private static final ItemFact CLOAK =
      item(4, "a wool cloak", "wool cloaks")
          .setHolder(HOLDER_CARRIED)
          .setKind(
              ItemKind.newBuilder()
                  .setKindId(id(4))
                  .setName("a wool cloak")
                  .setPlural("wool cloaks")
                  .setWornWhere("body")
                  .setCanCarry(true))
          .build();

  private static String id(int i) {
    return "019d22d0-8000-7178-b212-%012d".formatted(i);
  }

  private static ItemFact.Builder item(int i, String name, String plural) {
    return LAMP.toBuilder()
        .setItemId(id(i))
        .setKind(
            LAMP.getKind().toBuilder()
                .setKindId(id(i))
                .setName(name)
                .setPlural(plural)
                .clearWords());
  }

  private static PlayerAction.Builder action(Kind kind, String what) {
    return PlayerAction.newBuilder().setKind(kind).setItem(what);
  }

  private static MovePlan plan(PlayerAction.Builder action, ItemFact... facts) {
    var plan = MovePlan.newBuilder().setMove(GET_LAMP.toBuilder().setAction(action));
    new ItemPlanner().plan(plan, List.of(facts));
    if (plan.hasItem())
      assertThat(ItemBatchContract.validMutation(action.build(), plan.getItem())).isTrue();
    else assertThat(plan.getRefusalReason()).isNotBlank();
    return plan.build();
  }

  @Test
  void matchingUsesWordsAndOldestIdenticalItemButNeverGuessesBetweenKinds() {
    var later = LAMP.toBuilder().setItemId(id(7)).build();
    var tin = item(8, "a tin lamp", "tin lamps").build();
    assertThat(plan(action(Kind.KIND_GET, "the LAMP"), later, LAMP).getItem())
        .isEqualTo(PICKUP.getItem());
    var changed = LAMP.toBuilder().setVersion(9).build();
    assertThat(plan(action(Kind.KIND_GET, "lamp"), changed).getItem().getExpectedVersion())
        .isEqualTo(9);
    assertThat(plan(action(Kind.KIND_GET, "LIGHT"), LAMP, tin).getItem())
        .isEqualTo(PICKUP.getItem());
    assertThat(plan(action(Kind.KIND_GET, "lamp1"), LAMP).getRefusalReason())
        .isEqualTo("MISSING_HERE");
    var both = plan(action(Kind.KIND_GET, "lamp"), tin, later, LAMP);
    assertThat(both.getRefusalReason()).isEqualTo("AMBIGUOUS");
    assertThat(both.getPresentation().getChoicesList())
        .containsExactly("a brass lamp", "a tin lamp");
    assertThat(
            plan(
                    action(Kind.KIND_GET, "brass"),
                    LAMP.toBuilder().setKind(LAMP.getKind().toBuilder().setCanCarry(false)).build())
                .getRefusalReason())
        .isEqualTo("NOT_PORTABLE");
  }

  @Test
  void aRoomFullOfMatchesOffersOnlyTheFirstTenNames() {
    var lamps =
        IntStream.range(10, 210)
            .mapToObj(i -> item(i, "lamp %03d".formatted(i), "lamps").build())
            .toArray(ItemFact[]::new);
    var ten = plan(action(Kind.KIND_GET, "lamp"), Arrays.copyOf(lamps, 10));
    assertThat(ten.getPresentation().getChoicesList())
        .hasSize(10)
        .startsWith("lamp 010")
        .endsWith("lamp 019");
    var full = plan(action(Kind.KIND_GET, "lamp"), lamps);
    assertThat(full.getRefusalReason()).isEqualTo("AMBIGUOUS");
    assertThat(full.getPresentation().getChoicesList())
        .hasSize(11)
        .startsWith("lamp 010")
        .endsWith("lamp 019", "something else");
  }

  @Test
  void singularPluralAndExplicitStackCountsFollowTheSourceHolder() {
    var held = COINS.toBuilder().setHolder(HOLDER_CARRIED).build();
    assertThat(plan(action(Kind.KIND_GET, "coin"), COINS).getItem().getQuantity()).isOne();
    assertThat(plan(action(Kind.KIND_GET, "coins").setQuantity(5), COINS).getItem().getQuantity())
        .isEqualTo(5);
    assertThat(plan(action(Kind.KIND_GET, "coins"), COINS).getItem().getQuantity()).isEqualTo(12);
    assertThat(plan(action(Kind.KIND_GET, "coins").setQuantity(13), COINS).getRefusalReason())
        .isEqualTo("NOT_ENOUGH");
    assertThat(plan(action(Kind.KIND_DROP, "coins"), COINS).getRefusalReason())
        .isEqualTo("NOT_CARRIED");
    assertThat(plan(action(Kind.KIND_DROP, "my coins"), held).getItem().getQuantity())
        .isEqualTo(12);
    var drop = plan(action(Kind.KIND_DROP, "copper coins").setQuantity(3), held);
    assertThat(drop.getPresentation().getQuantity()).isEqualTo(3);
    assertThat(drop.getPresentation().getPlural()).isEqualTo("copper coins");
  }

  @Test
  void transfersBindExactlyTheAccessibleContainerAndContents() {
    var held = LAMP.toBuilder().setHolder(HOLDER_CARRIED).build();
    var inside =
        COINS.toBuilder().setHolder(HOLDER_CONTAINER).setContainerId(BAG.getItemId()).build();
    var take = action(Kind.KIND_TAKE, "coins").setContainer("bag");
    var put = action(Kind.KIND_PUT, "lamp").setContainer("the bag");
    for (var holder : List.of(HOLDER_CARRIED, HOLDER_GROUND)) {
      var bag = BAG.toBuilder().setHolder(holder).build();
      var stored = plan(put, held, bag);
      assertThat(stored.getItem().getContainerHolder()).isEqualTo(holder);
      assertThat(stored.getItem().getContainerVersion()).isEqualTo(7);
      assertThat(stored.getPresentation().getContainer()).isEqualTo("a canvas bag");
      var taken = plan(take, bag, inside, COINS);
      assertThat(taken.getItem().getContainerId()).isEqualTo(BAG.getItemId());
      assertThat(taken.getItem().getExpectedHolder()).isEqualTo(HOLDER_CONTAINER);
      assertThat(taken.getItem().getQuantity()).isEqualTo(12);
    }
    assertThat(plan(take, BAG, inside.toBuilder().setContainerId(id(8)).build()).getRefusalReason())
        .isEqualTo("NOT_INSIDE");
    assertThat(plan(put, held).getRefusalReason()).isEqualTo("MISSING_HERE");
    assertThat(plan(put.setContainer("lamp"), held).getRefusalReason()).isEqualTo("NOT_CONTAINER");
    assertThat(
            plan(
                    action(Kind.KIND_PUT, "bag").setContainer("bag"),
                    BAG.toBuilder().setHolder(HOLDER_CARRIED).build())
                .getRefusalReason())
        .isEqualTo("NOT_CONTAINER");
  }

  @Test
  void wornItemsMustBeRemovedAndEachSlotIsExclusive() {
    var worn = CLOAK.toBuilder().setWornWhere("body").build();
    var wear = action(Kind.KIND_WEAR, "cloak");
    var remove = action(Kind.KIND_REMOVE, "cloak");
    assertThat(plan(wear, CLOAK).getItem().getItemId()).isEqualTo(CLOAK.getItemId());
    assertThat(plan(remove, worn).getItem().getItemId()).isEqualTo(CLOAK.getItemId());
    assertThat(plan(remove, CLOAK).getRefusalReason()).isEqualTo("NOT_WORN");
    assertThat(plan(action(Kind.KIND_REMOVE, "cloak").setQuantity(2), worn).getRefusalReason())
        .isEqualTo("NOT_ENOUGH");
    assertThat(plan(wear, worn, CLOAK.toBuilder().setItemId(id(5)).build()).getRefusalReason())
        .isEqualTo("SLOT_TAKEN");
    assertThat(
            plan(action(Kind.KIND_WEAR, "lamp"), LAMP.toBuilder().setHolder(HOLDER_CARRIED).build())
                .getRefusalReason())
        .isEqualTo("NOT_WEARABLE");
    assertThat(plan(action(Kind.KIND_DROP, "cloak"), worn).getRefusalReason()).isEqualTo("WORN");
    assertThat(
            plan(action(Kind.KIND_PUT, "cloak").setContainer("bag"), worn, BAG).getRefusalReason())
        .isEqualTo("WORN");
  }

  @Test
  void theWholeNameChoosesBetweenABrassLampAndABrassLampStand() {
    var stand = item(9, "a brass lamp stand", "brass lamp stands").build();
    assertThat(plan(action(Kind.KIND_GET, "brass lamp"), LAMP, stand).getItem())
        .isEqualTo(PICKUP.getItem());
  }

  @Test
  void aSpareCloakCanBeDroppedWhileTheOlderOneIsWorn() {
    var worn = CLOAK.toBuilder().setWornWhere("body").build();
    var spare = CLOAK.toBuilder().setItemId(id(5)).build();
    assertThat(plan(action(Kind.KIND_DROP, "cloak"), worn, spare).getItem().getItemId())
        .isEqualTo(id(5));
  }

  @Test
  void anItemThisVersionNoLongerHasCanOnlyBeTakenOff() {
    var worn = CLOAK.toBuilder().setWornWhere("back").setUnusable(true).build();
    var bag = BAG.toBuilder().setUnusable(true).build();
    assertThat(plan(action(Kind.KIND_REMOVE, "cloak"), worn).hasItem()).isTrue();
    assertThat(plan(action(Kind.KIND_DROP, "cloak"), worn).getRefusalReason())
        .isEqualTo("OUT_OF_USE");
    assertThat(plan(action(Kind.KIND_TAKE, "coin").setContainer("bag"), bag).getRefusalReason())
        .isEqualTo("OUT_OF_USE");
  }
}
