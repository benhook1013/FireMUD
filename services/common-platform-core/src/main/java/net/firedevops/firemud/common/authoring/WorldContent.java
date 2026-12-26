package net.firedevops.firemud.common.authoring;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * One world as its writers author it: zones, rooms, the ways between them, the starting room and
 * the HELP topics. A key names the same place in every version of a game and is never reused.
 *
 * <p>The text may be private, so a refusal names an entry's key and the broken rule and never
 * repeats a name, a description or any other text.
 */
public final class WorldContent {
  public static final int MAX_FILE_BYTES = 1024 * 1024;

  /**
   * How much one world may hold, so that its evidence fits every step from publishing to a player's
   * PLAY. The launch walk test plays a world of this size; a larger one fails there. The text
   * counts as it grows inside two other JSON documents, where a quotation mark takes eight bytes
   * and a line break five. Each zone, room and exit adds the evidence that its owners keep about
   * it.
   */
  static final int MAX_SIZE = 400 * 1024;

  private static final int PLACE_SIZE = 500;

  private static final int MAX_ROOMS = MAX_SIZE / PLACE_SIZE;
  static final int MAX_ZONES = 10;
  static final int MAX_TOPICS = 50;
  static final int MAX_NAME = 100;
  static final int MAX_TEXT = 4000;

  /** Everything HELP already answers for itself; a topic must not hide a command. */
  public static final Set<String> COMMAND_WORDS =
      Set.of(
          "worlds",
          "realms",
          "join",
          "chars",
          "login",
          "logon",
          "logout",
          "logoff",
          "quit",
          "play",
          "help",
          "afk",
          "brb",
          "block",
          "guard",
          "who",
          "status",
          "stat",
          "friends",
          "inventory",
          "inv",
          "i",
          "equipment",
          "equip",
          "eq",
          "container",
          "cont",
          "get",
          "drop",
          "put",
          "take",
          "wear",
          "remove",
          "look",
          "l",
          "quicklook",
          "qlook",
          "say",
          "whisper",
          "tell",
          "history",
          "authored",
          "move",
          "go",
          "north",
          "south",
          "east",
          "west",
          "up",
          "down",
          "n",
          "s",
          "e",
          "w",
          "u",
          "d");

  private static final Pattern KEY = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
  private static final int MAX_KEY = 64;
  private static final ObjectMapper JSON = new ObjectMapper();

  /** The directions MOVE understands, each with the one that leads back. */
  public enum Direction {
    NORTH,
    SOUTH,
    EAST,
    WEST,
    UP,
    DOWN;

    public String word() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }

    Direction back() {
      return switch (this) {
        case NORTH -> SOUTH;
        case SOUTH -> NORTH;
        case EAST -> WEST;
        case WEST -> EAST;
        case UP -> DOWN;
        case DOWN -> UP;
      };
    }

    private static Optional<Direction> of(String word) {
      return java.util.Arrays.stream(values()).filter(value -> value.word().equals(word)).findAny();
    }
  }

  /** Safe to show whoever supplied the content: it holds keys and rules, never the text. */
  public static final class InvalidWorldContentException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private InvalidWorldContentException(String rule) {
      super(rule);
    }
  }

  public record Room(String zone, String name, String description, Map<Direction, String> exits) {
    public Room {
      exits = java.util.Collections.unmodifiableMap(new TreeMap<>(exits));
    }
  }

  public record Topic(String title, List<String> aliases, String body) {
    public Topic {
      aliases = List.copyOf(aliases);
    }
  }

  private final String start;
  private final Map<String, String> zones;
  private final Map<String, Room> rooms;
  private final Map<String, Topic> topics;
  private final String canonicalJson;

  private WorldContent(
      String start, Map<String, String> zones, Map<String, Room> rooms, Map<String, Topic> topics) {
    this.start = start;
    this.zones = java.util.Collections.unmodifiableMap(zones);
    this.rooms = java.util.Collections.unmodifiableMap(rooms);
    this.topics = java.util.Collections.unmodifiableMap(topics);
    canonicalJson = canonical();
    if (size() > MAX_SIZE) {
      throw invalid(
          "the world is too large to publish: its size is " + size() + ", at most " + MAX_SIZE);
    }
  }

  private int size() {
    int places = zones.size() + rooms.size();
    for (var room : rooms.values()) places += room.exits().size();
    return places * PLACE_SIZE
        + JSON.writeValueAsString(JSON.writeValueAsString(canonicalJson))
            .getBytes(StandardCharsets.UTF_8)
            .length;
  }

  /** Reads one built content file, or this class's own canonical document. */
  public static WorldContent parse(byte[] utf8) {
    if (utf8 == null || utf8.length > MAX_FILE_BYTES) {
      throw invalid("the file is larger than " + MAX_FILE_BYTES + " bytes");
    }
    try {
      return parse(
          StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(utf8)).toString());
    } catch (CharacterCodingException malformed) {
      throw invalid("the file is not UTF-8 text");
    }
  }

  public static WorldContent parse(String json) {
    final JsonNode root;
    try {
      root = JSON.readTree(Rfc8785CanonicalJson.canonicalizeStrictUtf8(json));
    } catch (IOException | RuntimeException malformed) {
      // The parser's own message quotes the text around the fault.
      throw invalid("the file is not JSON with unique names");
    }
    object(root, "the file");
    onlyFields(
        root,
        "the file",
        Set.of("step", "start", "zones", "rooms", "topics", "things", "people", "defaults"));
    for (var later : List.of("things", "people", "defaults")) {
      if (root.has(later) && !(root.get(later).isObject() && root.get(later).isEmpty())) {
        throw invalid(later + ": not supported yet, so it must be empty");
      }
    }
    var zones = new TreeMap<String, String>();
    for (var entry : entries(root, "zones", MAX_ZONES)) {
      zones.put(entry.getKey(), name(entry.getValue(), "zone " + entry.getKey()));
    }
    var rooms = new TreeMap<String, Room>();
    for (var entry : entries(root, "rooms", MAX_ROOMS)) {
      rooms.put(entry.getKey(), room(entry.getValue(), "room " + entry.getKey(), zones.keySet()));
    }
    if (rooms.isEmpty()) throw invalid("rooms: at least one room is required");
    var start = root.get("start");
    if (start == null || !start.isTextual() || !rooms.containsKey(start.asText())) {
      throw invalid("start: must be the key of a room");
    }
    requireConnected(start.asText(), rooms);
    return new WorldContent(start.asText(), zones, rooms, topics(root));
  }

  public String start() {
    return start;
  }

  /** Every zone's name by key, in key order. */
  public Map<String, String> zones() {
    return zones;
  }

  /** Every room by key, in key order. */
  public Map<String, Room> rooms() {
    return rooms;
  }

  /** Every HELP topic by key, in key order. */
  public Map<String, Topic> topics() {
    return topics;
  }

  /** The one encoding of this content. It leaves out what the engine does not use yet. */
  public String canonicalJson() {
    return canonicalJson;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof WorldContent content && canonicalJson.equals(content.canonicalJson);
  }

  @Override
  public int hashCode() {
    return canonicalJson.hashCode();
  }

  /** Never the text. */
  @Override
  public String toString() {
    return "WorldContent[rooms=" + rooms.size() + ", topics=" + topics.size() + "]";
  }

  private String canonical() {
    var roomObjects = new TreeMap<String, Object>();
    rooms.forEach((key, room) -> {
      var exits = new TreeMap<String, String>();
      room.exits().forEach((direction, target) -> exits.put(direction.word(), target));
      roomObjects.put(
          key,
          Map.of(
              "zone", room.zone(),
              "name", room.name(),
              "description", room.description(),
              "exits", exits));
    });
    var topicObjects = new TreeMap<String, Object>();
    topics.forEach((key, topic) ->
        topicObjects.put(
            key, Map.of("title", topic.title(), "aliases", topic.aliases(), "body", topic.body())));
    try {
      return new String(
          Rfc8785CanonicalJson.canonicalizeStrictUtf8(
              JSON.writeValueAsString(
                  Map.of(
                      "start",
                      start,
                      "zones",
                      zones,
                      "rooms",
                      roomObjects,
                      "topics",
                      topicObjects))),
          StandardCharsets.UTF_8);
    } catch (IOException impossible) {
      throw new IllegalStateException("Checked world content is not canonical JSON", impossible);
    }
  }

  private static Room room(JsonNode node, String where, Set<String> zones) {
    object(node, where);
    onlyFields(node, where, Set.of("zone", "name", "description", "exits", "features"));
    var zone = node.get("zone");
    if (zone == null || !zone.isTextual() || !zones.contains(zone.asText())) {
      throw invalid(where + ": zone must be the key of a zone");
    }
    if (node.has("features") && !node.get("features").isArray()) {
      throw invalid(where + ": features must be a list");
    }
    var exits = new TreeMap<Direction, String>();
    object(node.get("exits"), where + " exits");
    for (var exit : node.get("exits").properties()) {
      var direction =
          Direction.of(exit.getKey())
              .orElseThrow(
                  () -> invalid(where + ": exits use north, south, east, west, up and down"));
      if (!exit.getValue().isTextual()) {
        throw invalid(where + ": exit " + direction.word() + " must be the key of a room");
      }
      exits.put(direction, exit.getValue().asText());
    }
    return new Room(
        zone.asText(),
        name(node.get("name"), where),
        text(node.get("description"), where + ": description", MAX_TEXT, true),
        exits);
  }

  private static void requireConnected(String start, Map<String, Room> rooms) {
    for (var entry : rooms.entrySet()) {
      for (var exit : entry.getValue().exits().entrySet()) {
        String where = "room " + entry.getKey() + ": exit " + exit.getKey().word();
        var target = rooms.get(exit.getValue());
        if (target == null) throw invalid(where + " leads to no room");
        if (!entry.getKey().equals(target.exits().get(exit.getKey().back()))) {
          throw invalid(where + " does not lead back");
        }
      }
    }
    var reached = new HashSet<>(Set.of(start));
    var next = new ArrayDeque<>(reached);
    while (!next.isEmpty()) {
      for (var target : rooms.get(next.remove()).exits().values()) {
        if (reached.add(target)) next.add(target);
      }
    }
    for (var key : rooms.keySet()) {
      if (!reached.contains(key))
        throw invalid("room " + key + ": cannot be reached from the start");
    }
  }

  private static Map<String, Topic> topics(JsonNode root) {
    var topics = new TreeMap<String, Topic>();
    var words = new HashSet<String>();
    for (var entry : entries(root, "topics", MAX_TOPICS)) {
      String where = "topic " + entry.getKey();
      var node = entry.getValue();
      object(node, where);
      onlyFields(node, where, Set.of("title", "aliases", "body"));
      word(entry.getKey(), where, words);
      var aliases = new ArrayList<String>();
      var list = node.get("aliases");
      if (list == null || !list.isArray()) throw invalid(where + ": aliases must be a list");
      for (var alias : list) {
        if (!alias.isTextual() || !isKey(alias.asText())) {
          throw invalid(where + ": an alias is not a lower-case word");
        }
        word(alias.asText(), where, words);
        aliases.add(alias.asText());
      }
      topics.put(
          entry.getKey(),
          new Topic(
              text(node.get("title"), where + ": title", MAX_NAME, false),
              aliases,
              text(node.get("body"), where + ": body", MAX_TEXT, true)));
    }
    return topics;
  }

  private static void word(String word, String where, Set<String> words) {
    if (COMMAND_WORDS.contains(word)) throw invalid(where + ": " + word + " is a command");
    if (!words.add(word)) throw invalid(where + ": " + word + " names two topics");
  }

  private static List<Map.Entry<String, JsonNode>> entries(JsonNode root, String part, int most) {
    object(root.get(part), part);
    var entries = List.copyOf(root.get(part).properties());
    if (entries.size() > most) throw invalid(part + ": more than " + most + " entries");
    for (var entry : entries) {
      if (!isKey(entry.getKey())) {
        throw invalid(part + ": keys use lower-case letters, digits and single hyphens");
      }
    }
    return entries;
  }

  private static boolean isKey(String key) {
    return key.length() <= MAX_KEY && KEY.matcher(key).matches();
  }

  private static String name(JsonNode node, String where) {
    return text(node, where + ": name", MAX_NAME, false);
  }

  /** Control characters could drive a player's terminal, so only plain line breaks may appear. */
  private static String text(JsonNode node, String where, int most, boolean lines) {
    if (node == null || !node.isTextual() || node.asText().isBlank()) {
      throw invalid(where + " is missing");
    }
    String text = node.asText();
    if (text.codePointCount(0, text.length()) > most) {
      throw invalid(where + " is longer than " + most + " characters");
    }
    if (text.codePoints()
        .anyMatch(point ->
            !(lines && point == '\n')
                && (Character.isISOControl(point)
                    || Character.getType(point) == Character.FORMAT
                    || Character.getType(point) == Character.LINE_SEPARATOR
                    || Character.getType(point) == Character.PARAGRAPH_SEPARATOR))) {
      throw invalid(where + " holds a control character");
    }
    return text;
  }

  private static void object(JsonNode node, String where) {
    if (node == null || !node.isObject()) throw invalid(where + ": must be an object");
  }

  /** An unknown name could itself be game text, so it is not repeated. */
  private static void onlyFields(JsonNode node, String where, Set<String> known) {
    for (var field : node.properties()) {
      if (!known.contains(field.getKey())) throw invalid(where + ": holds an unknown field");
    }
  }

  private static InvalidWorldContentException invalid(String rule) {
    return new InvalidWorldContentException(rule);
  }
}
