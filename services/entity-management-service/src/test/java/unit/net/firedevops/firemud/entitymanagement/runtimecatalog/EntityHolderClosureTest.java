package net.firedevops.firemud.entitymanagement.runtimecatalog;

import static net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Applicability.S1_SURVIVOR;
import static net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Applicability.S2_SURVIVOR;
import static net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Applicability.S3_SOURCE_INSTANCE;
import static net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Family.CONTAINER;
import static net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Family.ITEM;
import static net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Family.STACK;
import static net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Scope.ISOLATED;
import static net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Scope.SHARED;
import static net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.TemplateDisposition.OWNER_APPLIED_REMAP;
import static net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.TemplateDisposition.UNCHANGED;
import static net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.TemplateDisposition.UNRESOLVED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Ground;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Inside;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Key;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Player;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Row;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Source;
import org.junit.jupiter.api.Test;

class EntityHolderClosureTest {
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID NAMESPACE = UUID.randomUUID();
  private static final Source SOURCE = new Source(TENANT, NAMESPACE, ISOLATED, "instance-one");

  @Test
  void ownsPlayerMembershipAcrossInstancesAndSeparatesOwnerAppliedRemap() {
    var player = new Player(NAMESPACE, ISOLATED, 21);
    var item = new Key(ITEM, 12);
    var container = new Key(CONTAINER, 12);
    var unchanged = new Key(ITEM, 13);
    var remapped = new Key(STACK, 14);
    var rows =
        List.of(
            new Row(item, TENANT, player, null, UNCHANGED),
            new Row(container, TENANT, player, item, UNCHANGED),
            new Row(unchanged, TENANT, new Inside(container), null, UNCHANGED),
            new Row(remapped, TENANT, new Inside(container), null, OWNER_APPLIED_REMAP));
    var members = EntityHolderClosure.classify(SOURCE, rows);
    assertThat(members)
        .extracting(EntityHolderClosure.Member::applicability)
        .containsExactly(S1_SURVIVOR, S1_SURVIVOR, S1_SURVIVOR, S2_SURVIVOR);
    assertThat(members).allSatisfy(member -> assertThat(member.root()).isEqualTo(player));
    assertThat(
            EntityHolderClosure.classify(
                new Source(TENANT, NAMESPACE, ISOLATED, "instance-two"), rows))
        .isEqualTo(members);
  }

  @Test
  void classifiesTogetherWhenContainerAndBackingShareAnOwnerAppliedRemap() {
    var player = new Player(NAMESPACE, ISOLATED, 21);
    var item = new Key(ITEM, 12);
    var container = new Key(CONTAINER, 12);
    var rows =
        List.of(
            new Row(item, TENANT, player, null, OWNER_APPLIED_REMAP),
            new Row(container, TENANT, player, item, OWNER_APPLIED_REMAP));
    assertThat(EntityHolderClosure.classify(SOURCE, rows))
        .extracting(EntityHolderClosure.Member::applicability)
        .containsExactly(S2_SURVIVOR, S2_SURVIVOR);
  }

  @Test
  void unchangedItemAndStackInOwnerRemappedContainerAreS2Survivors() {
    var player = new Player(NAMESPACE, ISOLATED, 21);
    var backing = new Key(ITEM, 12);
    var container = new Key(CONTAINER, 12);
    var item = new Key(ITEM, 13);
    var stack = new Key(STACK, 14);
    var inside = new Inside(container);
    var rows =
        List.of(
            new Row(backing, TENANT, player, null, OWNER_APPLIED_REMAP),
            new Row(container, TENANT, player, backing, OWNER_APPLIED_REMAP),
            new Row(item, TENANT, inside, null, UNCHANGED),
            new Row(stack, TENANT, inside, null, UNCHANGED));
    assertThat(EntityHolderClosure.classify(SOURCE, rows))
        .containsExactlyInAnyOrder(
            new EntityHolderClosure.Member(backing, player, S2_SURVIVOR),
            new EntityHolderClosure.Member(container, player, S2_SURVIVOR),
            new EntityHolderClosure.Member(item, player, S2_SURVIVOR),
            new EntityHolderClosure.Member(stack, player, S2_SURVIVOR));
  }

  @Test
  void qualifiesOnlyExactGroundInstanceIncludingItsClosedContainerMembership() {
    var ground = new Ground("instance-one", "room-one");
    var item = new Key(ITEM, 12);
    var container = new Key(CONTAINER, 12);
    var rows =
        List.of(
            new Row(item, TENANT, ground, null, UNRESOLVED),
            new Row(container, TENANT, ground, item, UNRESOLVED),
            new Row(new Key(STACK, 14), TENANT, new Inside(container), null, UNRESOLVED));
    assertThat(EntityHolderClosure.classify(SOURCE, rows))
        .containsExactlyInAnyOrder(
            new EntityHolderClosure.Member(item, ground, S3_SOURCE_INSTANCE),
            new EntityHolderClosure.Member(container, ground, S3_SOURCE_INSTANCE),
            new EntityHolderClosure.Member(new Key(STACK, 14), ground, S3_SOURCE_INSTANCE));
  }

  @Test
  void rejectsGroundInAnotherInstance() {
    var ground = new Ground("instance-two", "room-one");
    var row = new Row(new Key(ITEM, 12), TENANT, ground, null, UNRESOLVED);
    assertThatThrownBy(() -> EntityHolderClosure.classify(SOURCE, List.of(row)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Entity holder closure is not qualified");
  }

  @Test
  void rejectsPlayerInAnotherNamespaceWithTheSameScope() {
    var player = new Player(new UUID(0, 1), ISOLATED, 21);
    var row = new Row(new Key(ITEM, 12), TENANT, player, null, UNCHANGED);
    assertThatThrownBy(() -> EntityHolderClosure.classify(SOURCE, List.of(row)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Entity holder closure is not qualified");
  }

  @Test
  void rejectsPlayerWithAnotherScopeInTheSameNamespace() {
    var player = new Player(NAMESPACE, SHARED, 21);
    var row = new Row(new Key(ITEM, 12), TENANT, player, null, UNCHANGED);
    assertThatThrownBy(() -> EntityHolderClosure.classify(SOURCE, List.of(row)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Entity holder closure is not qualified");
  }

  @Test
  void incompleteHolderObservationCannotClassifyItsContents() {
    var entry =
        new Row(new Key(STACK, 14), TENANT, new Inside(new Key(CONTAINER, 12)), null, UNCHANGED);
    assertThatThrownBy(() -> EntityHolderClosure.classify(SOURCE, List.of(entry)))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
