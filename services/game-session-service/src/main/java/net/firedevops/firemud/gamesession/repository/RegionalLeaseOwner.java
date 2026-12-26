package net.firedevops.firemud.gamesession.repository;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution.ACQUIRE_ID;
import static net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution.ACQUIRE_PATH;
import static net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution.READ_ID;
import static net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution.READ_PATH;
import static net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_ID;
import static net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_PATH;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.redis.CoordinationRedis;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import net.firedevops.firemud.gamesession.region.RegionLeases;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Typed owner of the existing registered region scripts on the coordination role only. */
public final class RegionalLeaseOwner implements RegionLeases, AutoCloseable {
  private static final String PRINCIPAL = "gamesession_coord_app";
  private final StringRedisTemplate commands;
  private final LettuceConnectionFactory role;
  private final LettuceConnectionFactory renewalFactory;
  private final StringRedisTemplate renewals;
  private final ConcurrentHashMap<CommandRegion, Grant> pending = new ConcurrentHashMap<>();
  private final Script acquire;
  private final Script renew;
  private final Script read;

  public RegionalLeaseOwner(@CoordinationRedis StringRedisTemplate commands) throws IOException {
    this.commands = commands;
    role = (LettuceConnectionFactory) commands.getRequiredConnectionFactory();
    var catalog =
        RedisScriptCatalog.fromContributions(
            List.of(
                new net.firedevops.firemud.gamesession.service
                    .CanonicalGameplayRegionLeaseRedisScriptContribution()));
    acquire = new Script(catalog.require(ACQUIRE_ID), ACQUIRE_PATH, false);
    renew = new Script(catalog.require(RENEW_ID), RENEW_PATH, false);
    read = new Script(catalog.require(READ_ID), READ_PATH, true);
    // The renewal channel has its own socket. Never use it while the role's startup gate is shut.
    renewalFactory =
        new LettuceConnectionFactory(
            role.getStandaloneConfiguration(), role.getClientConfiguration());
    renewalFactory.afterPropertiesSet();
    renewals = new StringRedisTemplate(renewalFactory);
  }

  @Override
  public void close() {
    pending.clear();
    renewalFactory.destroy();
  }

  /** Receives only a relinquished, physically verified PLAY grant. Never export its token. */
  void accept(UUID tenant, UUID instance, UUID region, long epoch, String token) {
    var scope =
        CommandRegion.newBuilder()
            .setTenantId(tenant.toString())
            .setGameInstanceId(instance.toString())
            .setRegionId(region.toString())
            .build();
    var grant = new Grant(scope, epoch, 0, token);
    if (!grant.current() || pending.putIfAbsent(scope, grant) != null) throw unavailable();
  }

  @Override
  public Optional<Lease> acquire(CommandRegion region, long epoch, long ttlMs) {
    if (ttlMs < 1 || epoch < 1) throw new IllegalArgumentException("Invalid lease timing or epoch");
    var retained = pending.remove(region);
    if (retained != null && retained.epoch.equals(Long.toString(epoch))) {
      var taken = new Grant(region, epoch, ttlMs, retained.token);
      if (taken.current() && taken.renew()) return Optional.of(taken);
      return Optional.empty();
    }
    var grant = new Grant(region, epoch, ttlMs, UUID.randomUUID().toString());
    long outcome = grant.invoke(commands, acquire);
    if (outcome == 0) return Optional.empty();
    if (outcome != 1 && outcome != 2) throw unavailable();
    return Optional.of(grant);
  }

  private final class Grant implements Lease {
    private final String token;
    private final String leaseKey;
    private final String metaKey;
    private final String epoch;
    private final String ttl;

    Grant(CommandRegion region, long epoch, long ttlMs, String token) {
      this.token = token;
      var tenant = UUID.fromString(region.getTenantId());
      var instance = UUID.fromString(region.getGameInstanceId());
      var id = UUID.fromString(region.getRegionId());
      if (!tenant.toString().equals(region.getTenantId())
          || !instance.toString().equals(region.getGameInstanceId())
          || !id.toString().equals(region.getRegionId())) throw unavailable();
      leaseKey = CanonicalGameplayRegionRedisKeys.lease(tenant, instance, id);
      metaKey = CanonicalGameplayRegionRedisKeys.meta(tenant, instance, id);
      this.epoch = Long.toString(epoch);
      ttl = Long.toString(ttlMs);
    }

    @Override
    public String correlation() {
      return digest("SHA-256", token.getBytes(US_ASCII));
    }

    @Override
    public boolean current() {
      long started = System.nanoTime();
      long remaining = invoke(commands, read);
      return remaining > 0
          && System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(remaining);
    }

    @Override
    public boolean renew() {
      long started = System.nanoTime();
      return invoke(renewals, renew) == 1
          && System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(Long.parseLong(ttl));
    }

    long invoke(StringRedisTemplate client, Script script) {
      if (!role.isRunning()
          || TransactionSynchronizationManager.isActualTransactionActive()
          || TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable();
      var args =
          script == read
              ? List.of(leaseKey, metaKey, "gs_region_lease_read_ttl/v1", token, epoch)
              : List.of(leaseKey, metaKey, "gs_region_lease/v2", token, epoch, ttl, "0");
      var bytes = args.stream().map(s -> s.getBytes(US_ASCII)).toArray(byte[][]::new);
      Long result =
          client.execute(
              (RedisCallback<Long>)
                  connection -> {
                    var who = connection.execute("ACL", "WHOAMI".getBytes(US_ASCII));
                    if (!(who instanceof byte[] user)
                        || !PRINCIPAL.equals(new String(user, US_ASCII))) throw unavailable();
                    var lua = connection.scriptingCommands();
                    if (!script.loaded) {
                      if (!script.sha.equals(lua.scriptLoad(script.source))) throw unavailable();
                      script.loaded = true;
                    }
                    try {
                      return lua.evalSha(script.sha, ReturnType.INTEGER, 2, bytes);
                    } catch (RuntimeException failure) {
                      // A replaced server may have an empty script cache. A failed call grants no
                      // lease.
                      script.loaded = false;
                      throw failure;
                    }
                  });
      if (result == null) throw unavailable();
      return result;
    }
  }

  private static final class Script {
    private final byte[] source;
    private final String sha;
    private volatile boolean loaded;

    Script(RedisScriptDescriptor entry, String path, boolean read) throws IOException {
      var tag = RedisScriptDescriptor.HashTagDeclaration.REQUIRED;
      var keys =
          List.of(
              new RedisScriptDescriptor.KeySpec("regionLease", "tick-executor-lease:", tag),
              new RedisScriptDescriptor.KeySpec("regionMeta", "tick:", tag));
      var arguments =
          read
              ? List.of("schema", "token", "expectedRegionEpoch")
              : List.of(
                  "schema", "token", "expectedRegionEpoch", "leaseTtlMs", "absoluteDeadlineMillis");
      if (!entry.owner().equals("game-session-service")
          || !entry.principal().equals(PRINCIPAL)
          || !entry.resourcePath().equals(path)
          || entry.role() != RedisScriptDescriptor.RedisRole.COORDINATION
          || entry.category() != RedisScriptDescriptor.ScriptCategory.TICK_LOCK
          || !entry.keys().equals(keys)
          || !entry.arguments().stream()
              .map(RedisScriptDescriptor.ArgumentSpec::name)
              .toList()
              .equals(arguments)) throw unavailable();
      try (var in = RegionalLeaseOwner.class.getClassLoader().getResourceAsStream(path)) {
        if (in == null) throw unavailable();
        source = in.readNBytes(16385);
      }
      if (source.length > 16384 || !entry.sha256().equals(digest("SHA-256", source)))
        throw unavailable();
      // SCRIPT LOAD identifies the already verified source by Redis's SHA-1 handle.
      sha = digest("SHA-1", source);
    }
  }

  private static String digest(String algorithm, byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Regional lease unavailable");
  }
}
