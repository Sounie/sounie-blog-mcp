package nz.sounie.blogmcp.catalog.adapter.out;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;

/** Real gzip bytes made with {@code java.util.zip}, for compressed sync responses (3.10). */
final class GzipBytes {

  private GzipBytes() {}

  /** The gzip of {@code text} as UTF-8. */
  static byte[] of(String text) {
    return of(text.getBytes(StandardCharsets.UTF_8));
  }

  /** The gzip of {@code bytes}: one complete member. */
  static byte[] of(byte[] bytes) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
      gzip.write(bytes);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  /**
   * {@code members} concatenated copies of the gzip of {@code text}: a valid gzip stream (RFC 1952
   * allows several members) that inflates to {@code members} times the text, cheaply built.
   */
  static byte[] repeated(String text, int members) {
    byte[] member = of(text);
    byte[] stream = new byte[member.length * members];
    for (int i = 0; i < members; i++) {
      System.arraycopy(member, 0, stream, i * member.length, member.length);
    }
    return stream;
  }

  /** The gzip of {@code text}, cut off before its 8-byte trailer (CRC and size) ends. */
  static byte[] truncated(String text) {
    byte[] whole = of(text);
    return Arrays.copyOf(whole, whole.length - 4);
  }
}
