package net.firedevops.firemud.common.publication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RecentlyDecodedTest {
  private final RecentlyDecoded<RecentlyDecoded.Bytes, String> recent = RecentlyDecoded.ofBytes();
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
  void onlyTheLastFewInputsAreKept() {
    for (int index = 0; index < 17; index++) decode(new byte[] {(byte) (65 + index)});
    decode(new byte[] {81});
    assertThat(decoded).hasValue(17);
    decode(new byte[] {65});
    assertThat(decoded).hasValue(18);
  }

  @Test
  void largeInputsShareOneBudgetAndTheOldestIsDroppedFirst() {
    int half = RecentlyDecoded.MAX_REMEMBERED_BYTES / 2;
    byte[] first = filled(half, 'a');
    byte[] second = filled(half, 'b');
    for (int round = 0; round < 2; round++) {
      decode(first);
      decode(second);
    }
    assertThat(decoded).hasValue(2);

    decode(new byte[] {'c'});
    decode(second);
    assertThat(decoded).hasValue(3);
    decode(first);
    assertThat(decoded).hasValue(4);

    byte[] beyond = filled(RecentlyDecoded.MAX_REMEMBERED_BYTES + 1, 'd');
    decode(beyond);
    decode(beyond);
    assertThat(decoded).hasValue(6);
    decode(first);
    assertThat(decoded).hasValue(6);
  }

  @Test
  void keysOfAnyTypeCountAgainstTheBudgetByTheirGivenSize() {
    record Evidence(String name, int size) {}
    var sized = new RecentlyDecoded<Evidence, String>((evidence, name) -> evidence.size());
    int half = RecentlyDecoded.MAX_REMEMBERED_BYTES / 2;
    var first = new Evidence("first", half);
    var second = new Evidence("second", half);
    var small = new Evidence("small", 1);
    var beyond = new Evidence("beyond", RecentlyDecoded.MAX_REMEMBERED_BYTES + 1);
    java.util.function.Consumer<Evidence> read =
        evidence ->
            assertThat(
                    sized.get(
                        evidence,
                        () -> {
                          decoded.incrementAndGet();
                          return evidence.name();
                        }))
                .isEqualTo(evidence.name());

    for (var evidence : java.util.List.of(first, second, first, second)) read.accept(evidence);
    assertThat(decoded).hasValue(2);

    read.accept(small);
    read.accept(second);
    assertThat(decoded).hasValue(3);
    read.accept(first);
    assertThat(decoded).hasValue(4);

    read.accept(beyond);
    read.accept(beyond);
    assertThat(decoded).hasValue(6);
    read.accept(first);
    assertThat(decoded).hasValue(6);
  }

  private static byte[] filled(int length, char value) {
    byte[] input = new byte[length];
    java.util.Arrays.fill(input, (byte) value);
    return input;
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
