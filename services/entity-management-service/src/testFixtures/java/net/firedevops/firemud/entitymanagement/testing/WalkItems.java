package net.firedevops.firemud.entitymanagement.testing;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.entitymanagement.items.WorldItemSetup;
import net.firedevops.firemud.entitymanagement.items.WorldItemSetup.Placement;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/** The made-up things that a launched walk starts with, all lying in its first room. */
public final class WalkItems {
  /** The default of {@code firemud.items.ground-limit}. */
  private static final int GROUND_LIMIT = 200;

  private WalkItems() {}

  /** Call once the world is active and before anyone enters. Repeating the call changes nothing. */
  public static void install(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      UUID tenant,
      UUID instance,
      UUID version,
      long firstRoom) {
    var lamp = kind(version, "a brass lamp", "brass lamps", "lamp").build();
    var coins = kind(version, "a copper coin", "copper coins", "coin").setStacks(true).build();
    var bag = kind(version, "a canvas bag", "canvas bags", "bag").setHolds(5).build();
    var cloak = kind(version, "a wool cloak", "wool cloaks", "cloak").setWornWhere("back").build();
    new WorldItemSetup(dsl, transactions, GROUND_LIMIT)
        .install(
            tenant,
            instance,
            version,
            List.of(lamp, coins, bag, cloak),
            List.of(
                place(firstRoom, lamp, 1),
                place(firstRoom, coins, 10),
                place(firstRoom, bag, 1),
                place(firstRoom, cloak, 1)));
  }

  private static ItemKind.Builder kind(UUID version, String name, String plural, String word) {
    var id = UUID.nameUUIDFromBytes((version + "/" + name).getBytes(StandardCharsets.UTF_8));
    return ItemKind.newBuilder()
        .setKindId(id.toString())
        .setGameVersionId(version.toString())
        .setName(name)
        .setPlural(plural)
        .addWords(word)
        .setCanCarry(true);
  }

  private static Placement place(long room, ItemKind kind, int quantity) {
    return new Placement(room, UUID.fromString(kind.getKindId()), quantity);
  }
}
