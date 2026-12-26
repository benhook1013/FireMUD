package net.firedevops.firemud.accountservice.service.session;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Strict reads of Account's small mounted first-walk files. No failure carries file content. */
final class AccountFirstWalkMounts {
  private static final int KEY_BYTES = 32;
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private AccountFirstWalkMounts() {}

  /** One 256-bit key written as 64 lower-case hexadecimal characters. The caller wipes it. */
  static byte[] key(FirstWalkWorkload workload, String directory) {
    byte[] text = workload.file(directory, "key", 2 * KEY_BYTES);
    try {
      var key = new byte[KEY_BYTES];
      boolean valid = text.length == 2 * KEY_BYTES;
      for (int i = 0; valid && i < text.length; i++) {
        int digit =
            text[i] >= '0' && text[i] <= '9'
                ? text[i] - '0'
                : text[i] >= 'a' && text[i] <= 'f' ? text[i] - 'a' + 10 : -1;
        valid = digit >= 0;
        key[i / 2] = (byte) (key[i / 2] << 4 | digit & 0xf);
      }
      if (!valid) {
        Arrays.fill(key, (byte) 0);
        throw FirstWalkWorkload.refused(directory + "/key is not 64 lower-case hex characters");
      }
      return key;
    } finally {
      Arrays.fill(text, (byte) 0);
    }
  }

  /** Names a key by its own digest, so a replaced key can never pass for the original. */
  static String keyId(byte[] key) {
    try {
      return "fw-"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key), 0, 16);
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("SHA-256 is unavailable", unavailable);
    }
  }

  /** One JSON object with exactly {@code fields} and {@code schema}. */
  static Fields json(byte[] raw, String path, String schema, Set<String> fields) {
    JsonNode root;
    try {
      root = JSON.readTree(raw);
    } catch (JacksonException malformed) {
      throw FirstWalkWorkload.refused(path + " is not JSON");
    }
    var expected = new HashSet<>(fields);
    expected.add("schema");
    if (root == null || !root.isObject() || !new HashSet<>(root.propertyNames()).equals(expected)) {
      throw FirstWalkWorkload.refused(path + " does not have exactly the expected fields");
    }
    var read = new Fields(path, root);
    if (!schema.equals(read.text("schema"))) throw read.invalid("schema");
    return read;
  }

  record Fields(String path, JsonNode root) {
    String text(String name) {
      var value = root.get(name);
      if (!value.isString() || value.stringValue().isBlank()) throw invalid(name);
      return value.stringValue();
    }

    long positive(String name) {
      var value = root.get(name);
      if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) {
        throw invalid(name);
      }
      return value.longValue();
    }

    UUID uuid(String name) {
      var text = text(name);
      try {
        var value = UUID.fromString(text);
        if (value.toString().equals(text) && !value.equals(new UUID(0L, 0L))) return value;
      } catch (IllegalArgumentException malformed) {
        // Reported below without the value.
      }
      throw invalid(name);
    }

    IllegalStateException invalid(String name) {
      return FirstWalkWorkload.refused(path + " has an invalid " + name);
    }
  }
}
