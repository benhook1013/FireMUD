package net.firedevops.firemud.gamelogic.region;

import static net.firedevops.firemud.common.command.RegionalWords.singleLine;
import static net.firedevops.firemud.common.command.RegionalWords.words;
import static net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder.CARRIED;
import static net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder.CONTAINER;
import static net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder.GROUND;

import io.grpc.Status;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.ItemMutation;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;

/** Select concrete instances before sealing. Entity rechecks the versions and capacity in order. */
final class ItemPlanner {
  private final Map<ItemKind, Set<String>> vocabulary = new HashMap<>();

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
          || (item.getHolder() != GROUND
              && item.getHolder() != CARRIED
              && item.getHolder() != CONTAINER)
          || (item.getHolder() == CONTAINER) != !item.getContainerId().isEmpty()
          || (!item.getWornWhere().isEmpty() && item.getHolder() != CARRIED))
        throw Status.DATA_LOSS.asRuntimeException();
    }
  }

  void plan(MovePlan.Builder plan, List<ItemFact> facts) {
    var action = plan.getMove().getAction();
    var kind = action.getKind();
    var change = ItemMutation.newBuilder();
    if (kind == Kind.PUT || kind == Kind.TAKE) {
      var bag =
          select(
              plan,
              facts,
              action.getContainer(),
              "MISSING_HERE",
              item -> item.getHolder() == CARRIED || item.getHolder() == GROUND);
      if (bag == null) return;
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
          case GET -> "MISSING_HERE";
          case TAKE -> "NOT_INSIDE";
          case REMOVE -> "NOT_WORN";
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
                  case GET -> fact.getHolder() == GROUND;
                  case TAKE ->
                      fact.getHolder() == CONTAINER
                          && fact.getContainerId().equals(change.getContainerId());
                  case REMOVE -> fact.getHolder() == CARRIED && !fact.getWornWhere().isEmpty();
                  default -> fact.getHolder() == CARRIED;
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
    var type = item.getKind();
    if (!type.getCanCarry()) return "NOT_PORTABLE";
    if (amount > item.getQuantity()) return "NOT_ENOUGH";
    if ((kind == Kind.DROP || kind == Kind.PUT) && !item.getWornWhere().isEmpty()) return "WORN";
    if (kind == Kind.PUT && type.getHolds() > 0) return "NOT_CONTAINER";
    if (kind == Kind.WEAR) {
      var slot = type.getWornWhere();
      if (slot.isEmpty() || type.getStacks()) return "NOT_WEARABLE";
      if (facts.stream().anyMatch(other -> slot.equals(other.getWornWhere()))) return "SLOT_TAKEN";
    }
    return "";
  }

  private static Set<String> vocabulary(ItemKind kind) {
    var result = new HashSet<>(words(kind.getName()));
    result.addAll(words(kind.getPlural()));
    result.addAll(words(String.join(" ", kind.getWordsList())));
    return result;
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
    var query = words(reference);
    var matches = new TreeMap<String, ItemFact>();
    for (var item : facts) {
      if (!accessible.test(item) || query.isEmpty()) continue;
      var type = item.getKind();
      if (!vocabulary.computeIfAbsent(type, ItemPlanner::vocabulary).containsAll(query)) continue;
      // Canonical UUIDv7 in lexical order, with a deterministic tie break in the same millisecond.
      matches.merge(
          type.getKindId(), item, (a, b) -> a.getItemId().compareTo(b.getItemId()) < 0 ? a : b);
    }
    if (matches.isEmpty()) {
      plan.setRefusalReason(missing);
      return null;
    }
    if (matches.size() > 1) {
      plan.setRefusalReason("AMBIGUOUS");
      plan.getPresentationBuilder()
          .addAllChoices(
              matches.values().stream()
                  .map(item -> singleLine(item.getKind().getName()))
                  .sorted()
                  .toList());
      return null;
    }
    return matches.firstEntry().getValue();
  }
}
