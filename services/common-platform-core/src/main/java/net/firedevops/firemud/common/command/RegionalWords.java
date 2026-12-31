package net.firedevops.firemud.common.command;

import java.util.List;
import java.util.regex.Pattern;
import net.firedevops.firemud.gamesession.v1.PlayerAction;

/** Shared vocabulary for regional room descriptions and player notices. */
public final class RegionalWords {
  private static final Pattern UNSAFE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Zl}\\p{Zp}]");
  // Blank letters look like spaces but are not in the space category.
  private static final Pattern GAPS =
      Pattern.compile("[\\s\\p{Z}\\u115F\\u1160\\u2800\\u3164\\uFFA0]+");
  private static final Pattern QUOTES =
      Pattern.compile("[\"\\u201C-\\u201F\\u2033\\u2036\\u00AB\\u00BB\\uFF02]");
  private static final Pattern MARKS = Pattern.compile("(\\p{M}{4})\\p{M}+");
  private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}'_-]*");

  private RegionalWords() {}

  /** Player text, plan presentations and the action history share these command names. */
  public static String commandName(PlayerAction.Kind kind) {
    return switch (kind) {
      case KIND_SAY -> "SAY";
      case KIND_WHISPER -> "WHISPER";
      case KIND_TELL -> "TELL";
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
}
