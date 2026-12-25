package net.firedevops.firemud.common.publication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RecentlyDecodedTest {
  private final RecentlyDecoded<ByteBuffer, String> recent = new RecentlyDecoded<>();
  private final AtomicInteger decoded = new AtomicInteger();

  @Test
  void rememberedInputIsComparedInFullAndIsIndependentOfTheCallersArray() {
    byte[] input = "first".getBytes(StandardCharsets.UTF_8);
    assertThat(decode(input)).isEqualTo("first");
    assertThat(decode("first".getBytes(StandardCharsets.UTF_8))).isEqualTo("first");
    assertThat(decoded).hasValue(1);

    input[4] = 'x';
    assertThat(decode(input)).isEqualTo("firsx");
    assertThat(decode("first".getBytes(StandardCharsets.UTF_8))).isEqualTo("first");
    assertThat(decoded).hasValue(2);
  }

  @Test
  void refusedInputIsDecodedAgain() {
    for (int attempt = 0; attempt < 2; attempt++)
      assertThatThrownBy(() ->
              RecentlyDecoded.bytes(
                  recent,
                  new byte[] {1},
                  () -> {
                    decoded.incrementAndGet();
                    throw new IllegalArgumentException("refused");
                  }))
          .hasMessage("refused");
    assertThat(decoded).hasValue(2);
  }

  @Test
  void onlyTheLastFewInputsAndNoLargeOnesAreKept() {
    for (int index = 0; index < 17; index++) decode(new byte[] {(byte) (65 + index)});
    decode(new byte[] {81});
    assertThat(decoded).hasValue(17);
    decode(new byte[] {65});
    assertThat(decoded).hasValue(18);

    byte[] large = new byte[1024 * 1024 + 1];
    decode(large);
    decode(large);
    assertThat(decoded).hasValue(20);
  }

  private String decode(byte[] input) {
    return RecentlyDecoded.bytes(
        recent,
        input,
        () -> {
          decoded.incrementAndGet();
          return new String(input, StandardCharsets.UTF_8);
        });
  }
}
