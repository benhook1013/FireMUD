package net.firedevops.firemud.gamesession.service;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import net.firedevops.firemud.common.redis.contracts.RedisScriptContribution;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Passive descriptor contribution for the manual original-NEW final session CAS. */
public final class CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution
    implements RedisScriptContribution {
  public static final String SCRIPT_ID = "game-session.original-new-final-admission.v1";
  public static final String RESOURCE_PATH =
      "redis/lua/game-session-original-new-final-admission.lua";
  private static final String RECEIPT_DESCRIPTOR_PATH =
      "/redis/scripts/game-session-region-transfer-receipt.json";
  private static final String RECEIPT_SCRIPT_ID = "game-session.region-transfer-receipt.v1";
  private static final String DESCRIPTOR_PATH =
      "/redis/scripts/game-session-original-new-final-admission.json";
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  @Override
  public String ownerId() {
    return "game-session-service";
  }

  @Override
  public Collection<RedisScriptDescriptor> descriptors() {
    return List.of(
        load(DESCRIPTOR_PATH, SCRIPT_ID), load(RECEIPT_DESCRIPTOR_PATH, RECEIPT_SCRIPT_ID));
  }

  /** Fails closed, naming the descriptor and keeping any parse or I/O cause. */
  private RedisScriptDescriptor load(String path, String scriptId) {
    final byte[] bytes;
    final RedisScriptDescriptor descriptor;
    try (InputStream input = getClass().getResourceAsStream(path)) {
      bytes = input == null ? new byte[0] : input.readNBytes(16 * 1024 + 1);
      descriptor =
          bytes.length == 0 || bytes.length > 16 * 1024
              ? null
              : JSON.readValue(bytes, RedisScriptDescriptor.class);
    } catch (IOException | RuntimeException failure) {
      throw unavailable(path, failure);
    }
    if (descriptor == null
        || !ownerId().equals(descriptor.owner())
        || !scriptId.equals(descriptor.scriptId())) throw unavailable(path, null);
    return descriptor;
  }

  private static IllegalStateException unavailable(String path, Throwable cause) {
    return new IllegalStateException(
        "Original NEW final admission Redis descriptor is unavailable: " + path, cause);
  }
}
