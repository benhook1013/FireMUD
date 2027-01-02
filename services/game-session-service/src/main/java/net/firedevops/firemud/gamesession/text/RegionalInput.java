package net.firedevops.firemud.gamesession.text;

import static net.firedevops.firemud.common.command.RegionalWords.commandName;
import static net.firedevops.firemud.common.command.RegionalWords.singleLine;
import static net.firedevops.firemud.common.command.RegionalWords.words;

import java.util.List;
import net.firedevops.firemud.common.command.RegionalWords;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;

/** Keep an omitted quantity distinct from one. Only the item facts tell us what is plural. */
final class RegionalInput {
  private RegionalInput() {}

  static PlayerAction parse(TextCommand command) {
    var args = command.args();
    return switch (command.type()) {
      case SAY -> speech(Kind.KIND_SAY, args);
      case WHISPER -> speech(Kind.KIND_WHISPER, args);
      case TELL -> speech(Kind.KIND_TELL, args);
      case EXAMINE -> {
        String name = String.join(" ", args);
        if (name.length() > 128 || words(name).isEmpty() || !name.equals(singleLine(name)))
          throw new IllegalArgumentException("Usage: EXAMINE <name>");
        yield PlayerAction.newBuilder().setKind(Kind.KIND_EXAMINE).setItem(name).build();
      }
      case GET -> item(Kind.KIND_GET, args);
      case DROP -> item(Kind.KIND_DROP, args);
      case PUT -> item(Kind.KIND_PUT, args);
      case TAKE -> item(Kind.KIND_TAKE, args);
      case WEAR -> item(Kind.KIND_WEAR, args);
      case REMOVE -> item(Kind.KIND_REMOVE, args);
      default -> throw invalid("ITEM_UNAVAILABLE");
    };
  }

  private static PlayerAction speech(Kind kind, List<String> args) {
    var action = PlayerAction.newBuilder().setKind(kind);
    int start = kind == Kind.KIND_SAY ? 0 : 1;
    if (args.size() <= start) throw invalid(commandName(kind) + "_WHAT");
    if (start == 1) {
      String target = singleLine(args.getFirst());
      if (target.isEmpty() || !target.equals(args.getFirst()))
        throw invalid(commandName(kind) + "_WHAT");
      action.setTarget(target);
    }
    String text = RegionalWords.speech(String.join(" ", args.subList(start, args.size())));
    if (text.isBlank()) throw invalid(commandName(kind) + "_WHAT");
    if (text.codePointCount(0, text.length()) > 512) throw invalid("TOO_LONG");
    return action.setText(text).build();
  }

  private static PlayerAction item(Kind kind, List<String> args) {
    var tokens = words(String.join(" ", args));
    var action = PlayerAction.newBuilder();
    int end = tokens.size();
    if (kind == Kind.KIND_TAKE || kind == Kind.KIND_PUT) {
      int index = containerSeparator(tokens, kind, 0);
      int itemStart = !tokens.isEmpty() && tokens.getFirst().matches("[+-]?\\d+") ? 1 : 0;
      // A separator at the first item word can itself be the item's name.
      if (index == itemStart) {
        int later = containerSeparator(tokens, kind, index + 1);
        if (later >= 0 && later + 1 < end) index = later;
      }
      if (index < 0 && kind == Kind.KIND_TAKE) {
        kind = Kind.KIND_GET;
      } else {
        if (index < 0 || index + 1 == end) throw invalid("MISSING_HERE");
        action.setContainer(String.join(" ", tokens.subList(index + 1, end)));
        end = index;
      }
    }
    int start = 0;
    if (end > 0 && tokens.getFirst().matches("[+-]?\\d+")) {
      try {
        int quantity = Integer.parseInt(tokens.getFirst());
        if (quantity < 1 || ((kind == Kind.KIND_WEAR || kind == Kind.KIND_REMOVE) && quantity != 1))
          throw invalid("NOT_ENOUGH");
        action.setQuantity(quantity);
        start++;
      } catch (NumberFormatException overflow) {
        throw invalid("NOT_ENOUGH");
      }
    }
    if (start >= end)
      throw invalid(
          switch (kind) {
            case KIND_GET -> "MISSING_HERE";
            case KIND_REMOVE -> "NOT_WORN";
            case KIND_TAKE -> "NOT_INSIDE";
            default -> "NOT_CARRIED";
          });
    return action.setKind(kind).setItem(String.join(" ", tokens.subList(start, end))).build();
  }

  private static int containerSeparator(List<String> tokens, Kind kind, int start) {
    for (int index = start; index < tokens.size(); index++) {
      String token = tokens.get(index);
      boolean matches =
          kind == Kind.KIND_TAKE
              ? token.equals("from")
              : token.equals("in") || token.equals("into");
      if (matches) return index;
    }
    return -1;
  }

  private static IllegalArgumentException invalid(String reason) {
    return new IllegalArgumentException(RegionalText.refusal(reason, List.of()));
  }
}
