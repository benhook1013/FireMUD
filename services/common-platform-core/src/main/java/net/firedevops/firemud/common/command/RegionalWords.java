package net.firedevops.firemud.common.command;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;

/** Shared vocabulary for regional room descriptions, item matching and player notices. */
public final class RegionalWords {
  private static final Pattern UNSAFE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Zl}\\p{Zp}]");
  private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}'_-]*");
  private static final Pattern SPACES = Pattern.compile("\\s+");
  private static final Set<String> ARTICLES = Set.of("a", "an", "the", "my");

  private RegionalWords() {}

  public static String singleLine(String value) {
    return UNSAFE.matcher(value).replaceAll(" ").strip();
  }

  public static String playerName(String value) {
    return NAME.matcher(value).matches() ? value : "Someone";
  }

  public static List<String> words(String text) {
    return SPACES
        .splitAsStream(singleLine(text).toLowerCase(Locale.ROOT))
        .filter(word -> !word.isEmpty() && !ARTICLES.contains(word))
        .toList();
  }

  public static String item(String name, String plural, int quantity) {
    return quantity > 1 ? quantity + " " + singleLine(plural) : singleLine(name);
  }

  public static String join(List<String> values, String conjunction) {
    if (values.size() < 2) return String.join("", values);
    return String.join(", ", values.subList(0, values.size() - 1))
        + " "
        + conjunction
        + " "
        + values.getLast();
  }

  /**
   * A batch-local cache. Entity reads only the children of a uniquely named container. Game Logic
   * repeats this selection before deciding the action.
   */
  public static final class ItemNames {
    private final Map<ItemKind, Set<String>> vocabulary = new HashMap<>();

    public TreeMap<String, ItemFact> matches(
        List<ItemFact> facts, String reference, Predicate<ItemFact> accessible) {
      var query = words(reference);
      var matches = new TreeMap<String, ItemFact>();
      for (var item : facts) {
        if (!accessible.test(item) || query.isEmpty()) continue;
        var type = item.getKind();
        if (!vocabulary.computeIfAbsent(type, ItemNames::vocabulary).containsAll(query)) continue;
        // Canonical UUIDv7 in lexical order, with a deterministic tie break in the same
        // millisecond.
        matches.merge(
            type.getKindId(), item, (a, b) -> a.getItemId().compareTo(b.getItemId()) < 0 ? a : b);
      }
      return matches;
    }

    private static Set<String> vocabulary(ItemKind kind) {
      var result = new HashSet<>(words(kind.getName()));
      result.addAll(words(kind.getPlural()));
      result.addAll(words(String.join(" ", kind.getWordsList())));
      return result;
    }
  }
}
