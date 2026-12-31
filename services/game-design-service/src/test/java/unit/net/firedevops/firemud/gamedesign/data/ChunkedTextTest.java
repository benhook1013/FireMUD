package net.firedevops.firemud.gamedesign.data;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

class ChunkedTextTest {
  @Test
  void preservesEveryCodeUnitAcrossWriteBoundaries() {
    char[] units = new char[65536];
    for (int i = 0; i < units.length; i++) {
      units[i] = (char) i;
    }
    String text = "x".repeat(4095) + "🌲" + new String(units);
    var whole = ChunkedText.capture(out -> out.write(text, 0, text.length()));
    assertThat(String.join("", whole)).isEqualTo(text);
    assertThat(whole.getFirst()).hasSize(4096);

    char[] padded = ("!" + text + "!").toCharArray();
    for (int step : new int[] {1, 7, 4095, 4096, 4097, text.length()}) {
      var split =
          ChunkedText.capture(out -> {
            out.write(text.charAt(0));
            for (int i = 1; i < text.length(); i += step) {
              out.write(padded, i + 1, Math.min(step, text.length() - i));
              out.flush();
            }
          });
      assertThat(split).isEqualTo(whole);
    }
  }

  @Test
  void keepsTheExactTailIncludingEmptyAndFullChunks() {
    assertThat(ChunkedText.capture(out -> out.write("", 0, 0))).isEmpty();
    String padded = "#" + "z".repeat(8192) + "!";
    var full = ChunkedText.capture(out -> out.write(padded, 1, 8192));
    assertThat(full).containsExactly("z".repeat(4096), "z".repeat(4096));
    assertThat(ChunkedText.capture(out -> out.write(padded, 1, 8193))).isNotEqualTo(full);
    assertThat(ChunkedText.capture(out -> out.write(padded, 1, 8191))).isNotEqualTo(full);
  }

  @Test
  void matchesJsonEqualityForKeysRowsVersionsAndOrder() {
    var first = new Item("quartz", "2");
    var last = new Item("松🌲\n\"\\", "5");
    var cases =
        List.of(
            catalogue(),
            catalogue(first),
            catalogue(first, last),
            catalogue(first, last),
            catalogue(last, first),
            catalogue(first, first, last),
            catalogue(first, new Item(last.name(), "6")),
            catalogue(first, new Item(last.name() + "!", "5")),
            catalogue(new Item(null, "1")),
            catalogue(new Item("null", "1")));
    var strings = cases.stream().map(result -> result.formatJSON()).toList();
    var chunks = cases.stream().map(result -> ChunkedText.capture(result::formatJSON)).toList();
    for (int i = 0; i < cases.size(); i++) {
      assertThat(String.join("", chunks.get(i))).isEqualTo(strings.get(i));
      for (int j = 0; j < cases.size(); j++) {
        for (String key : List.of("a", "b")) {
          var expected = Map.of("a", strings.get(i)).equals(Map.of(key, strings.get(j)));
          var actual = Map.of("a", chunks.get(i)).equals(Map.of(key, chunks.get(j)));
          assertThat(actual).isEqualTo(expected);
        }
      }
    }
  }

  @Test
  void detectsAVersionChangeInTheLastRowAfterALargeCommonPrefix() {
    var prefix = new Item("agate".repeat(200_000), "1");
    var a = catalogue(prefix, new Item("jade", "2"));
    var b = catalogue(prefix, new Item("jade", "3"));
    var chunks = ChunkedText.capture(a::formatJSON);
    assertThat(chunks).isNotEqualTo(ChunkedText.capture(b::formatJSON));
    assertThat(String.join("", chunks)).isEqualTo(a.formatJSON());
  }

  private record Item(String name, String version) {}

  private static Result<?> catalogue(Item... items) {
    var context = DSL.using(SQLDialect.DEFAULT);
    var name = DSL.field(DSL.name("name"), String.class);
    var version = DSL.field(DSL.name("version"), String.class);
    var rows = context.newResult(name, version);
    for (var item : items) {
      rows.add(context.newRecord(name, version).values(item.name(), item.version()));
    }
    return rows;
  }
}
