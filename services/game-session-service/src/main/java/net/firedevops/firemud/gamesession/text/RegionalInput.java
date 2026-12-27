package net.firedevops.firemud.gamesession.text;

import static net.firedevops.firemud.common.command.RegionalWords.commandName;
import static net.firedevops.firemud.common.command.RegionalWords.singleLine;

import java.util.List;
import net.firedevops.firemud.common.command.RegionalWords;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;

/** Parse speech consistently for both player connections. */
final class RegionalInput {
  private RegionalInput() {}

  static PlayerAction parse(TextCommand command) {
    var args = command.args();
    return switch (command.type()) {
      case SAY -> speech(Kind.KIND_SAY, args);
      case WHISPER -> speech(Kind.KIND_WHISPER, args);
      case TELL -> speech(Kind.KIND_TELL, args);
      default -> throw new IllegalArgumentException(RegionalText.UNAVAILABLE);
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

  private static IllegalArgumentException invalid(String reason) {
    return new IllegalArgumentException(RegionalText.refusal(reason));
  }
}
