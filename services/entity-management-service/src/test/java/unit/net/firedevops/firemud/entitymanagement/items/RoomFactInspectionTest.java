package net.firedevops.firemud.entitymanagement.items;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

class RoomFactInspectionTest {
  @Test
  void loadsOnlyNewGroundKindsInExaminationOrderIncludingItemsPlacedLater() {
    String lamp = "00000000-0000-0000-0000-000000000001";
    String stone = "00000000-0000-0000-0000-000000000002";
    String book = "00000000-0000-0000-0000-000000000003";
    var calls = new ArrayList<Set<String>>();
    JsonNode lampLines = JsonNodeFactory.instance.arrayNode().add("A lamp.");
    JsonNode bookLines = JsonNodeFactory.instance.arrayNode().add("A book.");
    var portable =
        new RoomFactInspection.PortableLines(
            ids -> {
              calls.add(ids);
              return ids.contains(lamp) ? Map.of(lamp, lampLines) : Map.of(book, bookLines);
            });

    portable.include(List.of());
    assertThat(calls).isEmpty();
    portable.include(List.of(item(lamp), item(lamp), item(stone)));
    assertThat(calls).containsExactly(Set.of(lamp, stone));
    assertThat(portable.get(lamp)).isEqualTo(lampLines);
    assertThat(portable.get(stone)).isNull();

    // A later examination sees a new ground kind, without loading the older ones again.
    portable.include(List.of(item(lamp), item(stone), item(book)));
    portable.include(List.of(item(stone), item(book)));
    assertThat(calls).containsExactly(Set.of(lamp, stone), Set.of(book));
    assertThat(portable.get(book)).isEqualTo(bookLines);
    assertThat(portable.get(stone)).isNull();
  }

  private static ItemFact item(String kindId) {
    return ItemFact.newBuilder().setKind(ItemKind.newBuilder().setKindId(kindId)).build();
  }
}
