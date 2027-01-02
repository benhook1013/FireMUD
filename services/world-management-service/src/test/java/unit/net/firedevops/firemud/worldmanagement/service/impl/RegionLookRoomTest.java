package net.firedevops.firemud.worldmanagement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import org.junit.jupiter.api.Test;

class RegionLookRoomTest {
  @Test
  void planningStaysBoundedForTheActorRoomAndExits() {
    // Count each SELECT separately, including the lookups inside each one.
    String query = RegionLookRoom.ROOM_QUERY.toUpperCase(Locale.ROOT);
    assertThat(query.split("\\bAS\\s+MATERIALIZED\\s*\\(").length - 1).isEqualTo(2);
    String[] selects = query.split("\\bSELECT\\b");
    assertThat(selects).hasSize(7); // WITH prefix, world, actors (2), answer, room and exits, room.
    for (int i = 1; i < selects.length; i++) {
      String group = selects[i];
      assertThat(group.split("\\bJOIN\\b").length - 1).as(group).isLessThanOrEqualTo(2);
    }
  }
}
