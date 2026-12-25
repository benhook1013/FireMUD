package net.firedevops.firemud.common.publication;

import java.nio.ByteBuffer;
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
  private static final int MAX_REMEMBERED_BYTES = 1024 * 1024;

  private final Map<K, V> values =
      new LinkedHashMap<>(MAX_ENTRIES, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
          return size() > MAX_ENTRIES;
        }
      };

  /** Decodes bytes, compared in full; large inputs are decoded every time. */
  public static <V> V bytes(
      RecentlyDecoded<ByteBuffer, V> recent, byte[] input, Supplier<V> decoder) {
    if (input == null || input.length > MAX_REMEMBERED_BYTES) return decoder.get();
    return recent.get(ByteBuffer.wrap(input.clone()), decoder);
  }

  public V get(K input, Supplier<V> decoder) {
    Objects.requireNonNull(input, "input");
    synchronized (values) {
      V known = values.get(input);
      if (known != null) return known;
    }
    V decoded = Objects.requireNonNull(decoder.get(), "decoded");
    synchronized (values) {
      values.put(input, decoded);
    }
    return decoded;
  }
}
