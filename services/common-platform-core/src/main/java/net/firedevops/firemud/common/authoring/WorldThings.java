package net.firedevops.firemud.common.authoring;

import static net.firedevops.firemud.common.authoring.WorldContent.invalid;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Predicate;
import net.firedevops.firemud.common.command.RegionalWords;
import net.firedevops.firemud.common.gamedesign.CommandSource;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The things of one published version: what each kind is, and how many lie in which room when a
 * world starts. A publication names them by digest, like the HELP topics. Entity refuses a setup
 * that breaks these limits, so they are checked here, before anyone can launch the version.
 */
public final class WorldThings {
  static final int MAX_THINGS = 500;

  /** One room's ground holds this many separate things. A stack counts as one. */
  static final int MAX_IN_ROOM = 200;

  /** The launch places everything in one short step. */
  static final int MAX_PLACED = 10_000;

  static final int MAX_HOLDS = 200;
  private static final int MAX_STACK = 1_000_000;
  private static final int MAX_NAMES = 20;
  private static final ObjectMapper JSON = new ObjectMapper();

  /** {@code starts} counts what lies in each room, by the room's key. */
  public record Thing(
      String name,
      String plural,
      List<String> names,
      boolean stacks,
      int holds,
      String worn,
      Map<String, Integer> starts) {
    public Thing {
      names = List.copyOf(names);
      starts = Collections.unmodifiableMap(new TreeMap<>(starts));
    }

    @Override
    public String toString() {
      return "Thing";
    }
  }

  private final Map<String, Thing> things;
  private final WorldPopulation population;
  private final byte[] canonicalBytes;
  private final String digest;

  private WorldThings(Map<String, Thing> things, WorldPopulation population) {
    this.population = population;
    this.things = Collections.unmodifiableMap(new TreeMap<>(things));
    var part = new TreeMap<String, Object>();
    part.put("things", Map.of());
    includeIn(part);
    try {
      canonicalBytes = Rfc8785CanonicalJson.canonicalizeStrictUtf8(JSON.writeValueAsString(part));
    } catch (IOException impossible) {
      throw new IllegalStateException("Checked things are not canonical JSON", impossible);
    }
    if (canonicalBytes.length > WorldManifest.MAX_PART_BYTES)
      throw invalid("things: larger than " + WorldManifest.MAX_PART_BYTES + " canonical bytes");
    digest = CommandSource.sha256(canonicalBytes);
  }

  private WorldThings(WorldThings source) {
    this.things = source.things; // An unmodifiable map of immutable Thing records.
    this.population = source.population.copy();
    this.canonicalBytes = source.canonicalBytes.clone();
    this.digest = source.digest;
  }

  WorldThings copy() {
    return new WorldThings(this);
  }

  public static WorldThings empty() {
    return parse(JSON.createObjectNode(), WorldContent::isKey);
  }

  public static WorldThings fromStored(byte[] stored) {
    try {
      var root = JSON.readTree(new String(stored, StandardCharsets.UTF_8));
      var result = parse(root, WorldContent::isKey);
      if (Arrays.equals(result.canonicalBytes, stored)) return result;
    } catch (RuntimeException invalid) {
      // The cause may quote the things' text.
      throw new IllegalArgumentException("Stored things are invalid");
    }
    throw new IllegalArgumentException("Stored things are not canonical");
  }

  static WorldThings parse(JsonNode root, Predicate<String> isRoom) {

    var things = new TreeMap<String, Thing>();
    var inRoom = new HashMap<String, Integer>();
    int placed = 0;
    if (root.has("things"))
      for (var entry : WorldContent.entries(root, "things", MAX_THINGS)) {
        String where = "thing " + entry.getKey();
        var value = entry.getValue();
        if (value.has("room")) {
          if (value.has("carry") || value.has("starts"))
            throw invalid(where + ": a fixed thing cannot be carried or have starts");
          continue;
        }
        var thing = thing(value, where, isRoom);
        for (var start : thing.starts().entrySet()) {
          int slots = thing.stacks() ? 1 : start.getValue();
          placed += slots;
          if (inRoom.merge(start.getKey(), slots, Integer::sum) > MAX_IN_ROOM)
            throw invalid(
                "room " + start.getKey() + ": more than " + MAX_IN_ROOM + " things start here");
          if (placed > MAX_PLACED)
            throw invalid("things: more than " + MAX_PLACED + " start in this world");
        }
        things.put(entry.getKey(), thing);
      }
    return new WorldThings(things, WorldPopulation.parse(root, isRoom, things.keySet()));
  }

  private static Thing thing(JsonNode node, String where, Predicate<String> isRoom) {
    WorldContent.object(node, where);
    WorldContent.onlyFields(
        node,
        where,
        Set.of("name", "plural", "names", "carry", "stacks", "holds", "worn", "starts", "examine"));
    if (!flag(node, "carry", where)) throw invalid(where + ": carry must be true");
    if (node.has("examine") && !node.get("examine").isArray())
      throw invalid(where + ": examine must be a list");
    boolean stacks = flag(node, "stacks", where);
    String name = label(node.get("name"), where + ": name");
    if (stacks && !node.has("plural"))
      throw invalid(where + ": a thing that stacks needs a plural");
    String plural = node.has("plural") ? label(node.get("plural"), where + ": plural") : name;
    var words = node.get("names");
    if (words == null || !words.isArray() || words.isEmpty() || words.size() > MAX_NAMES)
      throw invalid(where + ": names must list 1 to " + MAX_NAMES + " words");
    var names = new ArrayList<String>();
    for (var word : words) names.add(label(word, where + ": names"));
    if (RegionalWords.words(name + " " + plural + " " + String.join(" ", names)).isEmpty())
      throw invalid(where + ": name, plural or names must supply a searchable word");
    int holds = node.has("holds") ? number(node.get("holds"), where + ": holds", MAX_HOLDS) : 0;
    String worn = node.has("worn") ? label(node.get("worn"), where + ": worn") : "";
    if (stacks && (holds > 0 || !worn.isEmpty()))
      throw invalid(where + ": a thing that stacks can't hold things or be worn");
    var starts = new TreeMap<String, Integer>();
    if (node.has("starts")) {
      WorldContent.object(node.get("starts"), where + " starts");
      for (var start : node.get("starts").properties()) {
        // An unknown room could be any text, so it is not repeated.
        if (!isRoom.test(start.getKey())) throw invalid(where + ": starts in an unknown room");
        starts.put(
            start.getKey(),
            number(
                start.getValue(),
                where + ": starts in " + start.getKey(),
                stacks ? MAX_STACK : MAX_IN_ROOM));
      }
    }
    return new Thing(name, plural, names, stacks, holds, worn, starts);
  }

  private static boolean flag(JsonNode node, String field, String where) {
    var value = node.get(field);
    if (value == null) return false;
    if (!value.isBoolean()) throw invalid(where + ": " + field + " must be true or false");
    return value.booleanValue();
  }

  static int number(JsonNode node, String where, int most) {
    if (!node.isIntegralNumber()
        || !node.canConvertToInt()
        || node.intValue() < 1
        || node.intValue() > most) throw invalid(where + " must be a number from 1 to " + most);
    return node.intValue();
  }

  /** Players type these words, so they keep to what every client can send. */
  static String label(JsonNode node, String where) {
    String text = WorldContent.text(node, where, WorldContent.MAX_NAME, false);
    if (!text.equals(text.strip())) throw invalid(where + " starts or ends with a space");
    if (text.chars().anyMatch(letter -> letter < 32 || letter > 126))
      throw invalid(where + " uses a character outside plain ASCII");
    return text;
  }

  void includeIn(Map<String, Object> content) {
    var objects = new TreeMap<String, Object>();
    things.forEach((key, thing) -> {
      var object = new TreeMap<String, Object>();
      object.put("name", thing.name());
      object.put("plural", thing.plural());
      object.put("names", thing.names());
      object.put("carry", true);
      if (thing.stacks()) object.put("stacks", true);
      if (thing.holds() > 0) object.put("holds", thing.holds());
      if (!thing.worn().isEmpty()) object.put("worn", thing.worn());
      if (!thing.starts().isEmpty()) object.put("starts", thing.starts());
      population.includeExamine(key, object);
      objects.put(key, object);
    });
    population.includeIn(content, objects);
  }

  /** The kind's ID is the same in every version of the tenant's game. */
  public static UUID kindId(UUID tenant, String key) {
    return WorldManifest.placeId(tenant, "thing", key);
  }

  /** Every portable thing by key, in key order. */
  public Map<String, Thing> things() {
    return things;
  }

  /** The people and fixed things in this exact published version. */
  public WorldPopulation population() {
    return population;
  }

  public byte[] canonicalBytes() {
    return canonicalBytes.clone();
  }

  public String digest() {
    return digest;
  }

  @Override
  public String toString() {
    return "WorldThings[" + things.size() + "]";
  }
}
