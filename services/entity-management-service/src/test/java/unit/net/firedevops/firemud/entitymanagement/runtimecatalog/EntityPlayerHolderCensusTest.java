package net.firedevops.firemud.entitymanagement.runtimecatalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.util.List;
import java.util.UUID;
import java.util.stream.LongStream;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Family;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Key;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Player;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Scope;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityPlayerHolderCensus.PhysicalRow;
import org.junit.jupiter.api.Test;

class EntityPlayerHolderCensusTest {
  private static final Player PLAYER = new Player(UUID.randomUUID(), Scope.SHARED, 11);

  @Test
  void readsPlayerItemBackedContainerAndStoredContentsInDeterministicOrder() {
    var exterior =
        new PhysicalRow(new Key(Family.ITEM, 1), 73, 11L, null, null, null, null, 99, false);
    var container =
        new PhysicalRow(new Key(Family.CONTAINER, 1), 73, 11L, null, null, null, 1L, 99, false);
    var inside =
        new PhysicalRow(new Key(Family.STACK, 1), 73, null, null, null, 1L, null, 89, false);
    var first = EntityPlayerHolderCensus.qualify(73, PLAYER, List.of(container, inside, exterior));
    var second = EntityPlayerHolderCensus.qualify(73, PLAYER, List.of(exterior, inside, container));
    assertThat(first).isEqualTo(second);
    assertThat(first.physicalFamiliesOnly())
        .extracting(member -> member.key().family())
        .containsExactly(Family.ITEM, Family.STACK, Family.CONTAINER);
    assertThat(first.physicalFamiliesOnly().get(1).parentContainer()).isEqualTo(container.key());
    assertThat(first.physicalFamiliesOnly().get(2).backingItem()).isEqualTo(exterior.key());
  }

  @Test
  void retainsAllRowsAndOrdersDeterministicallyAtTheLimit() {
    var full =
        LongStream.iterate(512, id -> id - 1)
            .limit(512)
            .mapToObj(id ->
                new PhysicalRow(
                    new Key(Family.ITEM, id), 73, 11L, null, null, null, null, 99, false))
            .toList();
    var result = EntityPlayerHolderCensus.qualify(73, PLAYER, full).physicalFamiliesOnly();
    assertThat(result).hasSize(512);
    assertThat(result.stream().map(member -> member.key().id()))
        .containsExactlyElementsOf(LongStream.rangeClosed(1, 512).boxed().toList());
  }

  @Test
  void holdsIncompleteOrOversizedPhysicalObservation() {
    var inside =
        new PhysicalRow(new Key(Family.STACK, 1), 73, null, null, null, 1L, null, 89, false);
    assertThatIllegalStateException()
        .isThrownBy(() -> EntityPlayerHolderCensus.qualify(73, PLAYER, List.of(inside)));
    var oversized =
        LongStream.rangeClosed(1, 513)
            .mapToObj(id ->
                new PhysicalRow(
                    new Key(Family.ITEM, id), 73, 11L, null, null, null, null, 99, false))
            .toList();
    assertThatIllegalStateException()
        .isThrownBy(() -> EntityPlayerHolderCensus.qualify(73, PLAYER, oversized));
  }
}
