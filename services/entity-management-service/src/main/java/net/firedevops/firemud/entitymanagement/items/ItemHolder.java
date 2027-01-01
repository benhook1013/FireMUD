package net.firedevops.firemud.entitymanagement.items;

import net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import tools.jackson.databind.node.ObjectNode;

/** A holder within one tenant. A bag retains its identity when it moves. */
record ItemHolder(Holder type, String scope, String id) {
  static ItemHolder carried(PickedMove move) {
    var player = move.getPlayer();
    return new ItemHolder(
        Holder.HOLDER_CARRIED, player.getPlayableStateNamespaceId(), player.getCharacterId());
  }

  static ItemHolder ground(PickedMove move) {
    return new ItemHolder(
        Holder.HOLDER_GROUND,
        move.getPlayer().getGameInstanceId(),
        Long.toString(move.getPlace().getRoomInstanceId()));
  }

  static ItemHolder inside(String id) {
    return new ItemHolder(Holder.HOLDER_CONTAINER, "", id);
  }

  void put(ObjectNode row) {
    switch (type) {
      case HOLDER_CARRIED -> row.put("ns", scope).put("actor", id);
      case HOLDER_GROUND -> row.put("world", scope).put("room", Long.parseLong(id));
      case HOLDER_CONTAINER -> row.put("container", id);
      default -> throw new IllegalArgumentException("Missing item holder");
    }
  }
}
