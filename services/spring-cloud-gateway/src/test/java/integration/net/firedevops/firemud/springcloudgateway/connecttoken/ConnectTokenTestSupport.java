package integration.net.firedevops.firemud.springcloudgateway.connecttoken;

import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.StatusOutput;
import io.lettuce.core.protocol.CommandArgs;
import io.lettuce.core.protocol.CommandType;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract;
import net.firedevops.firemud.common.security.GameplayConnectToken;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.AuthorityTuple;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GameplayConnectSource;
import net.firedevops.firemud.test.TestContainerImages;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;

/** Coordination Redis, Gateway's permissions on it, and tokens signed as Account signs them. */
final class ConnectTokenTestSupport {
  static final String KEY_ID = "account-key";

  private ConnectTokenTestSupport() {}

  static GenericContainer<?> redis(Network network, String... extra) {
    var command =
        new java.util.ArrayList<>(
            List.of(
                "redis-server",
                "--bind",
                "0.0.0.0",
                "--protected-mode",
                "no",
                "--appendonly",
                "yes",
                "--appendfsync",
                "always",
                "--maxmemory-policy",
                "noeviction"));
    command.addAll(List.of(extra));
    return new GenericContainer<>(TestContainerImages.redis())
        .withNetwork(network)
        .withCommand(command.toArray(String[]::new));
  }

  /** Exactly the permissions {@code first_walk_keys.py} installs for this user. */
  static void grantGateway(StatefulRedisConnection<String, String> connection, String password) {
    var arguments = new CommandArgs<>(StringCodec.UTF8).add("SETUSER");
    List.of(
            GatewayConnectTokenReplayContract.PRINCIPAL,
            "reset",
            "on",
            ">" + password,
            "~" + GatewayConnectTokenReplayContract.PREFIX + "*",
            "-@all",
            "+hello",
            "+ping",
            "+client|setinfo",
            "+acl|whoami",
            "+info",
            "+eval",
            "+waitaof",
            "+time",
            "+get",
            "+set",
            "+del",
            "+exists",
            "+pexpiretime",
            "+hget",
            "+hmget",
            "+hgetall",
            "+hset")
        .forEach(arguments::add);
    connection.sync().dispatch(CommandType.ACL, new StatusOutput<>(StringCodec.UTF8), arguments);
  }

  /** Signed as Account signs it, with a scope as long as a real one. */
  static String token(KeyPair accountKeys, long fence, long ageSeconds) throws Exception {
    long issuedAt = System.currentTimeMillis() / 1_000L - ageSeconds;
    UUID tenant = UUID.randomUUID();
    String tenantText = tenant.toString();
    var source =
        new GameplayConnectSource(
            UUID.randomUUID(),
            tenant,
            UUID.randomUUID(),
            "world",
            "production",
            UUID.randomUUID(),
            "SHARED",
            UUID.randomUUID(),
            "1",
            "1",
            "s".repeat(1_200),
            "request-1",
            new AuthorityTuple(
                "1",
                "1",
                Map.of(tenantText, "1"),
                Map.of(tenantText, "1"),
                List.of(),
                null,
                Map.of()),
            Map.of(tenantText, "1"),
            UUID.randomUUID().toString(),
            Long.toString(fence),
            null,
            null,
            issuedAt + GameplayConnectToken.MAX_LIFETIME_SECONDS);
    String input =
        GameplayConnectToken.signingInput(KEY_ID, GameplayConnectToken.claims(source, issuedAt));
    var signer = Signature.getInstance("SHA256withRSA");
    signer.initSign(accountKeys.getPrivate());
    signer.update(input.getBytes(StandardCharsets.US_ASCII));
    return GameplayConnectToken.compact(input, signer.sign());
  }
}
