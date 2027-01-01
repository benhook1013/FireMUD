package net.firedevops.firemud.gamelogic.region;

import static net.firedevops.firemud.common.command.RegionalWords.singleLine;
import static net.firedevops.firemud.common.command.RegionalWords.words;
import static net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder.HOLDER_CARRIED;
import static net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder.HOLDER_CONTAINER;
import static net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder.HOLDER_GROUND;

import io.grpc.Status;
import java.util.HashSet;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.firedevops.firemud.common.command.RegionalWords.ItemNames;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.ItemMutation;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;

/** Select concrete instances before sealing. Entity rechecks the versions and capacity in order. */
final class ItemPlanner {
  // A whole room can match one word. Bound the question, for the player and for the region's reply.
  private static final int MAX_CHOICES = 10;

  private final ItemNames names = new ItemNames();

  static void checkFacts(List<ItemFact> facts) {
    var ids = new HashSet<String>();
    for (var item : facts) {
      var kind = item.getKind();
      if (!item.getUnknownFields().asMap().isEmpty()
          || !kind.getUnknownFields().asMap().isEmpty()
          || item.getItemId().isEmpty()
          || !ids.add(item.getItemId())
          || item.getVersion() < 0
          || item.getQuantity() < 1
          || (!kind.getStacks() && item.getQuantity() != 1)
          || kind.getKindId().isEmpty()
          || kind.getName().isBlank()
          || kind.getPlural().isBlank()
          || (item.getHolder() != HOLDER_GROUND
              && item.getHolder() != HOLDER_CARRIED
              && item.getHolder() != HOLDER_CONTAINER)
          || (item.getHolder() == HOLDER_CONTAINER) != !item.getContainerId().isEmpty()
          || (!item.getWornWhere().isEmpty() && item.getHolder() != HOLDER_CARRIED))
        throw Status.DATA_LOSS.asRuntimeException();
    }
  }

  void plan(MovePlan.Builder plan, List<ItemFact> facts) {
    var action = plan.getMove().getAction();
    var kind = action.getKind();
    var change = ItemMutation.newBuilder();
    if (kind == Kind.KIND_PUT || kind == Kind.KIND_TAKE) {
      var bag =
          select(
              plan,
              facts,
              action.getContainer(),
              "MISSING_HERE",
              item -> item.getHolder() == HOLDER_CARRIED || item.getHolder() == HOLDER_GROUND);
      if (bag == null) return;
      if (bag.getUnusable()) {
        plan.setRefusalReason("OUT_OF_USE");
        return;
      }
      if (bag.getKind().getHolds() <= 0) {
        plan.setRefusalReason("NOT_CONTAINER");
        return;
      }
      change
          .setContainerId(bag.getItemId())
          .setContainerVersion(bag.getVersion())
          .setContainerHolder(bag.getHolder());
      plan.getPresentationBuilder().setContainer(singleLine(bag.getKind().getName()));
    }
    var missing =
        switch (kind) {
          case KIND_GET -> "MISSING_HERE";
          case KIND_TAKE -> "NOT_INSIDE";
          case KIND_REMOVE -> "NOT_WORN";
          default -> "NOT_CARRIED";
        };
    var item =
        select(
            plan,
            facts,
            action.getItem(),
            missing,
            fact ->
                switch (kind) {
                  case KIND_GET -> fact.getHolder() == HOLDER_GROUND;
                  case KIND_TAKE ->
                      fact.getHolder() == HOLDER_CONTAINER
                          && fact.getContainerId().equals(change.getContainerId());
                  case KIND_REMOVE ->
                      fact.getHolder() == HOLDER_CARRIED && !fact.getWornWhere().isEmpty();
                  default -> fact.getHolder() == HOLDER_CARRIED;
                });
    if (item == null) return;
    var type = item.getKind();
    int amount =
        action.hasQuantity()
            ? action.getQuantity()
            : type.getStacks() && plural(type, words(action.getItem())) ? item.getQuantity() : 1;
    var refusal = refusal(kind, item, facts, amount);
    if (!refusal.isEmpty()) {
      plan.setRefusalReason(refusal);
      return;
    }
    plan.getPresentationBuilder()
        .setItem(singleLine(type.getName()))
        .setPlural(singleLine(type.getPlural()))
        .setQuantity(amount);
    plan.setItem(
        change
            .setItemId(item.getItemId())
            .setKindId(type.getKindId())
            .setQuantity(amount)
            .setExpectedVersion(item.getVersion())
            .setExpectedHolder(item.getHolder()));
  }

  private static String refusal(Kind kind, ItemFact item, List<ItemFact> facts, int amount) {
    if (kind == Kind.KIND_REMOVE) return amount == 1 ? "" : "NOT_ENOUGH";
    if (item.getUnusable()) return "OUT_OF_USE";
    var type = item.getKind();
    if (!type.getCanCarry()) return "NOT_PORTABLE";
    if (amount > item.getQuantity()) return "NOT_ENOUGH";
    if ((kind == Kind.KIND_DROP || kind == Kind.KIND_PUT) && !item.getWornWhere().isEmpty())
      return "WORN";
    if (kind == Kind.KIND_PUT && type.getHolds() > 0) return "NOT_CONTAINER";
    if (kind == Kind.KIND_WEAR) {
      var slot = type.getWornWhere();
      if (slot.isEmpty() || type.getStacks()) return "NOT_WEARABLE";
      if (facts.stream().anyMatch(other -> slot.equals(other.getWornWhere()))) return "SLOT_TAKEN";
    }
    return "";
  }

  private static boolean plural(ItemKind kind, List<String> query) {
    var singular = words(kind.getName());
    return words(kind.getPlural()).stream()
        .anyMatch(word -> !singular.contains(word) && query.contains(word));
  }

  private ItemFact select(
      MovePlan.Builder plan,
      List<ItemFact> facts,
      String reference,
      String missing,
      Predicate<ItemFact> accessible) {
    var matches = names.matches(facts, reference, accessible);
    if (matches.isEmpty()) {
      plan.setRefusalReason(missing);
      return null;
    }
    if (matches.size() > 1) {
      plan.setRefusalReason("AMBIGUOUS");
      plan.getPresentationBuilder()
          .addAllChoices(
              Stream.concat(
                      matches.values().stream()
                          .map(item -> singleLine(item.getKind().getName()))
                          .sorted()
                          .limit(MAX_CHOICES),
                      matches.size() > MAX_CHOICES ? Stream.of("something else") : Stream.empty())
                  .toList());
      return null;
    }
    return matches.firstEntry().getValue();
  }
}
