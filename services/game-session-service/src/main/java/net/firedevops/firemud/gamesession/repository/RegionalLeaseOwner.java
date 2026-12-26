package net.firedevops.firemud.gamesession.repository;

import static java.nio.charset.StandardCharsets.US_ASCII;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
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
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.region.RegionCommands;
import net.firedevops.firemud.gamesession.region.RegionLeases;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionRuntimeStatusRepository.Source;
import net.firedevops.firemud.gamesession.service.RegionalLeaseScriptContribution;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** The command lease proves physical possession. Only the command row proves ownership. */
public final class RegionalLeaseOwner implements RegionLeases, AutoCloseable {
  private static final String PRINCIPAL = "gamesession_coord_app";
  private final StringRedisTemplate commands;
  private final LettuceConnectionFactory role;
  private final LettuceConnectionFactory renewalFactory;
  private final StringRedisTemplate renewals;
  private final ConcurrentHashMap<CommandRegion, Grant> pending = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Grant> active = new ConcurrentHashMap<>();
  private final RegionCommands.Recovery recovery;
  private final Script script;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "The injected template must retain the guarded coordination connection factory.")
  public RegionalLeaseOwner(
      @CoordinationRedis StringRedisTemplate commands, RegionCommands.Recovery recovery)
      throws IOException {
    this.commands = commands;
    this.recovery = recovery;
    role = (LettuceConnectionFactory) commands.getRequiredConnectionFactory();
    var catalog =
        RedisScriptCatalog.fromContributions(List.of(new RegionalLeaseScriptContribution()));
    script = new Script(catalog.require(RegionalLeaseScriptContribution.ID));
    // The renewal channel has its own socket. Never use it while the role's startup gate is shut.
    renewalFactory =
        new LettuceConnectionFactory(
            role.getStandaloneConfiguration(), role.getClientConfiguration());
    renewalFactory.afterPropertiesSet();
    renewals = new StringRedisTemplate(renewalFactory);
  }

  @Override
  public void close() {
    active.clear();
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
    var grant = new Grant(scope, epoch, 1, token, false);
    if (!grant.current() || pending.putIfAbsent(scope, grant) != null) throw unavailable();
  }

  @Override
  public Optional<Lease> acquire(CommandRegion region, long epoch, long ttlMs) {
    if (ttlMs < 1 || ttlMs > Integer.MAX_VALUE || epoch < 1)
      throw new IllegalArgumentException("Invalid lease timing or epoch");
    var retained = pending.remove(region);
    if (retained != null && retained.epoch == epoch) {
      var taken = new Grant(region, epoch, ttlMs, retained.token, false);
      if (taken.current() && taken.renew()) return Optional.of(taken);
      return Optional.empty();
    }
    var grant = new Grant(region, epoch, ttlMs, UUID.randomUUID().toString(), true);
    long outcome = grant.invoke(commands, "ACQUIRE");
    if (outcome == 0) return Optional.empty();
    if (outcome != 1) throw unavailable();
    return Optional.of(grant);
  }

  /** No Redis request or transfer spans a row lock. Recheck the exact local grant after I/O. */
  Optional<LeaseGrant> forTransfer(Source source, long epoch, RuntimeIdentity identity) {
    var key =
        CanonicalGameplayRegionRedisKeys.lease(
            source.tenantId(), source.gameInstanceId(), source.regionId());
    var grant = active.get(key);
    if (grant == null
        || !grant.fresh
        || grant.epoch != epoch
        || !grant.confirm(identity.serviceInstanceId())) {
      return Optional.empty();
    }
    return Optional.of(LeaseGrant.fromScheduler(source, epoch, identity, this, grant.token));
  }

  boolean isActive(LeaseGrant held) {
    return confirmed(held).isPresent();
  }

  /** Never carry a socket past the last proven lifetime, even during a delayed renewal. */
  public Optional<RegionOwner> registered(CommandRegion region) {
    var grant = active.get(key(region));
    if (grant == null || grant.retired || System.nanoTime() - grant.validUntil >= 0)
      return Optional.empty();
    return Optional.of(grant.installed);
  }

  /** Older generations require fresh SQL and Redis evidence before we acknowledge for them. */
  public boolean confirms(RegionOwner owner, String server) {
    var grant = active.get(key(owner.getRegion()));
    if (grant == null || !owner.equals(grant.installed)) return false;
    if (grant.confirm(server)) return true;
    grant.retire();
    return false;
  }

  private static String key(CommandRegion region) {
    return CanonicalGameplayRegionRedisKeys.lease(
        UUID.fromString(region.getTenantId()),
        UUID.fromString(region.getGameInstanceId()),
        UUID.fromString(region.getRegionId()));
  }

  long transferTtl(LeaseGrant held) {
    var grant = confirmed(held).orElseThrow(RegionalLeaseOwner::unavailable);
    if (!grant.fresh) throw unavailable();
    return grant.ttl;
  }

  private Optional<Grant> confirmed(LeaseGrant held) {
    return Optional.ofNullable(active.get(held.key()))
        .filter(g ->
            g.epoch == held.regionEpoch()
                && g.correlation().equals(held.tokenCorrelation())
                && g.confirm(held.ownerInstanceId()));
  }

  private final class Grant implements Lease {
    private final String token;
    private final String leaseKey;
    private final CommandRegion region;
    private final long epoch;
    private final long ttl;
    private final boolean fresh;
    private volatile RegionOwner installed;
    private volatile long validUntil;
    private volatile boolean retired;

    Grant(CommandRegion region, long epoch, long ttlMs, String token, boolean fresh) {
      this.region = region;
      this.fresh = fresh;
      this.token = token;
      var tenant = UUID.fromString(region.getTenantId());
      var instance = UUID.fromString(region.getGameInstanceId());
      var id = UUID.fromString(region.getRegionId());
      if (!tenant.toString().equals(region.getTenantId())
          || !instance.toString().equals(region.getGameInstanceId())
          || !id.toString().equals(region.getRegionId())) throw unavailable();
      leaseKey = CanonicalGameplayRegionRedisKeys.lease(tenant, instance, id);
      this.epoch = epoch;
      ttl = ttlMs;
    }

    @Override
    @SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "RegionOwner is an immutable protobuf message.")
    public synchronized void activated(RegionOwner owner) {
      if (retired
          || !region.equals(owner.getRegion())
          || epoch != owner.getRegionEpoch()
          || installed != null) {
        throw unavailable();
      }
      installed = owner;
      if (active.putIfAbsent(leaseKey, this) != null) throw unavailable();
    }

    @Override
    public synchronized void retire() {
      retired = true;
      active.remove(leaseKey, this);
    }

    boolean confirm(String server) {
      return !retired
          && recovery.active(installed, correlation(), server)
          && current()
          && active.get(leaseKey) == this;
    }

    @Override
    public String correlation() {
      return digest("SHA-256", token.getBytes(US_ASCII));
    }

    @Override
    public boolean current() {
      long started = System.nanoTime();
      long remaining = invoke(commands, "READ");
      validUntil = started + TimeUnit.MILLISECONDS.toNanos(remaining);
      return !retired
          && remaining > 0
          && System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(remaining);
    }

    @Override
    public boolean renew() {
      long started = System.nanoTime();
      if (retired || invoke(renewals, "RENEW") != 1) return false;
      validUntil = started + TimeUnit.MILLISECONDS.toNanos(ttl);
      return !retired && System.nanoTime() - validUntil < 0;
    }

    long invoke(StringRedisTemplate client, String action) {
      if (!role.isRunning()
          || TransactionSynchronizationManager.isActualTransactionActive()
          || TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable();
      var args = List.of(leaseKey, "gs_command_lease/v1", action, token, Long.toString(ttl));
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
                      return lua.evalSha(script.sha, ReturnType.INTEGER, 1, bytes);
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

    Script(RedisScriptDescriptor entry) throws IOException {
      var path = RegionalLeaseScriptContribution.PATH;
      var tag = RedisScriptDescriptor.HashTagDeclaration.REQUIRED;
      var keys =
          List.of(new RedisScriptDescriptor.KeySpec("regionLease", "tick-executor-lease:", tag));
      var arguments = List.of("schema", "action", "token", "leaseTtlMs");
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
