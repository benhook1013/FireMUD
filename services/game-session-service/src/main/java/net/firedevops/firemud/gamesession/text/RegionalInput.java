package net.firedevops.firemud.gamesession.text;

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
      case SAY, WHISPER, TELL -> speech(Kind.valueOf(command.type().name()), args);
      case GET, DROP, PUT, TAKE, WEAR, REMOVE ->
          item(Kind.valueOf(command.type().name()), words(String.join(" ", args)));
      default -> throw invalid("ITEM_UNAVAILABLE");
    };
  }

  private static PlayerAction speech(Kind kind, List<String> args) {
    var action = PlayerAction.newBuilder().setKind(kind);
    int start = kind == Kind.SAY ? 0 : 1;
    if (args.size() <= start) throw invalid(kind.name() + "_WHAT");
    if (start == 1) {
      String target = singleLine(args.getFirst());
      if (target.isEmpty() || !target.equals(args.getFirst())) throw invalid(kind.name() + "_WHAT");
      action.setTarget(target);
    }
    String text = RegionalWords.speech(String.join(" ", args.subList(start, args.size())));
    if (text.isBlank()) throw invalid(kind.name() + "_WHAT");
    if (text.codePointCount(0, text.length()) > 512) throw invalid("TOO_LONG");
    return action.setText(text).build();
  }

  private static PlayerAction item(Kind kind, List<String> tokens) {
    var action = PlayerAction.newBuilder();
    int end = tokens.size();
    if (kind == Kind.TAKE || kind == Kind.PUT) {
      int index = tokens.indexOf(kind == Kind.TAKE ? "from" : "in");
      if (index < 0 && kind == Kind.PUT) index = tokens.indexOf("into");
      if (index < 0 && kind == Kind.TAKE) {
        kind = Kind.GET;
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
        if (quantity < 1 || ((kind == Kind.WEAR || kind == Kind.REMOVE) && quantity != 1))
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
            case GET -> "MISSING_HERE";
            case REMOVE -> "NOT_WORN";
            case TAKE -> "NOT_INSIDE";
            default -> "NOT_CARRIED";
          });
    return action.setKind(kind).setItem(String.join(" ", tokens.subList(start, end))).build();
  }

  private static IllegalArgumentException invalid(String reason) {
    return new IllegalArgumentException(RegionalText.refusal(reason, List.of()));
  }
}
