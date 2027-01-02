package net.firedevops.firemud.entitymanagement.items;

import static net.firedevops.firemud.common.command.RegionalWords.commandName;
import static net.firedevops.firemud.entitymanagement.items.ItemHolder.carried;
import static net.firedevops.firemud.entitymanagement.items.ItemHolder.ground;
import static net.firedevops.firemud.entitymanagement.items.ItemHolder.inside;

import com.google.protobuf.Empty;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import net.firedevops.firemud.entitymanagement.v1.ItemAnswer;
import net.firedevops.firemud.entitymanagement.v1.ItemBatch;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.SealedItem;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** Evaluate in seal order, holding only this batch's bounded inventories in memory. */
final class ItemChanges {
  private final Map<ItemHolder, Map<String, ItemFact>> holders;
  private final Map<String, ItemKind> kinds;
  private final Predicate<SealedItem> readable;
  private final int carryLimit;
  private final int groundLimit;
  private final RoomFactInspection examination;
  private final Map<String, ItemHolder> touched = new LinkedHashMap<>();
  private final ArrayNode audit = JsonNodeFactory.instance.arrayNode();

  ItemChanges(
      Map<ItemHolder, Map<String, ItemFact>> holders,
      Map<String, ItemKind> kinds,
      Predicate<SealedItem> readable,
      int carryLimit,
      int groundLimit,
      RoomFactInspection examination) {
    this.holders = holders;
    this.kinds = kinds;
    this.readable = readable;
    this.carryLimit = carryLimit;
    this.groundLimit = groundLimit;
    this.examination = examination;
  }

  ItemBatchAnswers apply(ItemBatch batch) {
    var answers =
        ItemBatchAnswers.newBuilder().setBatchId(batch.getBatchId()).setDigest(batch.getDigest());
    for (var member : batch.getMembersList()) {
      var answer =
          ItemAnswer.newBuilder()
              .setOrdinal(member.getOrdinal())
              .setEffectId(member.getEffectId())
              .setCommandId(member.getMove().getCommandId());
      var pick = member.getMove();
      if (pick.getAction().getKind() == Kind.KIND_EXAMINE) {
        if (!readable.test(member)) answer.setRefusedReason("ITEMS_UNREADABLE");
        else
          answer.setExamination(
              examination.examine(
                  pick,
                  member.getMutation().getExaminePlayer(),
                  items(carried(pick)).values(),
                  items(ground(pick)).values()));
        answers.addAnswers(answer);
        continue;
      }
      String refusal = change(member);
      if (refusal == null) {
        answer.setApplied(Empty.getDefaultInstance());
        var move = member.getMove();
        var mutation = member.getMutation();
        var row =
            audit
                .addObject()
                .put("effect", member.getEffectId())
                .put("actor", move.getPlayer().getCharacterId())
                .put("action", commandName(move.getAction().getKind()))
                .put("kind", mutation.getKindId())
                .put("quantity", mutation.getQuantity())
                .put("room", move.getPlace().getRoomInstanceId());
        if (!mutation.getItemId().isEmpty()) row.put("item", mutation.getItemId());
        if (!mutation.getContainerId().isEmpty()) row.put("container", mutation.getContainerId());
      } else answer.setRefusedReason(refusal);
      answers.addAnswers(answer);
    }
    return answers.build();
  }

  private Map<String, ItemFact> items(ItemHolder holder) {
    return holders.computeIfAbsent(holder, ignored -> new HashMap<>());
  }

  private String change(SealedItem member) {
    var move = member.getMove();
    if (!readable.test(member)) return "ITEMS_UNREADABLE";
    var action = move.getAction().getKind();
    var plan = member.getMutation();
    var actor = carried(move);
    var room = ground(move);
    var bag = inside(plan.getContainerId());
    int amount = plan.getQuantity();
    if (action == Kind.KIND_CREATE) {
      var kind = kinds.get(plan.getKindId());
      if (kind == null) return "ITEM_CHANGED";
      if (!kind.getCanCarry()) return "NOT_PORTABLE";
      return transfer(null, null, actor, kind, amount, carryLimit);
    }
    var from =
        switch (action) {
          case KIND_GET -> room;
          case KIND_TAKE -> bag;
          case KIND_DROP, KIND_PUT, KIND_WEAR, KIND_REMOVE -> actor;
          default -> throw new IllegalArgumentException("Invalid item action");
        };
    var item = items(from).get(plan.getItemId());
    if (from.type() != plan.getExpectedHolder()
        || item == null
        || !item.getKind().getKindId().equals(plan.getKindId())
        || (!item.getKind().getStacks() && item.getVersion() != plan.getExpectedVersion()))
      return "ITEM_CHANGED";
    if (action == Kind.KIND_REMOVE) {
      if (item.getWornWhere().isEmpty()) return "ITEM_CHANGED";
      set(actor, item.toBuilder().clearWornWhere().setVersion(item.getVersion() + 1).build());
      return null;
    }
    if (item.getUnusable()) return "OUT_OF_USE";
    var kind = item.getKind();
    if (!kind.getCanCarry()) return "NOT_PORTABLE";
    if (amount > item.getQuantity()) return "NOT_ENOUGH";
    if (action == Kind.KIND_WEAR) {
      String slot = kind.getWornWhere();
      if (slot.isEmpty() || kind.getStacks()) return "NOT_WEARABLE";
      if (items(actor).values().stream().anyMatch(i -> slot.equals(i.getWornWhere())))
        return "SLOT_TAKEN";
      set(actor, item.toBuilder().setWornWhere(slot).setVersion(item.getVersion() + 1).build());
      return null;
    }
    if (!item.getWornWhere().isEmpty()) return "WORN";
    int limit = action == Kind.KIND_DROP ? groundLimit : carryLimit;
    if (action == Kind.KIND_PUT || action == Kind.KIND_TAKE) {
      var parent = plan.getContainerHolder() == Holder.HOLDER_GROUND ? room : actor;
      var container = items(parent).get(bag.id());
      if (container == null
          || container.getVersion() != plan.getContainerVersion()
          || parent.type() != plan.getContainerHolder()) return "ITEM_CHANGED";
      if (container.getUnusable()) return "OUT_OF_USE";
      int capacity = container.getKind().getHolds();
      if (capacity <= 0 || kind.getHolds() > 0) return "NOT_CONTAINER";
      if (action == Kind.KIND_PUT) limit = capacity;
    }
    var to =
        switch (action) {
          case KIND_PUT -> bag;
          case KIND_DROP -> room;
          default -> actor;
        };
    return transfer(from, item, to, kind, amount, limit);
  }

  /** Check all refusals before touching either side. A stack consumes one place. */
  private String transfer(
      ItemHolder from, ItemFact item, ItemHolder to, ItemKind kind, int amount, int limit) {
    var target = items(to);
    var stack =
        kind.getStacks()
            ? target.values().stream()
                .filter(i -> i.getKind().getKindId().equals(kind.getKindId()))
                .findFirst()
                .orElse(null)
            : null;
    int needed = kind.getStacks() ? (stack == null ? 1 : 0) : amount;
    if (needed > limit - target.size())
      return switch (to.type()) {
        case HOLDER_CARRIED -> "CARRY_FULL";
        case HOLDER_GROUND -> "GROUND_FULL";
        default -> "CONTAINER_FULL";
      };
    if (stack != null && amount > Integer.MAX_VALUE - stack.getQuantity()) return "NOT_ENOUGH";
    boolean whole = item != null && item.getQuantity() == amount;
    if (whole) {
      items(from).remove(item.getItemId());
      touched.put(item.getItemId(), from);
    } else if (item != null) {
      set(
          from,
          item.toBuilder()
              .setQuantity(item.getQuantity() - amount)
              .setVersion(item.getVersion() + 1)
              .build());
    }
    if (stack != null) {
      set(
          to,
          stack.toBuilder()
              .setQuantity(stack.getQuantity() + amount)
              .setVersion(stack.getVersion() + 1)
              .build());
    } else {
      for (int i = 0; i < needed; i++) {
        set(
            to,
            ItemFact.newBuilder()
                .setKind(kind)
                .setItemId(whole ? item.getItemId() : newId())
                .setQuantity(kind.getStacks() ? amount : 1)
                .setVersion(whole ? item.getVersion() + 1 : 1)
                .setHolder(to.type())
                .setContainerId(to.type() == Holder.HOLDER_CONTAINER ? to.id() : "")
                .build());
      }
    }
    return null;
  }

  private void set(ItemHolder holder, ItemFact item) {
    items(holder).put(item.getItemId(), item);
    touched.put(item.getItemId(), holder);
  }

  private static String newId() {
    var random = UUID.randomUUID();
    return new UUID(
            (System.currentTimeMillis() << 16)
                | 0x7000L
                | (random.getMostSignificantBits() & 0xfffL),
            random.getLeastSignificantBits())
        .toString();
  }

  void persist(ItemStore store, ItemBatch batch) {
    var writes = JsonNodeFactory.instance.arrayNode();
    var deletes = JsonNodeFactory.instance.arrayNode();
    touched.forEach((id, holder) -> {
      var item = items(holder).get(id);
      if (item == null) deletes.add(id);
      else {
        var row =
            writes
                .addObject()
                .put("id", id)
                .put("kind", item.getKind().getKindId())
                .put("defined", item.getKind().getGameVersionId())
                .put("stacks", item.getKind().getStacks())
                .put("qty", item.getQuantity())
                .put("version", item.getVersion());
        if (!item.getWornWhere().isEmpty()) row.put("slot", item.getWornWhere());
        holder.put(row);
      }
    });
    store.save(batch, deletes, writes, audit);
  }
}
