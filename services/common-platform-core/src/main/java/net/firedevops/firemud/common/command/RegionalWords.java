package net.firedevops.firemud.common.command;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BinaryOperator;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.gamesession.v1.PlayerAction;

/** Shared vocabulary for regional room descriptions, item matching and player notices. */
public final class RegionalWords {
  private static final Pattern UNSAFE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Zl}\\p{Zp}]");
  // Blank letters look like spaces but are not in the space category.
  private static final Pattern GAPS =
      Pattern.compile("[\\s\\p{Z}\\u115F\\u1160\\u2800\\u3164\\uFFA0]+");
  private static final Pattern QUOTES =
      Pattern.compile("[\"\\u201C-\\u201F\\u2033\\u2036\\u00AB\\u00BB\\uFF02]");
  private static final Pattern MARKS = Pattern.compile("(\\p{M}{4})\\p{M}+");
  private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}'_-]*");
  private static final Pattern SPACES = Pattern.compile("\\s+");
  private static final Set<String> ARTICLES = Set.of("a", "an", "the", "my");

  private RegionalWords() {}

  /** Player text, plan presentations and the action history share these command names. */
  public static String commandName(PlayerAction.Kind kind) {
    return switch (kind) {
      case KIND_SAY -> "SAY";
      case KIND_WHISPER -> "WHISPER";
      case KIND_TELL -> "TELL";
      case KIND_GET -> "GET";
      case KIND_DROP -> "DROP";
      case KIND_PUT -> "PUT";
      case KIND_TAKE -> "TAKE";
      case KIND_WEAR -> "WEAR";
      case KIND_REMOVE -> "REMOVE";
      case KIND_CREATE -> "CREATE";
      case KIND_EXAMINE -> "EXAMINE";
      case KIND_UNSPECIFIED -> "UNSPECIFIED";
      case UNRECOGNIZED -> "UNRECOGNIZED";
    };
  }

  public static String singleLine(String value) {
    return UNSAFE.matcher(value).replaceAll(" ").strip();
  }

  /** Speech can't leave its line or its quotes, or be padded into a line of its own. */
  public static String speech(String value) {
    String text = GAPS.matcher(UNSAFE.matcher(value).replaceAll(" ")).replaceAll(" ").strip();
    return MARKS.matcher(QUOTES.matcher(text).replaceAll("'")).replaceAll("$1");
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

  /**
   * The rule that keeps character names apart: equal once each letter is in lower case. It must
   * match PostgreSQL's {@code lower()} in the name lookup and in Entity's unique index.
   */
  public static boolean sameName(String name, String typed) {
    return java.util.Arrays.equals(
        name.codePoints().map(Character::toLowerCase).toArray(),
        typed.codePoints().map(Character::toLowerCase).toArray());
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
   * repeats this selection before deciding the action. A whole name beats a part of a longer one,
   * and something in the hand beats something worn.
   */
  public static final class ItemNames {
    private static final Comparator<ItemFact> PREFERRED =
        Comparator.comparing((ItemFact item) -> !item.getWornWhere().isEmpty())
            .thenComparing(ItemFact::getItemId);
    private final Map<ItemKind, Set<String>> vocabulary = new HashMap<>();

    public TreeMap<String, ItemFact> matches(
        List<ItemFact> facts, String reference, Predicate<ItemFact> accessible) {
      var query = words(reference);
      var matches = new TreeMap<String, ItemFact>();
      var exact = new TreeMap<String, ItemFact>();
      for (var item : facts) {
        if (!accessible.test(item) || query.isEmpty()) continue;
        var type = item.getKind();
        if (!vocabulary.computeIfAbsent(type, ItemNames::vocabulary).containsAll(query)) continue;
        // Canonical UUIDv7 in lexical order, with a deterministic tie break in the same
        // millisecond.
        matches.merge(type.getKindId(), item, BinaryOperator.minBy(PREFERRED));
        if (query.equals(words(type.getName())) || query.equals(words(type.getPlural())))
          exact.put(type.getKindId(), matches.get(type.getKindId()));
      }
      return exact.isEmpty() ? matches : exact;
    }

    private static Set<String> vocabulary(ItemKind kind) {
      var result = new HashSet<>(words(kind.getName()));
      result.addAll(words(kind.getPlural()));
      result.addAll(words(String.join(" ", kind.getWordsList())));
      return result;
    }
  }
}
