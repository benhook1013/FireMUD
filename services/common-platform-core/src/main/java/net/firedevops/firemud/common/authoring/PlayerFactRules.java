package net.firedevops.firemud.common.authoring;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** Evaluation of the immutable authored conditions for one viewer. */
public final class PlayerFactRules {
  private static final Pattern REMEMBER =
      Pattern.compile("player:([a-z0-9-]+)(?: for ([1-9][0-9]*) (minutes|hours))?");

  public record Remember(String key, Duration lifetime) {}

  private PlayerFactRules() {}

  public static Predicate<String> visible(Set<String> facts, Predicate<String> holding) {
    return condition -> {
      if (condition.startsWith("player:")) return facts.contains(condition.substring(7));
      if (condition.startsWith("has:")) return holding.test(condition.substring(4));
      return false;
    };
  }

  public static boolean applies(JsonNode conditions, Predicate<String> visible) {
    if (conditions == null) return true;
    for (var condition : conditions) {
      if (!visible.test(condition.asText())) return false;
    }
    return true;
  }

  public static JsonNode firstLine(JsonNode lines, Predicate<String> visible) {
    if (lines == null) return null;
    for (var line : lines) {
      if (applies(line.get("when"), visible)) return line;
    }
    return null;
  }

  /** EXAMINE can set only the player facts listed on its selected published line. */
  public static List<Remember> remembered(JsonNode line) {
    if (line == null || !line.has("remember")) return List.of();
    var result = new ArrayList<Remember>();
    for (var value : line.get("remember")) {
      String source = value.asText();
      if (!source.startsWith("player:")) continue;
      result.add(remember(source));
    }
    return List.copyOf(result);
  }

  static Remember remember(String source) {
    var match = REMEMBER.matcher(source);
    if (!match.matches() || match.group(1).length() > 64)
      throw WorldContent.invalid("Invalid player fact");
    if (match.group(2) == null) return new Remember(match.group(1), Duration.ZERO);
    try {
      int amount = Integer.parseInt(match.group(2));
      Duration lifetime =
          "hours".equals(match.group(3)) ? Duration.ofHours(amount) : Duration.ofMinutes(amount);
      return new Remember(match.group(1), lifetime);
    } catch (NumberFormatException invalid) {
      throw WorldContent.invalid("Invalid player fact lifetime");
    }
  }
}
