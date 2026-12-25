package net.firedevops.firemud.common.publication;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Remembers the last few exact inputs of one decoder with their results.
 *
 * <p>Published evidence nests the same retained bytes many times, and every read of a route decodes
 * all of it again. That took seconds of a player's five-second JOIN. The decoder must depend on its
 * input alone and return an immutable value; only complete, accepted inputs are remembered.
 */
public final class RecentlyDecoded<K, V> {
  private static final int MAX_ENTRIES = 16;

  /** All inputs one decoder holds together. A small published world is already two megabytes. */
  static final int MAX_REMEMBERED_BYTES = 16 * 1024 * 1024;

  private final Map<K, V> values = new LinkedHashMap<>(MAX_ENTRIES, 0.75f, true);
  private long rememberedBytes;

  /** Decodes bytes, compared in full; an input beyond the whole budget is decoded every time. */
  public static <V> V bytes(RecentlyDecoded<Bytes, V> recent, byte[] input, Supplier<V> decoder) {
    if (input == null || input.length > MAX_REMEMBERED_BYTES) return decoder.get();
    return recent.get(new Bytes(input.clone()), decoder);
  }

  public V get(K input, Supplier<V> decoder) {
    Objects.requireNonNull(input, "input");
    synchronized (values) {
      V known = values.get(input);
      if (known != null) return known;
    }
    V decoded = Objects.requireNonNull(decoder.get(), "decoded");
    synchronized (values) {
      if (values.put(input, decoded) == null) rememberedBytes += size(input);
      var eldest = values.keySet().iterator();
      while (values.size() > MAX_ENTRIES || rememberedBytes > MAX_REMEMBERED_BYTES) {
        rememberedBytes -= size(eldest.next());
        eldest.remove();
      }
    }
    return decoded;
  }

  private static long size(Object input) {
    return input instanceof Bytes bytes ? bytes.value.length : 0;
  }

  /** Exact bytes. The hash is computed once because inputs run to megabytes. */
  public static final class Bytes {
    private final byte[] value;
    private final int hash;

    private Bytes(byte[] value) {
      this.value = value;
      this.hash = Arrays.hashCode(value);
    }

    @Override
    public boolean equals(Object other) {
      return this == other
          || (other instanceof Bytes that && hash == that.hash && Arrays.equals(value, that.value));
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }
}
