package net.firedevops.firemud.worldmanagement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import org.junit.jupiter.api.Test;

class RegionLookRoomTest {
  @Test
  void planningStaysBoundedForTheActorRoomAndExits() {
    // Count each SELECT separately, including the outer query after the second CTE.
    String query = RegionLookRoom.ROOM_QUERY.toUpperCase(Locale.ROOT);
    assertThat(query.split("\\bAS\\s+MATERIALIZED\\s*\\(").length - 1).isEqualTo(2);
    String[] selects = query.split("\\bSELECT\\b");
    assertThat(selects).hasSize(4); // WITH prefix followed by the three selects.
    for (int i = 1; i < selects.length; i++) {
      String group = selects[i];
      assertThat(group.split("\\bJOIN\\b").length - 1).as(group).isLessThanOrEqualTo(2);
    }
  }
}
