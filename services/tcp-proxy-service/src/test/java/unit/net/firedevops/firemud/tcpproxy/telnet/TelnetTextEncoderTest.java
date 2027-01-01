package net.firedevops.firemud.tcpproxy.telnet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class TelnetTextEncoderTest {
  /** The cases of test-first-walk-install.py, whose walk expects the same form. */
  @Test
  void showsWhatLatin1LacksInItsNearestReadableForm() {
    assertShown("Plain caf\u00e9\n", "Plain caf\u00e9\n");
    assertShown("cafe\u0301", "caf\u00e9");
    assertShown("\u201cIt\u2019s\u201d \u2014 wait\u2026", "\"It's\" - wait...");
    assertShown("\u0141\u00f3d\u017a, C\u0153ur, \u0150r", "L\u00f3dz, Coeur, Or");
    assertShown("\u00ff", "y"); // Its byte would start a Telnet command.
    assertShown("a\u200bb\ufe0f", "ab");
    assertShown("\u6e21\u3057 \ud83e\udd8a", "?? ?");
  }

  private static void assertShown(String text, String shown) {
    var channel = new EmbeddedChannel(new TelnetTextEncoder());
    channel.writeOutbound(text);
    ByteBuf sent = channel.readOutbound();
    try {
      assertArrayEquals(shown.getBytes(StandardCharsets.ISO_8859_1), ByteBufUtil.getBytes(sent));
    } finally {
      sent.release();
    }
    assertEquals(shown, TelnetTextEncoder.readable(text));
    channel.finishAndReleaseAll();
  }
}
