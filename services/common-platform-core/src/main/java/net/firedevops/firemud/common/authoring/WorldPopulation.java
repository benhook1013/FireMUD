package net.firedevops.firemud.common.authoring;

import static net.firedevops.firemud.common.authoring.WorldContent.invalid;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.command.RegionalWords;
import tools.jackson.databind.JsonNode;

/** Authored people, fixed objects and responses. Publishing them evaluates no player conditions. */
public final class WorldPopulation {
  private static final Pattern FACT = Pattern.compile("(player|place):[a-z0-9-]+");
  private static final Pattern REMEMBER =
      Pattern.compile("(player|place):[a-z0-9-]+(?: for [1-9][0-9]* (minutes|hours))?");
  private final Map<String, JsonNode> people = new TreeMap<>();
  private final Map<String, JsonNode> fixed = new TreeMap<>();
  private final Map<String, JsonNode> examine = new TreeMap<>();
  private final Map<String, JsonNode> defaults = new TreeMap<>();

  private WorldPopulation() {}

  WorldPopulation copy() {
    var result = new WorldPopulation();
    copyDefinitions(people, result.people);
    copyDefinitions(fixed, result.fixed);
    copyDefinitions(examine, result.examine);
    copyDefinitions(defaults, result.defaults);
    return result;
  }

  private static void copyDefinitions(Map<String, JsonNode> source, Map<String, JsonNode> target) {
    source.forEach((key, value) -> target.put(key, value.deepCopy()));
  }

  /** Only immutable strings leave this object. The full definitions stay in the published part. */
  public record Entry(String key, String room, String definition) {
    @Override
    public String toString() {
      return "Entry[" + key + "]";
    }
  }

  public List<Entry> people() {
    return entries(people);
  }

  public List<Entry> fixed() {
    return entries(fixed);
  }

  private static List<Entry> entries(Map<String, JsonNode> values) {
    return values.entrySet().stream()
        .map(entry ->
            new Entry(
                entry.getKey(), entry.getValue().get("room").asText(), entry.getValue().toString()))
        .toList();
  }

  static WorldPopulation parse(JsonNode root, Predicate<String> room, Set<String> portable) {
    var result = new WorldPopulation();
    if (root.has("things")) {
      for (var entry : WorldContent.entries(root, "things", WorldThings.MAX_THINGS)) {
        String key = entry.getKey();
        var value = entry.getValue();
        String where = "thing " + key;
        if (value.has("room")) {
          WorldContent.onlyFields(
              value, where, Set.of("room", "names", "look", "examine", "present"));
          location(value, where, room);
          names(value, where);
          if (value.has("present")) conditions(value.get("present"), where, portable);
          lines(value.get("look"), where, portable);
          lines(value.get("examine"), where, portable);
          result.fixed.put(key, value);
        } else if (value.has("examine")) {
          lines(value.get("examine"), where, portable);
          result.examine.put(key, value.get("examine"));
        }
      }
    }
    if (root.has("people")) {
      for (var entry : WorldContent.entries(root, "people", 500)) {
        var value = entry.getValue();
        String where = "person " + entry.getKey();
        WorldContent.object(value, where);
        WorldContent.onlyFields(
            value,
            where,
            Set.of(
                "name", "names", "room", "look", "examine", "talk", "topics", "asks", "accepts"));
        WorldThings.label(value.get("name"), where + ": name");
        names(value, where);
        location(value, where, room);
        for (String field : List.of("look", "examine", "talk")) {
          if (value.has(field) || !field.equals("talk"))
            lines(value.get(field), where + " " + field, portable);
        }
        dialogue(value, where, portable);
        result.people.put(entry.getKey(), value);
      }
    }
    if (root.has("defaults")) {
      var defaults = root.get("defaults");
      WorldContent.object(defaults, "defaults");
      WorldContent.onlyFields(defaults, "defaults", Set.of("unknown_topic", "unwanted_gift"));
      defaults
          .properties()
          .forEach(entry -> {
            text(entry.getValue(), "defaults");
            result.defaults.put(entry.getKey(), entry.getValue());
          });
    }
    return result;
  }

  private static void dialogue(JsonNode value, String where, Set<String> portable) {
    var topics = new HashSet<String>();
    if (value.has("topics")) {
      WorldContent.object(value.get("topics"), where + " topics");
      for (var entry : value.get("topics").properties()) {
        if (entry.getKey().isBlank()
            || entry.getKey().length() > WorldContent.MAX_NAME
            || entry.getKey().chars().anyMatch(c -> c < 32 || c > 126))
          throw invalid(where + ": invalid topic");
        var topic = entry.getValue();
        WorldContent.object(topic, where);
        WorldContent.onlyFields(topic, where, Set.of("names", "lines"));
        for (var name : list(topic.get("names"), where)) {
          if (!topics.add(WorldThings.label(name, where).toLowerCase(java.util.Locale.ROOT)))
            throw invalid(where + ": repeated topic name");
        }
        lines(topic.get("lines"), where, portable);
      }
    }
    if (value.has("asks")) {
      if (!value.get("asks").isArray()) throw invalid(where + ": asks must be a list");
      for (var ask : value.get("asks")) {
        if (!topics.contains(WorldThings.label(ask, where).toLowerCase(java.util.Locale.ROOT)))
          throw invalid(where + ": suggested topic is missing");
      }
    }
    if (value.has("accepts")) {
      WorldContent.object(value.get("accepts"), where + " accepts");
      for (var entry : value.get("accepts").properties()) {
        if (!portable.contains(entry.getKey()))
          throw invalid(where + ": accepts an unknown or fixed thing");
        lines(entry.getValue(), where, portable);
      }
    }
  }

  private static void location(JsonNode node, String where, Predicate<String> room) {
    if (!node.has("room") || !node.get("room").isTextual() || !room.test(node.get("room").asText()))
      throw invalid(where + ": starts in an unknown room");
  }

  private static JsonNode list(JsonNode node, String where) {
    if (node == null || !node.isArray() || node.isEmpty())
      throw invalid(where + ": expected a nonempty list");
    return node;
  }

  private static void names(JsonNode value, String where) {
    var names = list(value.get("names"), where);
    if (names.size() > 20) throw invalid(where + ": too many names");
    boolean searchable = false;
    for (var word : names) {
      searchable |= !RegionalWords.words(WorldThings.label(word, where + " names")).isEmpty();
    }
    if (!searchable) throw invalid(where + ": names must supply a searchable word");
  }

  private static void conditions(JsonNode conditions, String where, Set<String> portable) {
    if (!conditions.isArray()) throw invalid(where + ": conditions must be a list");
    for (var value : conditions) {
      String condition = WorldThings.label(value, where);
      if (!FACT.matcher(condition).matches()
          && !(condition.startsWith("has:") && portable.contains(condition.substring(4))))
        throw invalid(where + ": invalid condition");
    }
  }

  private static void lines(JsonNode lines, String where, Set<String> portable) {
    for (var line : list(lines, where)) {
      WorldContent.object(line, where);
      WorldContent.onlyFields(
          line, where, Set.of("when", "say", "give", "remember", "keep", "room"));
      text(line.get("say"), where);
      if (line.has("room")) text(line.get("room"), where);
      if (line.has("when")) conditions(line.get("when"), where, portable);
      if (line.has("keep") && !line.get("keep").isBoolean())
        throw invalid(where + ": keep must be boolean");
      if (line.has("remember")) {
        for (var fact : list(line.get("remember"), where)) {
          if (!REMEMBER.matcher(WorldThings.label(fact, where)).matches())
            throw invalid(where + ": invalid fact");
        }
      }
      if (line.has("give")) {
        WorldContent.object(line.get("give"), where);
        for (var gift : line.get("give").properties()) {
          if (!portable.contains(gift.getKey()))
            throw invalid(where + ": gives an unknown or fixed thing");
          WorldThings.number(gift.getValue(), where, 1_000_000);
        }
      }
    }
    var last = lines.get(lines.size() - 1);
    if (last.has("when") && !last.get("when").isEmpty())
      throw invalid(where + ": final line must be unconditional");
  }

  private static void text(JsonNode value, String where) {
    WorldContent.text(value, where + " text", WorldContent.MAX_TEXT, true);
  }

  void includeIn(Map<String, Object> content, Map<String, Object> things) {
    things.putAll(fixed);
    if (!things.isEmpty()) content.put("things", things);
    if (!people.isEmpty()) content.put("people", people);
    if (!defaults.isEmpty()) content.put("defaults", defaults);
  }

  public boolean hasPortableExamine() {
    return !examine.isEmpty();
  }

  public String portableExamine(String key) {
    var lines = examine.get(key);
    if (lines != null) {
      for (var line : lines) {
        if (!line.has("when") || line.get("when").isEmpty()) return line.get("say").asText();
      }
    }
    return "";
  }

  void includeExamine(String key, Map<String, Object> thing) {
    if (examine.containsKey(key)) thing.put("examine", examine.get(key));
  }
}
