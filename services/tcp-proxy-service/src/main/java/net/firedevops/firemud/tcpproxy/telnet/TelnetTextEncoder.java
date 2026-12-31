package net.firedevops.firemud.tcpproxy.telnet;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.string.StringEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.List;
import java.util.Map;

/**
 * Writes text as Latin-1, which Telnet clients are sent, and what Latin-1 lacks in the nearest
 * readable form. Writers can use any character; the browser shows it unchanged.
 */
final class TelnetTextEncoder extends StringEncoder {
  private static final Map<Integer, String> PLAIN =
      Map.ofEntries(
          Map.entry(0x2018, "'"),
          Map.entry(0x2019, "'"),
          Map.entry(0x201A, "'"),
          Map.entry(0x201C, "\""),
          Map.entry(0x201D, "\""),
          Map.entry(0x201E, "\""),
          Map.entry(0x2010, "-"),
          Map.entry(0x2011, "-"),
          Map.entry(0x2012, "-"),
          Map.entry(0x2013, "-"),
          Map.entry(0x2014, "-"),
          Map.entry(0x2015, "-"),
          Map.entry(0x2212, "-"),
          Map.entry(0x2022, "*"),
          Map.entry(0x0110, "D"),
          Map.entry(0x0111, "d"),
          Map.entry(0x0131, "i"),
          Map.entry(0x0141, "L"),
          Map.entry(0x0142, "l"),
          Map.entry(0x0152, "OE"),
          Map.entry(0x0153, "oe"));

  TelnetTextEncoder() {
    super(StandardCharsets.ISO_8859_1);
  }

  @Override
  protected void encode(ChannelHandlerContext ctx, CharSequence text, List<Object> out)
      throws Exception {
    super.encode(ctx, readable(text), out);
  }

  /** The walking proof expects this same form: {@code telnet_text} in first_walk_content.py. */
  static String readable(CharSequence text) {
    if (text.chars().allMatch(TelnetTextEncoder::sendable)) return text.toString();
    var shown = new StringBuilder(text.length());
    Normalizer.normalize(text, Normalizer.Form.NFC)
        .codePoints()
        .forEach(character -> {
          if (sendable(character)) shown.appendCodePoint(character);
          else shown.append(PLAIN.getOrDefault(character, withoutAccents(character)));
        });
    return shown.toString();
  }

  /** The last Latin-1 character is Telnet's own command byte, so it never goes out as text. */
  private static boolean sendable(int character) {
    return character < 0xFF;
  }

  private static String withoutAccents(int character) {
    var letters = new StringBuilder();
    Normalizer.normalize(Character.toString(character), Normalizer.Form.NFKD)
        .codePoints()
        .filter(part -> !invisible(part))
        .forEach(letters::appendCodePoint);
    return letters.chars().allMatch(TelnetTextEncoder::sendable) ? letters.toString() : "?";
  }

  private static boolean invisible(int character) {
    return switch (Character.getType(character)) {
      case Character.NON_SPACING_MARK,
          Character.COMBINING_SPACING_MARK,
          Character.ENCLOSING_MARK,
          Character.FORMAT ->
          true;
      default -> false;
    };
  }
}
