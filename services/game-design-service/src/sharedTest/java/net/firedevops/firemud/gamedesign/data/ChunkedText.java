package net.firedevops.firemud.gamedesign.data;

import java.io.Writer;
import java.nio.CharBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Captures exact text for equality checks without building a single large string. */
public final class ChunkedText extends Writer {
  private final char[] buffer = new char[4096];
  private final List<String> chunks = new ArrayList<>();
  private int used;

  private ChunkedText() {}

  /** Equal text always has the same UTF-16 boundaries, regardless of write and flush calls. */
  public static List<String> capture(Consumer<ChunkedText> render) {
    var writer = new ChunkedText();
    render.accept(writer);
    if (writer.used > 0) {
      writer.chunks.add(new String(writer.buffer, 0, writer.used));
    }
    return List.copyOf(writer.chunks);
  }

  @Override
  public void write(int value) {
    buffer[used++] = (char) value;
    saveFullChunk();
  }

  @Override
  public void write(char[] text, int offset, int length) {
    copy(CharBuffer.wrap(text, offset, length));
  }

  @Override
  public void write(String text, int offset, int length) {
    copy(CharBuffer.wrap(text, offset, offset + length));
  }

  private void copy(CharBuffer source) {
    while (source.hasRemaining()) {
      int count = Math.min(source.remaining(), buffer.length - used);
      source.get(buffer, used, count);
      used += count;
      saveFullChunk();
    }
  }

  private void saveFullChunk() {
    if (used == buffer.length) {
      chunks.add(new String(buffer));
      used = 0;
    }
  }

  // The capture owns the partial chunk until rendering returns. There is no external stream.
  @Override
  public void flush() {}

  @Override
  public void close() {}
}
