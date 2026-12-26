package net.firedevops.firemud.common.publication;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.ToLongBiFunction;

/**
 * Remembers the last few exact inputs of one decoder with their results.
 *
 * <p>Published evidence nests the same retained bytes many times, and every read of a route decodes
 * all of it again. That took seconds of a player's five-second JOIN. The decoder must depend on its
 * input alone and return an immutable value; only complete, accepted inputs are remembered.
 */
public final class RecentlyDecoded<K, V> {
  private static final int MAX_ENTRIES = 16;

  /**
   * All entries one decoder holds together, by the size it gives each of them. A small published
   * world is already two megabytes. A service has about ten decoders, so in a small container each
   * keeps to a small part of the memory.
   */
  static final int MAX_REMEMBERED_BYTES =
      (int) Math.min(16 * 1024 * 1024, Runtime.getRuntime().maxMemory() / 32);

  private final Map<K, V> values = new LinkedHashMap<>(MAX_ENTRIES, 0.75f, true);
  private final ToLongBiFunction<? super K, ? super V> size;
  private long rememberedBytes;

  /** The size covers whatever an entry keeps in memory that its caller could make large. */
  public RecentlyDecoded(ToLongBiFunction<? super K, ? super V> size) {
    this.size = Objects.requireNonNull(size, "size");
  }

  public static <V> RecentlyDecoded<Bytes, V> ofBytes() {
    return new RecentlyDecoded<>((input, decoded) -> input.value.length);
  }

  /** Decodes bytes, compared in full; an input beyond the whole budget is decoded every time. */
  public static <V> V bytes(RecentlyDecoded<Bytes, V> recent, byte[] input, Supplier<V> decoder) {
    if (input == null || input.length > MAX_REMEMBERED_BYTES) return decoder.get();
    return recent.get(new Bytes(input.clone()), decoder);
  }

  /** An entry beyond the whole budget is returned but never kept. */
  public V get(K input, Supplier<V> decoder) {
    Objects.requireNonNull(input, "input");
    synchronized (values) {
      V known = values.get(input);
      if (known != null) return known;
    }
    V decoded = Objects.requireNonNull(decoder.get(), "decoded");
    long decodedSize = size.applyAsLong(input, decoded);
    if (decodedSize > MAX_REMEMBERED_BYTES) return decoded;
    synchronized (values) {
      if (values.put(input, decoded) == null) rememberedBytes += decodedSize;
      var eldest = values.entrySet().iterator();
      while (values.size() > MAX_ENTRIES || rememberedBytes > MAX_REMEMBERED_BYTES) {
        var dropped = eldest.next();
        rememberedBytes -= size.applyAsLong(dropped.getKey(), dropped.getValue());
        eldest.remove();
      }
    }
    return decoded;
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
