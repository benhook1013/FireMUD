package net.firedevops.firemud.springcloudgateway.connecttoken;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract;
import net.firedevops.firemud.common.redis.contracts.RedisScriptContribution;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.ArgumentSpec;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.CompatibilityLevel;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.HashTagDeclaration;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.KeySpec;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.LossClass;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.MutationEffect;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.OutcomeCategory;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.OutcomeSpec;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.RedisRole;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.ResetSensitivity;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.ScriptCategory;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.SupportedCoexistence;

/** Gateway's five replay-domain scripts, each loaded only while its bytes match its descriptor. */
public final class ConnectTokenReplayScripts implements RedisScriptContribution {
  static final RedisScriptDescriptor CONSUME =
      descriptor(
          "gateway-connect-token-replay-consume",
          "3c7f4014fdfa4cf0c027869338f91a6d47afb973ba89f10aae89f3c1aca39bdf",
          List.of("readiness", "replayMarker", "browserDenyMarker"),
          List.of("signedFence", "signedIatSeconds", "markerExpiresAtMillis", "redisRunId"),
          success("CONSUMED"),
          unchanged("REPLAYED", OutcomeCategory.REPLAY),
          unchanged("BROWSER_DENIED", OutcomeCategory.VALIDATION_FAILURE),
          unchanged("NOT_READY", OutcomeCategory.STALE));
  static final RedisScriptDescriptor REVOKE =
      descriptor(
          "gateway-connect-token-browser-revoke",
          "c2d030ddb57337f967675ddc81141e9084f046c7d34a04d4c1827c430633dbf7",
          List.of("browserDenyMarker"),
          List.of("markerExpiresAtMillis"),
          success("DENIED"),
          new OutcomeSpec("REASSERTED", OutcomeCategory.REPLAY, MutationEffect.MUTATING),
          unchanged("CONFLICT", OutcomeCategory.VALIDATION_FAILURE));
  static final RedisScriptDescriptor QUARANTINE =
      descriptor(
          "gateway-connect-token-replay-quarantine",
          "9d46fdf0e04d47291f253965b0dc6c8945e510fc144fff67a48a45ec9bf4f490",
          List.of("readiness"),
          List.of("expectedFenceOrEmpty", "redisRunId", "windowMillis"),
          success("QUARANTINED"),
          unchanged("CHANGED", OutcomeCategory.STALE));
  static final RedisScriptDescriptor PROBE =
      descriptor(
          "gateway-connect-token-replay-probe",
          "79acf94010a04588d7c60cf02db529982e955ed99494c399cb678d54ddc7580e",
          List.of("readiness", "probeMarker"),
          List.of("fence", "redisRunId", "ttlMillis", "mode"),
          success("PROBED"),
          unchanged("CHANGED", OutcomeCategory.STALE));
  static final RedisScriptDescriptor REOPEN =
      descriptor(
          "gateway-connect-token-replay-reopen",
          "4f951af092b9e226bfc36832d4b0e2ff2cb8e5bc9c9d067de504816c976749d0",
          List.of("readiness"),
          List.of("fence", "redisRunId"),
          success("OPENED"),
          unchanged("CHANGED", OutcomeCategory.STALE));

  @Override
  public String ownerId() {
    return "spring-cloud-gateway";
  }

  @Override
  public Collection<RedisScriptDescriptor> descriptors() {
    return List.of(CONSUME, REVOKE, QUARANTINE, PROBE, REOPEN);
  }

  /** The reviewed script text; a changed resource never runs. */
  static String source(RedisScriptDescriptor script) {
    try (InputStream input =
        ConnectTokenReplayScripts.class
            .getClassLoader()
            .getResourceAsStream(script.resourcePath())) {
      if (input == null) throw new IllegalStateException("Missing " + script.scriptId());
      byte[] bytes = input.readAllBytes();
      String actual =
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
      if (!script.sha256().equals(actual)) {
        throw new IllegalStateException(script.scriptId() + " is not its reviewed text: " + actual);
      }
      return new String(bytes, StandardCharsets.UTF_8);
    } catch (IOException | NoSuchAlgorithmException failure) {
      throw new IllegalStateException("Unreadable " + script.scriptId(), failure);
    }
  }

  private static RedisScriptDescriptor descriptor(
      String name,
      String sha256,
      List<String> keys,
      List<String> arguments,
      OutcomeSpec... outcomes) {
    return new RedisScriptDescriptor(
        name + ".v1",
        "redis/lua/" + name + ".lua",
        sha256,
        "spring-cloud-gateway",
        GatewayConnectTokenReplayContract.PRINCIPAL,
        RedisRole.COORDINATION,
        keys.stream()
            .map(key -> new KeySpec(key, "gateway:connect-token:", HashTagDeclaration.REQUIRED))
            .toList(),
        arguments.stream().map(ArgumentSpec::new).toList(),
        ScriptCategory.GATEWAY_REPLAY_ADMISSION,
        Stream.of(outcomes).toList(),
        ResetSensitivity.CLUSTER,
        LossClass.PREMIUM_FINANCIAL_CROSS_TENANT_OR_UNIQUE_EXTERNAL_EFFECT,
        "On loss quarantine under a higher fence until every earlier token is dead.",
        CompatibilityLevel.REQUIRES_CLUSTER_RESET,
        List.of(new SupportedCoexistence("v1", "v1")),
        null);
  }

  private static OutcomeSpec success(String code) {
    return new OutcomeSpec(code, OutcomeCategory.SUCCESS, MutationEffect.MUTATING);
  }

  private static OutcomeSpec unchanged(String code, OutcomeCategory category) {
    return new OutcomeSpec(code, category, MutationEffect.NON_MUTATING);
  }
}
