package net.firedevops.firemud.gamesession.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayAdmittedTeardownRepository.Work;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAdmittedRegionBindingRetireRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewCandidateClosureRedisScriptContribution;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Physical reads and removals that belong only to an admitted teardown. Every removal names the
 * exact ended generation and is read back, so repeating it after a lost reply is safe.
 */
final class CanonicalGameplayAdmittedTeardownRedisOwner {
  private static final String PRINCIPAL = "gamesession_coord_app";
  private static final int MAX_SCRIPT_BYTES = 16 * 1024;
  private static final long TIMEOUT_MILLIS = 5_000;

  private final RedisClient redis;
  private final RedisScriptCatalog scripts;
  private final CanonicalGameplayTenantGameplayTagRepository tags;

  CanonicalGameplayAdmittedTeardownRedisOwner(
      RedisClient redis,
      RedisScriptCatalog scripts,
      CanonicalGameplayTenantGameplayTagRepository tags) {
    this.redis = Objects.requireNonNull(redis);
    this.scripts = Objects.requireNonNull(scripts);
    this.tags = Objects.requireNonNull(tags);
  }

  /** The committed session bytes, needed once to bind the logout intent to that exact value. */
  byte[] readSession(Work work) {
    byte[] key =
        ascii(
            CanonicalGameplaySessionRedisKeys.session(
                tags.assignmentForRetainedCapacityExecution(work.transitionId()),
                work.candidate().bindingIdentity().bindingRef()));
    byte[] session = connected(commands -> await(commands.get(key)));
    if (session == null) throw unavailable(null);
    return session;
  }

  void retireAccountMember(Work work) {
    retireAccountMember(work.candidate().bindingIdentity().accountId(), work.accountMember());
  }

  @SuppressFBWarnings(
      value = "VA_PRIMITIVE_ARRAY_PASSED_TO_OBJECT_VARARG",
      justification = "SREM takes binary members, so the byte array is exactly one member.")
  void retireAccountMember(UUID accountId, String accountMember) {
    byte[] key = CanonicalGameplayAccountMemberRepairRedisOwner.accountKey(accountId);
    byte[] member = ascii(accountMember);
    fenceRetired(
        CanonicalGameplayAccountMemberRepairRedisOwner.retiredMembersKey(accountId), member);
    connected(commands -> await(commands.srem(key, member)));
    if (!Boolean.FALSE.equals(connected(commands -> await(commands.sismember(key, member))))) {
      throw unavailable(null);
    }
  }

  // Redis serializes this add with the entire projection script. An earlier projection is
  // removed below, a later one sees the fence. A crash between them leaves cleanup retryable.
  @SuppressFBWarnings(
      value = "VA_PRIMITIVE_ARRAY_PASSED_TO_OBJECT_VARARG",
      justification = "SADD takes exactly one binary member.")
  private void fenceRetired(byte[] key, byte[] member) {
    connected(commands -> await(commands.sadd(key, member)));
    if (!connected(
        commands ->
            Long.valueOf(-1L).equals(await(commands.pttl(key)))
                && Boolean.TRUE.equals(await(commands.sismember(key, member))))) {
      throw unavailable(null);
    }
  }

  void retireRegionBinding(Work work) {
    retireRegionBinding(
        work.candidate().bindingIdentity(),
        work.candidate().transition().bindingGeneration(),
        work.runtimeEntityId());
  }

  void retireRegionBinding(
      CanonicalGameplayBindingIdentity identity,
      BigInteger bindingGeneration,
      long runtimeEntityId) {
    byte[][] keys = {
      ascii(
          CanonicalGameplayRegionRedisKeys.sessionBinding(
              identity.tenantId(), identity.gameInstanceId(), identity.regionId(), runtimeEntityId))
    };
    byte[][] arguments = {ascii(identity.sessionId()), ascii(bindingGeneration.toString())};
    fenceRetired(
        ascii(
            CanonicalGameplayRegionRedisKeys.retiredSessionBindings(
                identity.tenantId(), identity.gameInstanceId(), identity.regionId())),
        ascii(runtimeEntityId + ":" + identity.sessionId() + ":" + bindingGeneration));
    // The second call is the readback: only absence or a later generation returns 2.
    runTwice(
        script(
            CanonicalGameplayAdmittedRegionBindingRetireRedisScriptContribution.SCRIPT_ID,
            CanonicalGameplayAdmittedRegionBindingRetireRedisScriptContribution.RESOURCE_PATH,
            1,
            2),
        keys,
        arguments);
  }

  /**
   * Replaces the exact installed candidate of one settled expired attempt, or its absence, with a
   * permanent fence and removes its session indexes. A create that is still in flight then finds
   * the fence. The settlement id takes the place of the abandonment id in the shared close script.
   */
  void closeSettledCandidate(
      UUID transitionId, UUID settlementId, CanonicalGameplayOriginalNewCandidate candidate) {
    var assignment = tags.assignmentForSettledAdmission(transitionId, settlementId);
    var identity = candidate.bindingIdentity();
    var ref = identity.bindingRef();
    byte[][] keys = {
      ascii(CanonicalGameplaySessionRedisKeys.session(assignment, ref)),
      ascii(CanonicalGameplaySessionRedisKeys.characterIndex(assignment, ref)),
      ascii(CanonicalGameplaySessionRedisKeys.accountTenantIndex(assignment, ref)),
      ascii(CanonicalGameplaySessionRedisKeys.tenantIndex(assignment, ref))
    };
    byte[][] arguments = {
      ascii(CanonicalGameplayOriginalNewCandidateClosureRedisOwner.PURPOSE),
      ascii(identity.tenantId().toString()),
      ascii(identity.accountId().toString()),
      ascii(identity.playableStateNamespaceId().toString()),
      ascii(identity.characterId().toString()),
      ascii(identity.gameInstanceId().toString()),
      ascii(identity.sessionId()),
      ascii(candidate.transition().bindingGeneration().toString()),
      ascii(assignment.tenantGameplayTag()),
      candidate.canonicalBytes(),
      ascii(settlementId.toString()),
      ascii(CanonicalGameplayOriginalNewCandidateClosureRedisOwner.candidateDigest(candidate))
    };
    var descriptor =
        new CanonicalGameplayOriginalNewCandidateClosureRedisScriptContribution()
            .descriptors()
            .iterator()
            .next();
    runTwice(script(descriptor.scriptId(), descriptor.resourcePath(), 4, 12), keys, arguments);
  }

  /** Both scripts return 1 for their one effect and 2 once it is in place. */
  private void runTwice(byte[] script, byte[][] keys, byte[][] arguments) {
    for (int call = 0; call < 2; call++) {
      Long result =
          connected(commands -> {
            String sha = await(commands.scriptLoad(script));
            return await(commands.<Long>evalsha(sha, ScriptOutputType.INTEGER, keys, arguments));
          });
      if (!Long.valueOf(2).equals(result) && !(call == 0 && Long.valueOf(1).equals(result))) {
        throw unavailable(null);
      }
    }
  }

  private byte[] script(String scriptId, String resourcePath, int keys, int arguments) {
    var descriptor = scripts.require(scriptId);
    if (!resourcePath.equals(descriptor.resourcePath())
        || !PRINCIPAL.equals(descriptor.principal())
        || descriptor.role() != RedisScriptDescriptor.RedisRole.COORDINATION
        || descriptor.keys().size() != keys
        || descriptor.arguments().size() != arguments) throw unavailable(null);
    try (var input = getClass().getClassLoader().getResourceAsStream(descriptor.resourcePath())) {
      if (input == null) throw unavailable(null);
      byte[] bytes = input.readNBytes(MAX_SCRIPT_BYTES + 1);
      if (bytes.length > MAX_SCRIPT_BYTES
          || !descriptor.sha256().equals(OriginalNewCapacityExecution.sha256(bytes))) {
        throw unavailable(null);
      }
      return bytes;
    } catch (IOException failure) {
      throw unavailable(failure);
    }
  }

  private <T> T connected(Function<RedisAsyncCommands<byte[], byte[]>, T> action) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable(null);
    try (var connection = redis.connect(ByteArrayCodec.INSTANCE)) {
      var commands = connection.async();
      if (!PRINCIPAL.equals(await(commands.aclWhoami()))) throw unavailable(null);
      return action.apply(commands);
    }
  }

  private static <T> T await(RedisFuture<T> future) {
    try {
      return future.get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw unavailable(interrupted);
    } catch (ExecutionException | TimeoutException failure) {
      future.cancel(true);
      throw unavailable(failure);
    }
  }

  private static byte[] ascii(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }

  private static IllegalStateException unavailable(Throwable cause) {
    return new IllegalStateException("Admitted teardown Redis state is unavailable", cause);
  }
}
