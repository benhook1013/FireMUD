package net.firedevops.firemud.accountservice.service.session;

import io.grpc.Deadline;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.protocol.CommandArgs;
import io.lettuce.core.protocol.ProtocolKeyword;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository.CommittedCandidateVerificationData;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository.PendingIntent;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationPendingIdentity;
import net.firedevops.firemud.accountservice.repository.AccountOriginalNewBoundGameplayIssuanceRepository.Genesis;
import net.firedevops.firemud.accountservice.service.AccountGenerationProjection;
import net.firedevops.firemud.accountservice.service.AccountGenerationProjectionRedisContract;
import net.firedevops.firemud.accountservice.service.session.AccountCoordinationPinnedConnectionProvider.AcknowledgementRequirements;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.HashTagDeclaration;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor.ScriptCategory;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationRegistryRecord;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Private, pinned-connection Account Coordination client for issuance and source projections.
 *
 * <p>The caller must supply an Account-private connection provider. Every operation independently
 * proves the live ACL identity with {@code ACL WHOAMI}; a caller-supplied label is not accepted.
 * This class is deliberately not Spring-wired. Endpoint/TLS/ACL provisioning remains an external
 * protected binding and is not established by this helper.
 */
public final class AccountGameplayDelegationRedisClient {
  public static final String INITIAL_LOGIN_DISPOSAL_SCRIPT_ID =
      "account.initial-gameplay-login-dispose.v1";

  /** Durable exact-token disposal, independent of expiry, signing keys and current authority. */
  public InitialLoginDisposalReceipt disposeInitialLogin(
      net.firedevops.firemud.accountservice.repository.AccountInitialGameplayLoginDisposalRepository
              .Intent
          intent) {
    Objects.requireNonNull(intent, "Durable initial LOGIN disposal intent required");
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || intent.tokenHash() == null
        || !TOKEN_HASH.matcher(intent.tokenHash()).matches()) throw unavailable();
    byte[] pending = intent.pendingBytes();
    byte[] tombstone = intent.tombstoneBytes();
    if (!boundedRegistryRecord(pending)
        || tombstone == null
        || tombstone.length == 0
        || tombstone.length > 4096) throw unavailable();
    var record = GameSessionAccountDelegationRegistryRecord.decode(pending, maxRecordBytes);
    if (!"pending".equals(record.state())
        || !intent.requestId().toString().equals(record.requestId())
        || !intent.tokenHash().equals(record.tokenHash())) throw unavailable();
    byte[] active = activeRecordBytes(record);
    RedisScriptDescriptor descriptor = scriptCatalog.require(INITIAL_LOGIN_DISPOSAL_SCRIPT_ID);
    if (!INITIAL_LOGIN_DISPOSAL_SCRIPT_ID.equals(descriptor.scriptId())
        || !"account-service".equals(descriptor.owner())
        || !REQUIRED_ACL_IDENTITY.equals(descriptor.principal())
        || descriptor.role() != RedisScriptDescriptor.RedisRole.COORDINATION
        || descriptor.category() != ScriptCategory.SESSION_CAS
        || !canonicalSharedDescriptorMetadata(descriptor)
        || !"redis/lua/account-initial-gameplay-login-dispose.lua".equals(descriptor.resourcePath())
        || descriptor.keys().size() != 1
        || !"tokenRecord".equals(descriptor.keys().getFirst().name())
        || !TOKEN_KEY_PREFIX.equals(descriptor.keys().getFirst().ownedPrefix())
        || descriptor.keys().getFirst().hashTagDeclaration() != HashTagDeclaration.NOT_REQUIRED
        || !argumentNames(descriptor)
            .equals(
                List.of(
                    "exactCanonicalPendingRecordUtf8",
                    "exactCanonicalActiveRecordUtf8",
                    "exactDisposalTombstoneUtf8"))) throw unavailable();
    byte[] source = readScriptSource(descriptor);
    if (!descriptor.sha256().equals(sha256(source))) throw unavailable();
    StatefulRedisConnection<byte[], byte[]> connection;
    try {
      connection = connectionProvider.openPinnedConnection();
    } catch (RuntimeException failure) {
      throw unavailable();
    }
    if (connection == null) throw unavailable();
    try {
      RedisCommands<byte[], byte[]> commands = requirePinnedCommands(connection);
      requireAccountAclIdentity(commands);
      String loaded = commands.scriptLoad(source);
      if (!sha1(source).equals(loaded)) throw unavailable();
      byte[] key = ascii(TOKEN_KEY_PREFIX + intent.tokenHash());
      Long outcome =
          commands.evalsha(
              loaded, ScriptOutputType.INTEGER, new byte[][] {key}, pending, active, tombstone);
      if (outcome == null || (outcome != 0L && outcome != 1L)) throw unavailable();
      Acknowledgement ack = requireDurabilityAcknowledgement(commands);
      if (!Arrays.equals(tombstone, commands.get(key))
          || !Long.valueOf(-1L).equals(commands.pttl(key))) throw unavailable();
      return new InitialLoginDisposalReceipt(
          intent.tokenHash(), sha256(tombstone), ack.localAofCount(), ack.replicaAofCount());
    } catch (RuntimeException failure) {
      throw unavailable();
    } finally {
      try {
        connection.close();
      } catch (RuntimeException failure) {
        throw unavailable();
      }
    }
  }

  /** Only the pinned mutation/ack/readback boundary constructs this receipt. */
  public static final class InitialLoginDisposalReceipt {
    private final String tokenHash;
    private final String tombstoneSha256;
    private final long localAofCount;
    private final long replicaAofCount;

    private InitialLoginDisposalReceipt(
        String tokenHash, String tombstoneSha256, long local, long replica) {
      this.tokenHash = tokenHash;
      this.tombstoneSha256 = tombstoneSha256;
      this.localAofCount = local;
      this.replicaAofCount = replica;
    }

    public String tokenHash() {
      return tokenHash;
    }

    public String tombstoneSha256() {
      return tombstoneSha256;
    }

    public long localAofCount() {
      return localAofCount;
    }

    public long replicaAofCount() {
      return replicaAofCount;
    }

    @Override
    public String toString() {
      return "InitialLoginDisposalReceipt[redacted]";
    }
  }

  public static final String SCRIPT_ID = "account.game-session-delegation-pending-register.v1";
  public static final String ISSUER_PROJECTION_SCRIPT_ID =
      "account.game-session-delegation-authority-project-issuer.v2";
  public static final String ACCOUNT_PROJECTION_SCRIPT_ID =
      AccountGenerationProjectionRedisContract.SCRIPT_ID;
  public static final String TENANT_PROJECTION_SCRIPT_ID =
      "account.selected-tenant-generation-projection.v1";
  public static final String MEMBERSHIP_PROJECTION_SCRIPT_ID =
      "account.selected-membership-generation-projection.v1";
  public static final String ACTIVE_TRANSITION_SCRIPT_ID =
      "account.game-session-delegation-activate-committed.v1";
  private static final String AUTHORITY_PROJECTION_SCRIPT_RESOURCE =
      "redis/lua/account-game-session-delegation-authority-project-v2.lua";
  private static final String ACTIVE_TRANSITION_SCRIPT_RESOURCE =
      "redis/lua/account-game-session-delegation-activate-committed.lua";
  public static final String TOKEN_KEY_PREFIX = "session:auth:token:";
  public static final String REQUIRED_ACL_IDENTITY = "account_coord_app";
  private static final int MAX_SCRIPT_SOURCE_BYTES = 32 * 1024;
  private static final long MAX_CLEANUP_MARGIN_MILLIS = 300_000L;
  private static final Pattern TOKEN_HASH = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern SHA1 = Pattern.compile("[0-9a-f]{40}");
  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
  private static final tools.jackson.databind.json.JsonMapper JSON =
      tools.jackson.databind.json.JsonMapper.builder().build();

  private final AccountCoordinationPinnedConnectionProvider connectionProvider;
  private final RedisScriptCatalog scriptCatalog;
  private final AcknowledgementRequirements acknowledgementRequirements;
  private final Clock clock;
  private final int maxRecordBytes;
  private final ClassLoader resourceClassLoader;
  private volatile SelectedProjectionScript selectedProjectionScript;

  public AccountGameplayDelegationRedisClient(
      AccountCoordinationPinnedConnectionProvider connectionProvider,
      RedisScriptCatalog scriptCatalog,
      AcknowledgementRequirements acknowledgementRequirements,
      Clock clock,
      int maxRecordBytes,
      ClassLoader resourceClassLoader) {
    this.connectionProvider =
        Objects.requireNonNull(
            connectionProvider, "Private Account Coordination provider is required");
    this.scriptCatalog = Objects.requireNonNull(scriptCatalog, "Redis script catalog is required");
    this.acknowledgementRequirements =
        Objects.requireNonNull(acknowledgementRequirements, "WAITAOF requirements are required");
    this.clock = Objects.requireNonNull(clock, "Account gameplay delegation clock is required");
    if (maxRecordBytes <= 0
        || maxRecordBytes > GameSessionAccountDelegationProfile.MAX_REGISTRY_RECORD_BYTES) {
      throw new IllegalArgumentException("Registry byte bound exceeds the finite profile ceiling");
    }
    this.maxRecordBytes = maxRecordBytes;
    this.resourceClassLoader =
        Objects.requireNonNull(resourceClassLoader, "Resource class loader is required");
  }

  /**
   * Registers or reasserts the exact pending record and acknowledges its write on one physical
   * connection. The absolute deadline is fixed by the Account caller and is never extended.
   */
  public PendingRegistrationReceipt registerPending(
      String tokenHash, byte[] canonicalRecordBytes, long absoluteExpiryMillis) {
    if (tokenHash == null || !TOKEN_HASH.matcher(tokenHash).matches()) {
      throw new IllegalArgumentException("Account token hash is malformed");
    }
    Objects.requireNonNull(canonicalRecordBytes, "Canonical pending record is required");
    if (canonicalRecordBytes.length == 0 || canonicalRecordBytes.length > maxRecordBytes) {
      throw new IllegalArgumentException("Pending registry record exceeds its finite byte bound");
    }
    if (absoluteExpiryMillis <= 0L) {
      throw new IllegalArgumentException("Pending registry absolute expiry is malformed");
    }
    byte[] recordBytes = canonicalRecordBytes.clone();
    GameSessionAccountDelegationRegistryRecord record =
        GameSessionAccountDelegationRegistryRecord.decode(recordBytes, maxRecordBytes);
    if (!"pending".equals(record.state()) || !tokenHash.equals(record.tokenHash())) {
      throw new IllegalArgumentException("Pending registry identity does not match its key");
    }
    long tokenExpiryMillis;
    try {
      tokenExpiryMillis = Math.multiplyExact(record.expiresAtEpochSecond(), 1000L);
    } catch (ArithmeticException ex) {
      throw new IllegalArgumentException("Pending token expiry cannot be represented");
    }
    long cleanupMarginMillis = absoluteExpiryMillis - tokenExpiryMillis;
    if (cleanupMarginMillis < 0L || cleanupMarginMillis > MAX_CLEANUP_MARGIN_MILLIS) {
      throw new IllegalArgumentException("Pending registry cleanup margin is outside its bound");
    }

    RedisScriptDescriptor descriptor = requirePendingDescriptor();
    byte[] scriptSource = readScriptSource(descriptor);
    if (!descriptor.sha256().equals(sha256(scriptSource))) {
      throw unavailable();
    }
    byte[] key = (TOKEN_KEY_PREFIX + tokenHash).getBytes(StandardCharsets.US_ASCII);
    byte[] deadline = Long.toString(absoluteExpiryMillis).getBytes(StandardCharsets.US_ASCII);

    final StatefulRedisConnection<byte[], byte[]> connection;
    try {
      connection = connectionProvider.openPinnedConnection();
    } catch (RuntimeException ex) {
      throw unavailable();
    }
    if (connection == null) throw unavailable();

    try {
      if (!connection.isOpen()) throw unavailable();
      ClientOptions clientOptions = connection.getOptions();
      if (clientOptions == null || clientOptions.isAutoReconnect()) {
        throw unavailable();
      }
      RedisCommands<byte[], byte[]> commands = connection.sync();
      requireAccountAclIdentity(commands);
      String loadedSha = commands.scriptLoad(scriptSource);
      if (loadedSha == null || !SHA1.matcher(loadedSha).matches()) throw unavailable();
      String expectedSha = sha1(scriptSource);
      if (!expectedSha.equals(loadedSha)) throw unavailable();

      Long result =
          commands.evalsha(
              loadedSha, ScriptOutputType.INTEGER, new byte[][] {key}, recordBytes, deadline);
      if (result == null || (result != 0L && result != 1L)) throw unavailable();

      Acknowledgement acknowledgement = requireDurabilityAcknowledgement(commands);

      byte[] readback = commands.get(key);
      Long observedExpiry = commands.pexpiretime(key);
      if (!Arrays.equals(recordBytes, readback)
          || observedExpiry == null
          || observedExpiry.longValue() != absoluteExpiryMillis) {
        throw unavailable();
      }
      GameSessionAccountDelegationRegistryRecord verified =
          GameSessionAccountDelegationRegistryRecord.decode(readback, maxRecordBytes);
      if (!"pending".equals(verified.state()) || !tokenHash.equals(verified.tokenHash())) {
        throw unavailable();
      }
      return new PendingRegistrationReceipt(
          verified,
          sha256(recordBytes),
          absoluteExpiryMillis,
          result == 1L
              ? PendingRegistrationOutcome.CREATED
              : PendingRegistrationOutcome.EXACT_RETRY,
          acknowledgement.localAofCount(),
          acknowledgement.replicaAofCount());
    } catch (RuntimeException ex) {
      if (ex instanceof AccountCoordinationRedisException) throw ex;
      throw unavailable();
    } finally {
      try {
        connection.close();
      } catch (RuntimeException ex) {
        throw unavailable();
      }
    }
  }

  /**
   * Applies the exact PENDING-to-ACTIVE Redis projection transition only when supplied the
   * repository's typed, current COMMITTED-candidate readback. This helper is deliberately not wired
   * to Authenticate, response recovery, or a runtime token validator. Its receipt proves only the
   * observed Redis transition and the immutable owner facts supplied for this call; it does not
   * establish freshness through a later response or player-admission decision.
   */
  public ActiveRegistrationReceipt activateCommittedPending(
      PendingRegistrationReceipt pendingReceipt,
      CommittedCandidateVerificationData committedCandidate) {
    Objects.requireNonNull(pendingReceipt, "Pinned pending-registration receipt is required");
    Objects.requireNonNull(
        committedCandidate, "Repository-produced COMMITTED candidate evidence is required");
    requireOwnerReceiptCorrespondence(pendingReceipt, committedCandidate);

    RedisScriptDescriptor descriptor = requireActiveTransitionDescriptor();
    byte[] scriptSource = readScriptSource(descriptor);
    if (!descriptor.sha256().equals(sha256(scriptSource))) throw unavailable();

    byte[] key = ascii(pendingReceipt.tokenKey());
    byte[] deadline =
        Long.toString(pendingReceipt.absoluteExpiryMillis()).getBytes(StandardCharsets.US_ASCII);
    final StatefulRedisConnection<byte[], byte[]> connection;
    try {
      connection = connectionProvider.openPinnedConnection();
    } catch (RuntimeException ex) {
      throw unavailable();
    }
    if (connection == null) throw unavailable();

    try {
      RedisCommands<byte[], byte[]> commands = requirePinnedCommands(connection);
      requireAccountAclIdentity(commands);
      String loadedSha = commands.scriptLoad(scriptSource);
      if (loadedSha == null
          || !SHA1.matcher(loadedSha).matches()
          || !sha1(scriptSource).equals(loadedSha)) {
        throw unavailable();
      }

      byte[] pendingBytes = commands.get(key);
      Long observedExpiry = commands.pexpiretime(key);
      if (!boundedRegistryRecord(pendingBytes)
          || observedExpiry == null
          || observedExpiry.longValue() != pendingReceipt.absoluteExpiryMillis()) {
        throw unavailable();
      }
      GameSessionAccountDelegationRegistryRecord observedRecord =
          GameSessionAccountDelegationRegistryRecord.decode(pendingBytes, maxRecordBytes);
      final GameSessionAccountDelegationRegistryRecord pendingRecord;
      final byte[] exactPendingBytes;
      final byte[] activeBytes;
      if ("pending".equals(observedRecord.state()) && observedRecord.registryVersion() == 1L) {
        pendingRecord = observedRecord;
        exactPendingBytes = pendingBytes;
        requirePendingMatchesOwner(
            pendingRecord, exactPendingBytes, pendingReceipt, committedCandidate);
        activeBytes = activeRecordBytes(pendingRecord);
      } else if ("active".equals(observedRecord.state())
          && observedRecord.registryVersion() == 2L) {
        activeBytes = pendingBytes;
        exactPendingBytes = pendingRecordBytes(observedRecord);
        pendingRecord =
            GameSessionAccountDelegationRegistryRecord.decode(exactPendingBytes, maxRecordBytes);
        requirePendingMatchesOwner(
            pendingRecord, exactPendingBytes, pendingReceipt, committedCandidate);
        if (!Arrays.equals(activeRecordBytes(pendingRecord), activeBytes)) throw unavailable();
      } else {
        throw unavailable();
      }
      GameSessionAccountDelegationRegistryRecord expectedActive =
          GameSessionAccountDelegationRegistryRecord.decode(activeBytes, maxRecordBytes);
      if (!"active".equals(expectedActive.state())
          || expectedActive.registryVersion() != 2L
          || !expectedActive.tokenHash().equals(committedCandidate.tokenSha256())) {
        throw unavailable();
      }

      Long result =
          commands.evalsha(
              loadedSha,
              ScriptOutputType.INTEGER,
              new byte[][] {key},
              exactPendingBytes,
              activeBytes,
              deadline);
      if (result == null || (result != 0L && result != 1L)) throw unavailable();
      Acknowledgement acknowledgement = requireDurabilityAcknowledgement(commands);

      byte[] activeReadback = commands.get(key);
      Long activeExpiry = commands.pexpiretime(key);
      if (!Arrays.equals(activeBytes, activeReadback)
          || activeExpiry == null
          || activeExpiry.longValue() != pendingReceipt.absoluteExpiryMillis()) {
        throw unavailable();
      }
      GameSessionAccountDelegationRegistryRecord verifiedActive =
          GameSessionAccountDelegationRegistryRecord.decode(activeReadback, maxRecordBytes);
      if (!"active".equals(verifiedActive.state())
          || verifiedActive.registryVersion() != 2L
          || !verifiedActive.tokenHash().equals(committedCandidate.tokenSha256())) {
        throw unavailable();
      }
      return new ActiveRegistrationReceipt(
          verifiedActive,
          sha256(activeReadback),
          committedCandidate.commitProofSha256(),
          pendingReceipt.absoluteExpiryMillis(),
          result == 1L
              ? ActiveRegistrationOutcome.ACTIVATED
              : ActiveRegistrationOutcome.EXACT_RETRY,
          acknowledgement.localAofCount(),
          acknowledgement.replicaAofCount());
    } catch (RuntimeException ex) {
      if (ex instanceof AccountCoordinationRedisException) throw ex;
      throw unavailable();
    } finally {
      try {
        connection.close();
      } catch (RuntimeException ex) {
        throw unavailable();
      }
    }
  }

  /**
   * Recovers the original exact registration receipt from repository-validated COMMITTED proof,
   * then performs the same fenced pending-to-active CAS. The observed Redis deadline is compared to
   * the immutable SQL proof; it is never used to manufacture or extend that deadline.
   */
  ActiveRegistrationReceipt activateCommittedCandidate(
      CommittedCandidateVerificationData committedCandidate) {
    Objects.requireNonNull(
        committedCandidate, "Repository-produced COMMITTED candidate evidence is required");
    PendingRegistrationReceipt registration = readCommittedRegistrationReceipt(committedCandidate);
    return activateCommittedPending(registration, committedCandidate);
  }

  private PendingRegistrationReceipt readCommittedRegistrationReceipt(
      CommittedCandidateVerificationData committedCandidate) {
    String tokenHash = committedCandidate.tokenSha256();
    if (tokenHash == null || !TOKEN_HASH.matcher(tokenHash).matches()) throw unavailable();
    byte[] key = ascii(TOKEN_KEY_PREFIX + tokenHash);
    final StatefulRedisConnection<byte[], byte[]> connection;
    try {
      connection = connectionProvider.openPinnedConnection();
    } catch (RuntimeException ex) {
      throw unavailable();
    }
    if (connection == null) throw unavailable();

    try {
      if (!connection.isOpen()) throw unavailable();
      ClientOptions clientOptions = connection.getOptions();
      if (clientOptions == null || clientOptions.isAutoReconnect()) throw unavailable();
      RedisCommands<byte[], byte[]> commands = connection.sync();
      requireAccountAclIdentity(commands);
      byte[] currentBytes = commands.get(key);
      Long observedExpiry = commands.pexpiretime(key);
      if (!boundedRegistryRecord(currentBytes)
          || observedExpiry == null
          || observedExpiry.longValue() != committedCandidate.registryAbsoluteExpiryMillis()) {
        throw unavailable();
      }
      GameSessionAccountDelegationRegistryRecord currentRecord =
          GameSessionAccountDelegationRegistryRecord.decode(currentBytes, maxRecordBytes);
      final byte[] exactPendingBytes;
      final GameSessionAccountDelegationRegistryRecord pendingRecord;
      if ("pending".equals(currentRecord.state()) && currentRecord.registryVersion() == 1L) {
        exactPendingBytes = currentBytes;
        pendingRecord = currentRecord;
      } else if ("active".equals(currentRecord.state()) && currentRecord.registryVersion() == 2L) {
        exactPendingBytes = pendingRecordBytes(currentRecord);
        pendingRecord =
            GameSessionAccountDelegationRegistryRecord.decode(exactPendingBytes, maxRecordBytes);
      } else {
        throw unavailable();
      }
      if (!committedCandidate.canonicalRegistryRecordSha256().equals(sha256(exactPendingBytes))) {
        throw unavailable();
      }
      PendingRegistrationReceipt reconstructed =
          new PendingRegistrationReceipt(
              pendingRecord,
              committedCandidate.canonicalRegistryRecordSha256(),
              committedCandidate.registryAbsoluteExpiryMillis(),
              committedCandidate.registrationOutcome(),
              committedCandidate.registrationLocalAofCount(),
              committedCandidate.registrationReplicaAofCount());
      requireOwnerReceiptCorrespondence(reconstructed, committedCandidate);
      requirePendingMatchesOwner(
          pendingRecord, exactPendingBytes, reconstructed, committedCandidate);
      return reconstructed;
    } catch (RuntimeException ex) {
      if (ex instanceof AccountCoordinationRedisException) throw ex;
      throw unavailable();
    } finally {
      try {
        connection.close();
      } catch (RuntimeException ex) {
        throw unavailable();
      }
    }
  }

  /**
   * Advances the two canonical Account authority projections on one private pinned connection. Each
   * key uses a one-key script because issuer and Account keys intentionally have different Redis
   * Cluster slots. No result is successful until one WAITAOF and exact byte readback of both
   * projections completes on that same connection.
   */
  public ProjectionPublicationOutcome publishAuthorityProjections(
      java.util.UUID accountId, byte[] issuerProjectionBytes, byte[] accountProjectionBytes) {
    return publishProjections(accountId, issuerProjectionBytes, accountProjectionBytes, null, null);
  }

  public ProjectionPublicationOutcome publishSelectedAuthorityProjections(
      java.util.UUID accountId, java.util.UUID tenantId, byte[][] values) {
    if (TransactionSynchronizationManager.isActualTransactionActive() || tenantId == null)
      throw unavailable();
    if (values == null || values.length != 4) throw unavailable();
    AccountSelectedGameplayAuthorityProjection.decode(values[2], null, tenantId);
    AccountSelectedGameplayAuthorityProjection.decode(values[3], accountId, tenantId);
    return publishProjections(
        accountId, values[0], values[1], tenantId, new byte[][] {values[2], values[3]});
  }

  /** CASes exactly one retained selected-source event against its actual predecessor. */
  public ProjectionPublicationOutcome publishSelectedAuthorityEvent(
      java.util.UUID accountId,
      java.util.UUID tenantId,
      boolean tenantProjection,
      byte[] priorProjectionBytes,
      byte[] candidateProjectionBytes) {
    return publishSelectedAuthorityEventPage(
        accountId,
        tenantId,
        tenantProjection,
        priorProjectionBytes,
        java.util.Collections.singletonList(candidateProjectionBytes));
  }

  /**
   * Validates and applies one contiguous retained-event page on one pinned connection. Each event
   * still executes its own predecessor CAS in order; durability and exact readback are acknowledged
   * once for the page's final head.
   */
  public ProjectionPublicationOutcome publishSelectedAuthorityEventPage(
      java.util.UUID accountId,
      java.util.UUID tenantId,
      boolean tenantProjection,
      byte[] priorProjectionBytes,
      List<byte[]> candidateProjectionBytes) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
    requireCanonicalAccountUuid(accountId);
    requireCanonicalAccountUuid(tenantId);
    if (candidateProjectionBytes == null) throw unavailable();
    int candidateCount = candidateProjectionBytes.size();
    if (candidateCount <= 0
        || candidateCount > AccountAuthorityOutboxRepository.MAX_EVENT_HISTORY_PAGE_SIZE
        || (priorProjectionBytes != null
            && (priorProjectionBytes.length == 0
                || priorProjectionBytes.length
                    > AccountGameplayDelegationAuthorityProjection.MAX_PROJECTION_BYTES))) {
      throw unavailable();
    }
    final List<byte[]> candidates = new ArrayList<>(candidateCount);
    final List<AccountSelectedGameplayAuthorityProjection> decodedCandidates =
        new ArrayList<>(candidateCount);
    AccountSelectedGameplayAuthorityProjection prior;
    byte[] priorBytes = priorProjectionBytes == null ? null : priorProjectionBytes.clone();
    try {
      prior =
          priorBytes == null
              ? null
              : AccountSelectedGameplayAuthorityProjection.decode(
                  priorBytes, tenantProjection ? null : accountId, tenantId);
      String expectedKey =
          tenantProjection
              ? AccountSelectedGameplayAuthorityProjection.TENANT_PREFIX + tenantId
              : AccountSelectedGameplayAuthorityProjection.MEMBERSHIP_PREFIX
                  + accountId
                  + ":"
                  + tenantId;
      if (prior != null && !expectedKey.equals(prior.key())) throw unavailable();
      for (int index = 0; index < candidateCount; index++) {
        if (candidates.size() >= AccountAuthorityOutboxRepository.MAX_EVENT_HISTORY_PAGE_SIZE)
          throw unavailable();
        byte[] suppliedCandidate = candidateProjectionBytes.get(index);
        if (suppliedCandidate == null
            || suppliedCandidate.length == 0
            || suppliedCandidate.length
                > AccountGameplayDelegationAuthorityProjection.MAX_PROJECTION_BYTES) {
          throw unavailable();
        }
        byte[] candidateBytes = suppliedCandidate.clone();
        AccountSelectedGameplayAuthorityProjection candidate =
            AccountSelectedGameplayAuthorityProjection.decode(
                candidateBytes, tenantProjection ? null : accountId, tenantId);
        if (!expectedKey.equals(candidate.key())) throw unavailable();
        boolean exactSingleRetry =
            candidateCount == 1 && prior != null && Arrays.equals(candidateBytes, priorBytes);
        if (prior != null
            && !exactSingleRetry
            && !candidate.sequence().equals(prior.sequence().add(BigInteger.ONE))) {
          throw unavailable();
        }
        candidate.requireSuccessorOf(prior);
        candidates.add(candidateBytes);
        decodedCandidates.add(candidate);
        prior = candidate;
      }
      if (candidates.size() != candidateCount || candidateProjectionBytes.size() != candidateCount)
        throw unavailable();
    } catch (RuntimeException invalidProjectionOrHistory) {
      throw unavailable();
    }
    SelectedProjectionScript selectedScript = selectedProjectionScript(tenantProjection);
    byte[] scriptSource = selectedScript.source().clone();
    final StatefulRedisConnection<byte[], byte[]> connection;
    try {
      connection = connectionProvider.openPinnedConnection();
    } catch (RuntimeException ex) {
      throw unavailable();
    }
    if (connection == null) throw unavailable();
    try {
      RedisCommands<byte[], byte[]> commands = requirePinnedCommands(connection);
      requireAccountAclIdentity(commands);
      String loadedSha = commands.scriptLoad(scriptSource);
      if (loadedSha == null
          || !SHA1.matcher(loadedSha).matches()
          || !selectedScript.redisSha1().equals(loadedSha)) throw unavailable();
      boolean exactRetry = true;
      AccountSelectedGameplayAuthorityProjection predecessor =
          priorBytes == null
              ? null
              : AccountSelectedGameplayAuthorityProjection.decode(
                  priorBytes, tenantProjection ? null : accountId, tenantId);
      byte[] predecessorBytes = priorBytes;
      for (int index = 0; index < decodedCandidates.size(); index++) {
        AccountSelectedGameplayAuthorityProjection candidate = decodedCandidates.get(index);
        byte[] key = ascii(candidate.key());
        Long result =
            commands.evalsha(
                loadedSha,
                ScriptOutputType.INTEGER,
                new byte[][] {key},
                ascii(predecessor == null ? "ABSENT" : "PRESENT"),
                predecessorBytes == null ? new byte[0] : predecessorBytes,
                candidates.get(index));
        requireProjectionResult(result);
        exactRetry &= result == 0L;
        predecessor = candidate;
        predecessorBytes = candidates.get(index);
      }
      requireDurabilityAcknowledgement(commands);
      AccountSelectedGameplayAuthorityProjection finalCandidate = decodedCandidates.getLast();
      byte[] finalCandidateBytes = candidates.getLast();
      byte[] key = ascii(finalCandidate.key());
      byte[] readback = commands.get(key);
      if (!Arrays.equals(finalCandidateBytes, readback)
          || !Long.valueOf(-1L).equals(commands.pttl(key))) throw unavailable();
      AccountSelectedGameplayAuthorityProjection.decode(
          readback, tenantProjection ? null : accountId, tenantId);
      return exactRetry
          ? ProjectionPublicationOutcome.EXACT_RETRY
          : ProjectionPublicationOutcome.PUBLISHED;
    } catch (RuntimeException ex) {
      if (ex instanceof AccountCoordinationRedisException) throw ex;
      throw unavailable();
    } finally {
      try {
        connection.close();
      } catch (RuntimeException ex) {
        throw unavailable();
      }
    }
  }

  private ProjectionPublicationOutcome publishProjections(
      java.util.UUID accountId,
      byte[] issuerProjectionBytes,
      byte[] accountProjectionBytes,
      java.util.UUID tenantId,
      byte[][] selected) {
    Objects.requireNonNull(accountId, "Account UUID is required");
    AccountGameplayDelegationAuthorityProjection.ProjectionValue issuer =
        AccountGameplayDelegationAuthorityProjection.ProjectionValue.decode(
            issuerProjectionBytes, "issuer", GameSessionAccountDelegationProfile.ISSUER);
    AccountGameplayDelegationAuthorityProjection.ProjectionValue account =
        AccountGameplayDelegationAuthorityProjection.ProjectionValue.decode(
            accountProjectionBytes, "account", accountId.toString());
    String issuerKeyName =
        AccountGameplayDelegationAuthorityProjection.ISSUER_KEY_PREFIX + issuer.scopeId();
    String accountKeyName =
        AccountGameplayDelegationAuthorityProjection.ACCOUNT_KEY_PREFIX + account.scopeId();
    if (!"issuer".equals(issuer.scope())
        || !GameSessionAccountDelegationProfile.ISSUER.equals(issuer.scopeId())
        || !(AccountGameplayDelegationAuthorityProjection.ISSUER_KEY_PREFIX
                + GameSessionAccountDelegationProfile.ISSUER)
            .equals(issuerKeyName)
        || !"account".equals(account.scope())
        || !accountId.toString().equals(account.scopeId())
        || !(AccountGameplayDelegationAuthorityProjection.ACCOUNT_KEY_PREFIX + accountId)
            .equals(accountKeyName)) {
      throw unavailable();
    }
    byte[] issuerKey = ascii(issuerKeyName);
    byte[] accountKey = ascii(accountKeyName);

    RedisScriptDescriptor issuerDescriptor = requireIssuerProjectionDescriptor();
    RedisScriptDescriptor accountDescriptor = requireCanonicalAccountProjectionDescriptor();
    byte[] scriptSource = readScriptSource(issuerDescriptor);
    byte[] accountScriptSource = readScriptSource(accountDescriptor);
    if (!issuerDescriptor.sha256().equals(sha256(scriptSource))
        || !accountDescriptor.sha256().equals(sha256(accountScriptSource))) {
      throw unavailable();
    }
    final StatefulRedisConnection<byte[], byte[]> connection;
    try {
      connection = connectionProvider.openPinnedConnection();
    } catch (RuntimeException ex) {
      throw unavailable();
    }
    if (connection == null) throw unavailable();

    try {
      RedisCommands<byte[], byte[]> commands = requirePinnedCommands(connection);
      requireAccountAclIdentity(commands);
      Long issuerResult =
          applyIssuerProjection(commands, issuerKey, issuerProjectionBytes, scriptSource);
      String accountSha = commands.scriptLoad(accountScriptSource);
      if (accountSha == null || !sha1(accountScriptSource).equals(accountSha)) throw unavailable();
      byte[] priorAccountBytes = commands.get(accountKey);
      if (priorAccountBytes != null) {
        AccountGameplayDelegationAuthorityProjection.ProjectionValue.decode(
            priorAccountBytes, "account", accountId.toString());
        AccountGenerationProjection incoming =
            AccountGenerationProjection.parse(
                new String(accountProjectionBytes, StandardCharsets.UTF_8));
        AccountGenerationProjection stored =
            AccountGenerationProjection.parse(
                new String(priorAccountBytes, StandardCharsets.UTF_8));
        if (incoming.generationValue().compareTo(stored.generationValue()) < 0
            || incoming.sourceVersionValue().compareTo(stored.sourceVersionValue()) < 0
            || incoming.outboxSequenceValue().compareTo(stored.outboxSequenceValue()) < 0
            || (incoming.outboxSequenceValue().equals(stored.outboxSequenceValue())
                && !incoming.equals(stored))) throw unavailable();
      }
      boolean exactAccount = Arrays.equals(priorAccountBytes, accountProjectionBytes);
      Long accountResult =
          commands.evalsha(
              accountSha,
              ScriptOutputType.INTEGER,
              new byte[][] {accountKey},
              ascii(priorAccountBytes == null ? "ABSENT" : exactAccount ? "VERIFY" : "PRESENT"),
              priorAccountBytes == null ? new byte[0] : priorAccountBytes,
              exactAccount ? new byte[0] : accountProjectionBytes);
      requireProjectionResult(accountResult);
      boolean selectedReplay = true;
      if (selected != null) {
        for (int index = 0; index < 2; index++) {
          var value =
              AccountSelectedGameplayAuthorityProjection.decode(
                  selected[index], index == 0 ? null : accountId, tenantId);
          var descriptor = requireSelectedProjectionDescriptor(index == 0);
          byte[] selectedScript = readScriptSource(descriptor);
          if (!descriptor.sha256().equals(sha256(selectedScript))) throw unavailable();
          String selectedSha = commands.scriptLoad(selectedScript);
          if (!sha1(selectedScript).equals(selectedSha)) throw unavailable();
          byte[] key = ascii(value.key());
          byte[] prior = commands.get(key);
          value.requireSuccessorOf(
              prior == null
                  ? null
                  : AccountSelectedGameplayAuthorityProjection.decode(
                      prior, index == 0 ? null : accountId, tenantId));
          boolean exact = Arrays.equals(prior, selected[index]);
          Long result =
              commands.evalsha(
                  selectedSha,
                  ScriptOutputType.INTEGER,
                  new byte[][] {key},
                  ascii(prior == null ? "ABSENT" : exact ? "VERIFY" : "PRESENT"),
                  prior == null ? new byte[0] : prior,
                  exact ? new byte[0] : selected[index]);
          requireProjectionResult(result);
          selectedReplay &= result == 0L;
        }
      }
      requireDurabilityAcknowledgement(commands);
      byte[] issuerReadback = commands.get(issuerKey);
      byte[] accountReadback = commands.get(accountKey);
      if (!Arrays.equals(issuerProjectionBytes, issuerReadback)
          || !Arrays.equals(accountProjectionBytes, accountReadback)
          || !Long.valueOf(-1L).equals(commands.pttl(issuerKey))
          || !Long.valueOf(-1L).equals(commands.pttl(accountKey))) {
        throw unavailable();
      }
      AccountGameplayDelegationAuthorityProjection.ProjectionValue.decode(
          issuerReadback, "issuer", GameSessionAccountDelegationProfile.ISSUER);
      AccountGameplayDelegationAuthorityProjection.ProjectionValue.decode(
          accountReadback, "account", accountId.toString());
      if (selected != null) {
        for (int index = 0; index < 2; index++) {
          var value =
              AccountSelectedGameplayAuthorityProjection.decode(
                  selected[index], index == 0 ? null : accountId, tenantId);
          if (!Arrays.equals(selected[index], commands.get(ascii(value.key())))
              || !Long.valueOf(-1L).equals(commands.pttl(ascii(value.key())))) throw unavailable();
        }
      }
      return issuerResult == 0L && accountResult == 0L && selectedReplay
          ? ProjectionPublicationOutcome.EXACT_RETRY
          : ProjectionPublicationOutcome.PUBLISHED;
    } catch (RuntimeException ex) {
      if (ex instanceof AccountCoordinationRedisException) throw ex;
      throw unavailable();
    } finally {
      try {
        connection.close();
      } catch (RuntimeException ex) {
        throw unavailable();
      }
    }
  }

  /** Reads both exact canonical authority keys over one role-checked pinned connection. */
  public byte[][] readAuthorityProjections(java.util.UUID accountId) {
    return readProjections(accountId, null);
  }

  public byte[][] readSelectedAuthorityProjections(
      java.util.UUID accountId, java.util.UUID tenantId) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
    Objects.requireNonNull(tenantId, "Selected tenant UUID is required");
    return readProjections(accountId, tenantId);
  }

  /**
   * Reads the exact current selected heads; absence is permitted only for replay from sequence 1.
   */
  public byte[][] readSelectedAuthorityHeads(java.util.UUID accountId, java.util.UUID tenantId) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
    requireCanonicalAccountUuid(accountId);
    requireCanonicalAccountUuid(tenantId);
    final StatefulRedisConnection<byte[], byte[]> connection;
    try {
      connection = connectionProvider.openPinnedConnection();
    } catch (RuntimeException ex) {
      throw unavailable();
    }
    if (connection == null) throw unavailable();
    try {
      RedisCommands<byte[], byte[]> commands = requirePinnedCommands(connection);
      requireAccountAclIdentity(commands);
      byte[] tenantKey = ascii(AccountSelectedGameplayAuthorityProjection.TENANT_PREFIX + tenantId);
      byte[] membershipKey =
          ascii(
              AccountSelectedGameplayAuthorityProjection.MEMBERSHIP_PREFIX
                  + accountId
                  + ":"
                  + tenantId);
      byte[] tenant = commands.get(tenantKey);
      byte[] membership = commands.get(membershipKey);
      validateSelectedHead(tenant, tenantKey, null, tenantId, commands);
      validateSelectedHead(membership, membershipKey, accountId, tenantId, commands);
      return new byte[][] {tenant, membership};
    } catch (RuntimeException ex) {
      if (ex instanceof AccountCoordinationRedisException) throw ex;
      throw unavailable();
    } finally {
      try {
        connection.close();
      } catch (RuntimeException ex) {
        throw unavailable();
      }
    }
  }

  private static void validateSelectedHead(
      byte[] value,
      byte[] key,
      java.util.UUID accountId,
      java.util.UUID tenantId,
      RedisCommands<byte[], byte[]> commands) {
    if (value == null) return;
    if (value.length == 0
        || value.length > AccountGameplayDelegationAuthorityProjection.MAX_PROJECTION_BYTES
        || !Long.valueOf(-1L).equals(commands.pttl(key))) throw unavailable();
    AccountSelectedGameplayAuthorityProjection projection =
        AccountSelectedGameplayAuthorityProjection.decode(value, accountId, tenantId);
    if (!Arrays.equals(ascii(projection.key()), key)) throw unavailable();
  }

  private byte[][] readProjections(java.util.UUID accountId, java.util.UUID tenantId) {
    Objects.requireNonNull(accountId, "Account UUID is required");
    if (accountId.equals(new java.util.UUID(0L, 0L))
        || accountId.version() != 4
        || accountId.variant() != 2) {
      throw new IllegalArgumentException("Canonical Account UUID is required");
    }
    final StatefulRedisConnection<byte[], byte[]> connection;
    try {
      connection = connectionProvider.openPinnedConnection();
    } catch (RuntimeException ex) {
      throw unavailable();
    }
    if (connection == null) throw unavailable();
    try {
      RedisCommands<byte[], byte[]> commands = requirePinnedCommands(connection);
      requireAccountAclIdentity(commands);
      byte[] issuerKey =
          ascii(
              AccountGameplayDelegationAuthorityProjection.ISSUER_KEY_PREFIX
                  + GameSessionAccountDelegationProfile.ISSUER);
      byte[] accountKey =
          ascii(AccountGameplayDelegationAuthorityProjection.ACCOUNT_KEY_PREFIX + accountId);
      byte[] issuer = commands.get(issuerKey);
      byte[] account = commands.get(accountKey);
      if (!boundedProjection(issuer)
          || !boundedProjection(account)
          || !Long.valueOf(-1L).equals(commands.pttl(issuerKey))
          || !Long.valueOf(-1L).equals(commands.pttl(accountKey))) {
        throw unavailable();
      }
      AccountGameplayDelegationAuthorityProjection.ProjectionValue.decode(
          issuer, "issuer", GameSessionAccountDelegationProfile.ISSUER);
      AccountGameplayDelegationAuthorityProjection.ProjectionValue.decode(
          account, "account", accountId.toString());
      if (tenantId != null) {
        byte[] tenantKey =
            ascii(AccountSelectedGameplayAuthorityProjection.TENANT_PREFIX + tenantId);
        byte[] membershipKey =
            ascii(
                AccountSelectedGameplayAuthorityProjection.MEMBERSHIP_PREFIX
                    + accountId
                    + ":"
                    + tenantId);
        byte[] tenant = commands.get(tenantKey);
        byte[] membership = commands.get(membershipKey);
        AccountSelectedGameplayAuthorityProjection.decode(tenant, null, tenantId);
        AccountSelectedGameplayAuthorityProjection.decode(membership, accountId, tenantId);
        if (!Long.valueOf(-1L).equals(commands.pttl(tenantKey))
            || !Long.valueOf(-1L).equals(commands.pttl(membershipKey))) throw unavailable();
        return new byte[][] {issuer.clone(), account.clone(), tenant.clone(), membership.clone()};
      }
      return new byte[][] {issuer.clone(), account.clone()};
    } catch (RuntimeException ex) {
      if (ex instanceof AccountCoordinationRedisException) throw ex;
      throw unavailable();
    } finally {
      try {
        connection.close();
      } catch (RuntimeException ex) {
        throw unavailable();
      }
    }
  }

  /** Pure exact PENDING observation; no script, WAITAOF, registration, activation or renewal. */
  public void requirePendingRecord(String tokenHash, byte[] expected, long expectedAbsoluteExpiry) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || tokenHash == null
        || !TOKEN_HASH.matcher(tokenHash).matches()
        || !boundedRegistryRecord(expected)
        || expectedAbsoluteExpiry <= clock.millis()) throw unavailable();
    try (var connection = connectionProvider.openPinnedConnection()) {
      if (connection == null) throw unavailable();
      var commands = requirePinnedCommands(connection);
      requireAccountAclIdentity(commands);
      byte[] key = ascii(TOKEN_KEY_PREFIX + tokenHash);
      if (!"string".equals(commands.type(key))) throw unavailable();
      byte[] actual = commands.get(key);
      Long ttl = commands.pttl(key);
      if (!Arrays.equals(actual, expected)
          || !Long.valueOf(expectedAbsoluteExpiry).equals(commands.pexpiretime(key))
          || ttl == null
          || ttl <= 0) throw unavailable();
      var record = GameSessionAccountDelegationRegistryRecord.decode(actual, maxRecordBytes);
      if (!"pending".equals(record.state())
          || !tokenHash.equals(record.tokenHash())
          || record.expiresAtEpochSecond() <= clock.instant().getEpochSecond()
          || !Arrays.equals(actual, commands.get(key))
          || !Long.valueOf(expectedAbsoluteExpiry).equals(commands.pexpiretime(key)))
        throw unavailable();
    } catch (RuntimeException rejected) {
      throw unavailable();
    }
  }

  /**
   * Reads one ACTIVE token record through Account's pinned, role-checked coordination connection.
   * The returned value is deliberately metadata-only; callers must still compare it with the
   * current committed Account issuance and verify the JWT signature/profile independently.
   */
  public ActiveRegistryReadback readActiveRecord(String tokenHash) {
    return readActiveRecord(tokenHash, null);
  }

  private ActiveRegistryReadback readActiveRecord(String tokenHash, Deadline deadline) {
    if (tokenHash == null || !TOKEN_HASH.matcher(tokenHash).matches()) {
      throw new IllegalArgumentException("Account token hash is malformed");
    }
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw unavailable();
    }

    var budget = deadline == null ? null : new AccountLineageRedisReadBudget(deadline);
    final StatefulRedisConnection<byte[], byte[]> connection;
    try {
      connection =
          budget == null
              ? connectionProvider.openPinnedConnection()
              : budget.await(
                  () -> connectionProvider.openPinnedConnectionAsync(budget.remaining()),
                  StatefulRedisConnection::closeAsync);
    } catch (RuntimeException ex) {
      throw unavailable();
    }
    if (connection == null) throw unavailable();

    byte[] activeBytes = null;
    byte[] pendingBytes = null;
    try {
      RedisCommands<byte[], byte[]> commands = requirePinnedCommands(connection);
      byte[] key = ascii(TOKEN_KEY_PREFIX + tokenHash);
      Long absoluteExpiryMillis;
      if (budget == null) {
        requireAccountAclIdentity(commands);
        activeBytes = commands.get(key);
        absoluteExpiryMillis = commands.pexpiretime(key);
      } else {
        var async = connection.async();
        String identity = budget.await(async::aclWhoami, ignored -> {});
        if (!REQUIRED_ACL_IDENTITY.equals(identity)) throw unavailable();
        activeBytes =
            budget.await(() -> async.get(key), AccountGameplayDelegationRedisClient::wipe);
        absoluteExpiryMillis = budget.await(() -> async.pexpiretime(key), ignored -> {});
      }
      if (!boundedRegistryRecord(activeBytes)
          || absoluteExpiryMillis == null
          || absoluteExpiryMillis <= 0L) {
        throw unavailable();
      }
      GameSessionAccountDelegationRegistryRecord active =
          GameSessionAccountDelegationRegistryRecord.decode(activeBytes, maxRecordBytes);
      if (!"active".equals(active.state())
          || active.registryVersion() != 2L
          || !tokenHash.equals(active.tokenHash())) {
        throw unavailable();
      }
      pendingBytes = pendingRecordBytes(active);
      return new ActiveRegistryReadback(
          active.tokenHash(),
          active.accountId(),
          active.jti(),
          active.expiresAtEpochSecond(),
          absoluteExpiryMillis,
          sha256(pendingBytes));
    } catch (RuntimeException ex) {
      if (ex instanceof AccountCoordinationRedisException) throw ex;
      throw unavailable();
    } finally {
      if (activeBytes != null) Arrays.fill(activeBytes, (byte) 0);
      if (pendingBytes != null) Arrays.fill(pendingBytes, (byte) 0);
      try {
        if (budget == null) {
          connection.close();
        } else {
          // Initiate close even when there is no time left to await the acknowledgement.
          var closed = connection.closeAsync();
          budget.await(() -> closed, ignored -> {});
        }
      } catch (RuntimeException ex) {
        throw unavailable();
      }
    }
  }

  private RedisScriptDescriptor requirePendingDescriptor() {
    RedisScriptDescriptor descriptor = scriptCatalog.require(SCRIPT_ID);
    if (!SCRIPT_ID.equals(descriptor.scriptId())
        || !"account-service".equals(descriptor.owner())
        || descriptor.role() != RedisScriptDescriptor.RedisRole.COORDINATION
        || descriptor.category() != ScriptCategory.SESSION_CAS
        || !"redis/lua/account-game-session-delegation-pending-register.lua"
            .equals(descriptor.resourcePath())
        || !REQUIRED_ACL_IDENTITY.equals(descriptor.principal())
        || !canonicalSharedDescriptorMetadata(descriptor)
        || descriptor.keys().size() != 1
        || !"tokenRecord".equals(descriptor.keys().getFirst().name())
        || !TOKEN_KEY_PREFIX.equals(descriptor.keys().getFirst().ownedPrefix())
        || descriptor.keys().getFirst().hashTagDeclaration() != HashTagDeclaration.NOT_REQUIRED
        || !argumentNames(descriptor)
            .equals(List.of("canonicalPendingRecordUtf8", "absoluteExpiryEpochMillis"))) {
      throw unavailable();
    }
    return descriptor;
  }

  /**
   * Applies the original-new pending-to-active CAS after Account obtains an authenticated ORIGINAL
   * final-admission readback. Exact retries retain the same record and expiry.
   */
  public OriginalNewActivationReadback activateOriginalNewCommittedPending(
      Genesis committedOriginalNew, long absoluteExpiryMillis) {
    Objects.requireNonNull(committedOriginalNew, "Committed ORIGINAL-NEW Account row required");
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || committedOriginalNew.status()
            != net.firedevops.firemud.accountservice.repository
                .AccountOriginalNewBoundGameplayIssuanceRepository.Status.COMMITTED
        || committedOriginalNew.committedRegistryReceiptSha256() == null
        || absoluteExpiryMillis <= 0L) throw unavailable();
    byte[] exactPendingBytes = null;
    byte[] activeBytes = null;
    byte[] scriptSource = null;
    byte[] key = null;
    byte[] deadline = null;
    byte[] currentBytes = null;
    byte[] activeReadback = null;
    StatefulRedisConnection<byte[], byte[]> connection = null;

    try {
      exactPendingBytes = committedOriginalNew.pendingRegistryRecordBytes();
      GameSessionAccountDelegationRegistryRecord pendingRecord =
          GameSessionAccountDelegationRegistryRecord.decode(exactPendingBytes, maxRecordBytes);
      requireOriginalNewPendingMatches(committedOriginalNew, pendingRecord, exactPendingBytes);
      activeBytes = activeRecordBytes(pendingRecord);
      String tokenHash = committedOriginalNew.tokenHash();
      if (tokenHash == null) throw unavailable();
      RedisScriptDescriptor descriptor = requireActiveTransitionDescriptor();
      scriptSource = readScriptSource(descriptor);
      if (!descriptor.sha256().equals(sha256(scriptSource))) throw unavailable();
      key = ascii(TOKEN_KEY_PREFIX + tokenHash);
      deadline = Long.toString(absoluteExpiryMillis).getBytes(StandardCharsets.US_ASCII);
      connection = connectionProvider.openPinnedConnection();
      if (connection == null) throw unavailable();
      RedisCommands<byte[], byte[]> commands = requirePinnedCommands(connection);
      requireAccountAclIdentity(commands);
      String loadedSha = commands.scriptLoad(scriptSource);
      if (loadedSha == null
          || !SHA1.matcher(loadedSha).matches()
          || !sha1(scriptSource).equals(loadedSha)) throw unavailable();
      currentBytes = commands.get(key);
      Long currentExpiry = commands.pexpiretime(key);
      if (currentBytes == null || currentExpiry == null || currentExpiry != absoluteExpiryMillis) {
        throw unavailable();
      }
      GameSessionAccountDelegationRegistryRecord currentRecord =
          GameSessionAccountDelegationRegistryRecord.decode(currentBytes, maxRecordBytes);
      byte[] expectedCurrent;
      if ("pending".equals(currentRecord.state()) && currentRecord.registryVersion() == 1L) {
        expectedCurrent = exactPendingBytes;
      } else if ("active".equals(currentRecord.state()) && currentRecord.registryVersion() == 2L) {
        expectedCurrent = activeBytes;
      } else {
        throw unavailable();
      }
      if (!Arrays.equals(expectedCurrent, currentBytes)) throw unavailable();
      Long transition =
          commands.evalsha(
              loadedSha,
              ScriptOutputType.INTEGER,
              new byte[][] {key},
              exactPendingBytes,
              activeBytes,
              deadline);
      if (transition == null || (transition != 0L && transition != 1L)) throw unavailable();
      Acknowledgement acknowledgement = requireDurabilityAcknowledgement(commands);
      activeReadback = commands.get(key);
      Long activeExpiry = commands.pexpiretime(key);
      if (!Arrays.equals(activeBytes, activeReadback)
          || activeExpiry == null
          || activeExpiry != absoluteExpiryMillis) throw unavailable();
      GameSessionAccountDelegationRegistryRecord active =
          GameSessionAccountDelegationRegistryRecord.decode(activeReadback, maxRecordBytes);
      if (!"active".equals(active.state())
          || active.registryVersion() != 2L
          || !active.tokenHash().equals(tokenHash)) throw unavailable();
      return new OriginalNewActivationReadback(
          tokenHash,
          committedOriginalNew.accountId().toString(),
          committedOriginalNew.lineageId().toString(),
          committedOriginalNew.tokenJti().toString(),
          sha256(activeReadback),
          absoluteExpiryMillis,
          acknowledgement.localAofCount(),
          acknowledgement.replicaAofCount());
    } catch (RuntimeException failure) {
      if (failure instanceof AccountCoordinationRedisException) throw failure;
      throw unavailable();
    } finally {
      wipe(exactPendingBytes);
      wipe(activeBytes);
      wipe(currentBytes);
      wipe(activeReadback);
      wipe(scriptSource);
      wipe(key);
      wipe(deadline);
      if (connection != null) {
        try {
          connection.close();
        } catch (RuntimeException failure) {
          throw unavailable();
        }
      }
    }
  }

  /** Exact read-only ACTIVE check for a retained original-new lineage after confirmation. */
  public ActiveRegistryReadback requireExactOriginalNewActiveRecord(
      Genesis committedOriginalNew, long absoluteExpiryMillis) {
    return requireExactOriginalNewActiveRecord(committedOriginalNew, absoluteExpiryMillis, null);
  }

  public ActiveRegistryReadback requireExactOriginalNewActiveRecord(
      Genesis committedOriginalNew, long absoluteExpiryMillis, Deadline deadline) {
    Objects.requireNonNull(committedOriginalNew);
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || committedOriginalNew.status()
            != net.firedevops.firemud.accountservice.repository
                .AccountOriginalNewBoundGameplayIssuanceRepository.Status.COMMITTED
        || absoluteExpiryMillis <= 0L) throw unavailable();
    ActiveRegistryReadback active = readActiveRecord(committedOriginalNew.tokenHash(), deadline);
    byte[] pendingRecordBytes = committedOriginalNew.pendingRegistryRecordBytes();
    try {
      if (!active.tokenHash().equals(committedOriginalNew.tokenHash())
          || !active.accountId().equals(committedOriginalNew.accountId().toString())
          || !active.jti().equals(committedOriginalNew.tokenJti().toString())
          || active.tokenExpiryEpochSecond() != committedOriginalNew.expiresAtEpochSecond()
          || active.absoluteExpiryMillis() != absoluteExpiryMillis
          || !active.canonicalPendingRecordSha256().equals(sha256(pendingRecordBytes))) {
        throw unavailable();
      }
      return active;
    } finally {
      wipe(pendingRecordBytes);
    }
  }

  private void requireOriginalNewPendingMatches(
      Genesis genesis, GameSessionAccountDelegationRegistryRecord record, byte[] recordBytes) {
    if (!"pending".equals(record.state())
        || record.registryVersion() != 1L
        || !record.tokenHash().equals(genesis.tokenHash())
        || !record.kid().equals(genesis.signerKid())
        || !record.signerGeneration().equals(genesis.signerGeneration())
        || !record.operationId().equals(genesis.lineageId().toString())
        || !record.requestId().equals(genesis.requestId().toString())
        || !record.requestDigest().equals(genesis.requestDigest())
        || !record.accountId().equals(genesis.accountId().toString())
        || !record.jti().equals(genesis.tokenJti().toString())
        || record.issuedAtEpochSecond() != genesis.issuedAtEpochSecond()
        || record.notBeforeEpochSecond() != genesis.notBeforeEpochSecond()
        || record.expiresAtEpochSecond() != genesis.expiresAtEpochSecond()
        || !Long.toString(genesis.tokenGeneration()).equals(record.fields().get("tokenGeneration"))
        || record.issuanceFence() != genesis.issuanceFence()
        || !Arrays.equals(recordBytes, genesis.pendingRegistryRecordBytes())) throw unavailable();
  }

  private RedisScriptDescriptor requireActiveTransitionDescriptor() {
    RedisScriptDescriptor descriptor = scriptCatalog.require(ACTIVE_TRANSITION_SCRIPT_ID);
    if (!ACTIVE_TRANSITION_SCRIPT_ID.equals(descriptor.scriptId())
        || !"account-service".equals(descriptor.owner())
        || descriptor.role() != RedisScriptDescriptor.RedisRole.COORDINATION
        || descriptor.category() != ScriptCategory.SESSION_CAS
        || !REQUIRED_ACL_IDENTITY.equals(descriptor.principal())
        || !canonicalSharedDescriptorMetadata(descriptor)
        || !ACTIVE_TRANSITION_SCRIPT_RESOURCE.equals(descriptor.resourcePath())
        || descriptor.keys().size() != 1
        || !"tokenRecord".equals(descriptor.keys().getFirst().name())
        || !TOKEN_KEY_PREFIX.equals(descriptor.keys().getFirst().ownedPrefix())
        || descriptor.keys().getFirst().hashTagDeclaration() != HashTagDeclaration.NOT_REQUIRED
        || !argumentNames(descriptor)
            .equals(
                List.of(
                    "exactCanonicalPendingRecordUtf8",
                    "exactCanonicalActiveRecordUtf8",
                    "originalAbsoluteExpiryEpochMillis"))) {
      throw unavailable();
    }
    return descriptor;
  }

  private void requireOwnerReceiptCorrespondence(
      PendingRegistrationReceipt receipt, CommittedCandidateVerificationData committed) {
    AccountGameplayDelegationPendingIdentity identity = committed.identity();
    var authority = committed.authoritySnapshot();
    var signer = committed.signerCorrespondence();
    if (!REQUIRED_ACL_IDENTITY.equals(receipt.aclIdentity())
        || !receipt.tokenKey().equals(TOKEN_KEY_PREFIX + receipt.tokenHash())
        || !receipt.operationId().equals(identity.operationId().toString())
        || !receipt.requestId().equals(identity.requestId().toString())
        || !receipt.requestDigest().equals(identity.requestDigest())
        || !receipt.accountId().equals(identity.accountId().toString())
        || !receipt.tokenJti().equals(identity.tokenJti().toString())
        || !receipt.tokenHash().equals(committed.tokenSha256())
        || !receipt.kid().equals(committed.signerKid())
        || !receipt.signerGeneration().equals(committed.signerGeneration())
        || !receipt.canonicalRecordSha256().equals(committed.canonicalRegistryRecordSha256())
        || !receipt.evidenceBundleReference().equals(committed.evidenceBundleReference())
        || receipt.issuedAtEpochSecond() != identity.issuedAtEpochSecond()
        || receipt.notBeforeEpochSecond() != identity.notBeforeEpochSecond()
        || receipt.expiresAtEpochSecond() != identity.expiresAtEpochSecond()
        || receipt.issuanceFence() != authority.issuanceFence()
        || receipt.registryVersion() != 1L
        || receipt.localAofCount() < 1L
        || receipt.replicaAofCount() < 1L
        || !SHA256.matcher(committed.commitProofSha256()).matches()
        || !"COMMITTED".equals(signer.promotionStatus())
        || !committed.signerKid().equals(signer.targetKid())
        || !committed.signerGeneration().equals(signer.targetGeneration())) {
      throw unavailable();
    }
    long expiresAtMillis;
    try {
      expiresAtMillis = Math.multiplyExact(identity.expiresAtEpochSecond(), 1_000L);
      long cleanupMargin = Math.subtractExact(receipt.absoluteExpiryMillis(), expiresAtMillis);
      if (cleanupMargin < 0L || cleanupMargin > MAX_CLEANUP_MARGIN_MILLIS) throw unavailable();
    } catch (ArithmeticException ex) {
      throw unavailable();
    }
    if (identity.expiresAtEpochSecond() <= clock.instant().getEpochSecond()) throw unavailable();
    PendingIntent intent =
        new PendingIntent(
            identity.operationId(),
            identity.requestId(),
            identity.callerWorkload(),
            identity.callerContextId(),
            identity.tokenJti(),
            identity.issuedAtEpochSecond(),
            identity.notBeforeEpochSecond(),
            identity.expiresAtEpochSecond(),
            authority,
            identity.credentialRequestBinding());
    if (!AccountGameplayDelegationIssuanceRepository.requestDigest(intent)
        .equals(identity.requestDigest())) {
      throw unavailable();
    }
  }

  private void requirePendingMatchesOwner(
      GameSessionAccountDelegationRegistryRecord record,
      byte[] canonicalBytes,
      PendingRegistrationReceipt receipt,
      CommittedCandidateVerificationData committed) {
    AccountGameplayDelegationPendingIdentity identity = committed.identity();
    var authority = committed.authoritySnapshot();
    if (!"pending".equals(record.state())
        || record.registryVersion() != 1L
        || !record.tokenHash().equals(receipt.tokenHash())
        || !record.tokenHash().equals(committed.tokenSha256())
        || !record.kid().equals(committed.signerKid())
        || !record.signerGeneration().equals(committed.signerGeneration())
        || !record.operationId().equals(identity.operationId().toString())
        || !record.requestId().equals(identity.requestId().toString())
        || !record.accountId().equals(identity.accountId().toString())
        || !record.requestDigest().equals(identity.requestDigest())
        || !record.jti().equals(identity.tokenJti().toString())
        || record.issuedAtEpochSecond() != identity.issuedAtEpochSecond()
        || record.notBeforeEpochSecond() != identity.notBeforeEpochSecond()
        || record.expiresAtEpochSecond() != identity.expiresAtEpochSecond()
        || record.issuanceFence() != authority.issuanceFence()
        || !record.evidenceBundleReference().equals(committed.evidenceBundleReference())
        || !SHA256.matcher(committed.canonicalRegistryRecordSha256()).matches()
        || !committed.canonicalRegistryRecordSha256().equals(sha256(canonicalBytes))
        || !canonicalMapEquals(
            record.fields().get("authorityTuple"),
            GameSessionAccountDelegationProfile.authorityTuple(
                authority.issuerGeneration(),
                authority.accountGeneration(),
                authority.accountSecurityCutoff()))
        || !canonicalMapEquals(record.fields().get("membershipVersion"), Map.of())
        || !canonicalMapEquals(
            record.fields().get("authoritySourceVersions"), authority.sourceVersions())
        || !"1".equals(record.fields().get("tokenGeneration"))) {
      throw unavailable();
    }
  }

  private byte[] activeRecordBytes(GameSessionAccountDelegationRegistryRecord pendingRecord) {
    if (!"pending".equals(pendingRecord.state()) || pendingRecord.registryVersion() != 1L) {
      throw unavailable();
    }
    Map<String, Object> activeFields = new LinkedHashMap<>(pendingRecord.fields());
    activeFields.put("registryVersion", 2);
    activeFields.put("state", "active");
    try {
      byte[] canonical =
          Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(activeFields));
      if (!boundedRegistryRecord(canonical)) throw unavailable();
      return canonical;
    } catch (IOException | RuntimeException ex) {
      throw unavailable();
    }
  }

  private byte[] pendingRecordBytes(GameSessionAccountDelegationRegistryRecord activeRecord) {
    if (!"active".equals(activeRecord.state()) || activeRecord.registryVersion() != 2L) {
      throw unavailable();
    }
    Map<String, Object> pendingFields = new LinkedHashMap<>(activeRecord.fields());
    pendingFields.put("registryVersion", 1);
    pendingFields.put("state", "pending");
    try {
      byte[] canonical =
          Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(pendingFields));
      if (!boundedRegistryRecord(canonical)) throw unavailable();
      return canonical;
    } catch (IOException | RuntimeException ex) {
      throw unavailable();
    }
  }

  private static boolean canonicalMapEquals(Object value, Map<String, Object> expected) {
    if (!(value instanceof Map<?, ?> actual)) return false;
    try {
      return Arrays.equals(canonicalJson(actual), canonicalJson(expected));
    } catch (RuntimeException ex) {
      return false;
    }
  }

  private static void wipe(byte[] value) {
    if (value != null) Arrays.fill(value, (byte) 0);
  }

  private static byte[] canonicalJson(Object value) {
    try {
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value));
    } catch (IOException | RuntimeException ex) {
      throw unavailable();
    }
  }

  private boolean boundedRegistryRecord(byte[] value) {
    return value != null && value.length > 0 && value.length <= maxRecordBytes;
  }

  private static Long exactInteger(Object value) {
    if (!(value instanceof Number number)) return null;
    String encoded = number.toString();
    if (!encoded.matches("0|[1-9][0-9]{0,18}")) return null;
    try {
      return Long.valueOf(encoded);
    } catch (NumberFormatException ex) {
      return null;
    }
  }

  /** Package-local issuer-only path; supplied value is typed, never an arbitrary key/script. */
  ProjectionPublicationOutcome publishIssuerAuthorityProjection(
      net.firedevops.firemud.accountservice.service.IssuerGenerationProjection projection) {
    if (org.springframework.transaction.support.TransactionSynchronizationManager
            .isActualTransactionActive()
        || org.springframework.transaction.support.TransactionSynchronizationManager
            .isSynchronizationActive()) {
      throw unavailable();
    }
    byte[] bytes = projection.toJson().getBytes(StandardCharsets.UTF_8);
    AccountGameplayDelegationAuthorityProjection.ProjectionValue.decode(
        bytes, "issuer", GameSessionAccountDelegationProfile.ISSUER);
    byte[] key = ascii(projection.key());
    var descriptor = requireIssuerProjectionDescriptor();
    byte[] script = readScriptSource(descriptor);
    if (!descriptor.sha256().equals(sha256(script))) throw unavailable();
    try (var connection = connectionProvider.openPinnedConnection()) {
      if (connection == null) throw unavailable();
      var commands = requirePinnedCommands(connection);
      requireAccountAclIdentity(commands);
      Long outcome = applyIssuerProjection(commands, key, bytes, script);
      requireDurabilityAcknowledgement(commands);
      if (!Arrays.equals(bytes, commands.get(key))
          || !Long.valueOf(-1L).equals(commands.pttl(key))) {
        throw unavailable();
      }
      return outcome == 0L
          ? ProjectionPublicationOutcome.EXACT_RETRY
          : ProjectionPublicationOutcome.PUBLISHED;
    } catch (RuntimeException failure) {
      throw unavailable();
    }
  }

  private static Long applyIssuerProjection(
      RedisCommands<byte[], byte[]> commands,
      byte[] issuerKey,
      byte[] issuerProjectionBytes,
      byte[] scriptSource) {
    // Validate the complete canonical retained issuer event before considering replacement.
    // The v2 script compares these exact bytes atomically; a changed read cannot authorize CAS.
    byte[] priorIssuerBytes = commands.get(issuerKey);
    if (priorIssuerBytes != null) {
      AccountGameplayDelegationAuthorityProjection.ProjectionValue.decode(
          priorIssuerBytes, "issuer", GameSessionAccountDelegationProfile.ISSUER);
    }
    boolean exactIssuer = Arrays.equals(priorIssuerBytes, issuerProjectionBytes);
    String loadedSha = commands.scriptLoad(scriptSource);
    if (loadedSha == null
        || !SHA1.matcher(loadedSha).matches()
        || !sha1(scriptSource).equals(loadedSha)) {
      throw unavailable();
    }
    byte[][] issuerProjectionArguments = {
      ascii(priorIssuerBytes == null ? "ABSENT" : exactIssuer ? "VERIFY" : "PRESENT"),
      priorIssuerBytes == null ? new byte[0] : priorIssuerBytes,
      exactIssuer ? new byte[0] : issuerProjectionBytes
    };
    Long issuerResult =
        commands.evalsha(
            loadedSha,
            ScriptOutputType.INTEGER,
            new byte[][] {issuerKey},
            issuerProjectionArguments);
    requireProjectionResult(issuerResult);
    return issuerResult;
  }

  private RedisScriptDescriptor requireIssuerProjectionDescriptor() {
    RedisScriptDescriptor descriptor = scriptCatalog.require(ISSUER_PROJECTION_SCRIPT_ID);
    if (!ISSUER_PROJECTION_SCRIPT_ID.equals(descriptor.scriptId())
        || !"account-service".equals(descriptor.owner())
        || descriptor.role() != RedisScriptDescriptor.RedisRole.COORDINATION
        || descriptor.category() != ScriptCategory.SESSION_CAS
        || !REQUIRED_ACL_IDENTITY.equals(descriptor.principal())
        || !canonicalSharedDescriptorMetadata(descriptor, "v2")
        || !AUTHORITY_PROJECTION_SCRIPT_RESOURCE.equals(descriptor.resourcePath())
        || descriptor.keys().size() != 1
        || !"authorityProjection".equals(descriptor.keys().getFirst().name())
        || !AccountGameplayDelegationAuthorityProjection.ISSUER_KEY_PREFIX.equals(
            descriptor.keys().getFirst().ownedPrefix())
        || descriptor.keys().getFirst().hashTagDeclaration() != HashTagDeclaration.NOT_REQUIRED
        || !argumentNames(descriptor)
            .equals(List.of("expectedMode", "expectedBytes", "candidateBytes"))) {
      throw unavailable();
    }
    return descriptor;
  }

  private RedisScriptDescriptor requireCanonicalAccountProjectionDescriptor() {
    RedisScriptDescriptor expected = AccountGenerationProjectionRedisContract.descriptor();
    RedisScriptDescriptor actual = scriptCatalog.require(ACCOUNT_PROJECTION_SCRIPT_ID);
    if (!actual.equals(expected)) {
      throw unavailable();
    }
    return actual;
  }

  private RedisScriptDescriptor requireSelectedProjectionDescriptor(boolean tenant) {
    RedisScriptDescriptor descriptor =
        scriptCatalog.require(
            tenant ? TENANT_PROJECTION_SCRIPT_ID : MEMBERSHIP_PROJECTION_SCRIPT_ID);
    RedisScriptDescriptor account = AccountGenerationProjectionRedisContract.descriptor();
    if (!"account-service".equals(descriptor.owner())
        || !(tenant ? TENANT_PROJECTION_SCRIPT_ID : MEMBERSHIP_PROJECTION_SCRIPT_ID)
            .equals(descriptor.scriptId())
        || !account.resourcePath().equals(descriptor.resourcePath())
        || !account.sha256().equals(descriptor.sha256())
        || !account.role().equals(descriptor.role())
        || !account.arguments().equals(descriptor.arguments())
        || !account.outcomes().equals(descriptor.outcomes())
        || !account.resetSensitivity().equals(descriptor.resetSensitivity())
        || !account.lossClass().equals(descriptor.lossClass())
        || !account.principal().equals(descriptor.principal())
        || !account.compatibilityLevel().equals(descriptor.compatibilityLevel())
        || !account.supportedCoexistence().equals(descriptor.supportedCoexistence())
        || !Objects.equals(account.legacyPayloadShape(), descriptor.legacyPayloadShape())
        || !(tenant
                ? "On loss deny selected gameplay use; reapply exact Account source events without sequence gaps."
                : "On loss deny selected gameplay use; reapply exact Account membership events without sequence gaps.")
            .equals(descriptor.tailLossBehavior())
        || descriptor.keys().size() != 1
        || !(tenant ? "tenantGenerationProjection" : "membershipGenerationProjection")
            .equals(descriptor.keys().getFirst().name())
        || !(tenant
                ? AccountSelectedGameplayAuthorityProjection.TENANT_PREFIX
                : AccountSelectedGameplayAuthorityProjection.MEMBERSHIP_PREFIX)
            .equals(descriptor.keys().getFirst().ownedPrefix())
        || descriptor.keys().getFirst().hashTagDeclaration() != HashTagDeclaration.NOT_REQUIRED
        || descriptor.category() != ScriptCategory.SESSION_CAS) throw unavailable();
    return descriptor;
  }

  private SelectedProjectionScript selectedProjectionScript(boolean tenant) {
    RedisScriptDescriptor descriptor = requireSelectedProjectionDescriptor(tenant);
    SelectedProjectionScript cached = selectedProjectionScript;
    if (cached == null) {
      synchronized (this) {
        cached = selectedProjectionScript;
        if (cached == null) {
          RedisScriptDescriptor tenantDescriptor = requireSelectedProjectionDescriptor(true);
          RedisScriptDescriptor membershipDescriptor = requireSelectedProjectionDescriptor(false);
          byte[] source = readScriptSource(tenantDescriptor);
          String sourceHash = sha256(source);
          if (!sourceHash.equals(tenantDescriptor.sha256())
              || !sourceHash.equals(membershipDescriptor.sha256())
              || !tenantDescriptor.resourcePath().equals(membershipDescriptor.resourcePath())) {
            throw unavailable();
          }
          cached =
              new SelectedProjectionScript(
                  tenantDescriptor.resourcePath(), sourceHash, sha1(source), source.clone());
          selectedProjectionScript = cached;
        }
      }
    }
    if (!descriptor.resourcePath().equals(cached.resourcePath())
        || !descriptor.sha256().equals(cached.sha256())) throw unavailable();
    return cached;
  }

  private static RedisCommands<byte[], byte[]> requirePinnedCommands(
      StatefulRedisConnection<byte[], byte[]> connection) {
    if (!connection.isOpen()) throw unavailable();
    ClientOptions options = connection.getOptions();
    if (options == null || options.isAutoReconnect()) throw unavailable();
    return connection.sync();
  }

  private boolean boundedProjection(byte[] value) {
    return value != null
        && value.length > 0
        && value.length <= AccountGameplayDelegationAuthorityProjection.MAX_PROJECTION_BYTES;
  }

  private static void requireProjectionResult(Long result) {
    if (result == null || (result != 0L && result != 1L)) throw unavailable();
  }

  private static List<String> argumentNames(RedisScriptDescriptor descriptor) {
    return descriptor.arguments().stream().map(RedisScriptDescriptor.ArgumentSpec::name).toList();
  }

  private static boolean canonicalSharedDescriptorMetadata(RedisScriptDescriptor descriptor) {
    return canonicalSharedDescriptorMetadata(descriptor, "v1");
  }

  private static boolean canonicalSharedDescriptorMetadata(
      RedisScriptDescriptor descriptor, String callerVersion) {
    return descriptor.resetSensitivity() == RedisScriptDescriptor.ResetSensitivity.CLUSTER
        && descriptor.lossClass() == RedisScriptDescriptor.LossClass.SESSION_LEASE_CACHE_OR_WAKE_UP
        && descriptor.compatibilityLevel()
            == RedisScriptDescriptor.CompatibilityLevel.REQUIRES_CLUSTER_RESET
        && descriptor
            .supportedCoexistence()
            .equals(List.of(new RedisScriptDescriptor.SupportedCoexistence(callerVersion, "v1")))
        && descriptor.legacyPayloadShape() == null;
  }

  private byte[] readScriptSource(RedisScriptDescriptor descriptor) {
    try (InputStream input = resourceClassLoader.getResourceAsStream(descriptor.resourcePath())) {
      if (input == null) throw unavailable();
      byte[] bytes = input.readNBytes(MAX_SCRIPT_SOURCE_BYTES + 1);
      if (bytes.length == 0 || bytes.length > MAX_SCRIPT_SOURCE_BYTES) throw unavailable();
      return bytes;
    } catch (IOException ex) {
      throw unavailable();
    }
  }

  private static void requireAccountAclIdentity(RedisCommands<byte[], byte[]> commands) {
    String identity = commands.aclWhoami();
    if (!REQUIRED_ACL_IDENTITY.equals(identity)) {
      throw unavailable();
    }
  }

  private Acknowledgement requireDurabilityAcknowledgement(RedisCommands<byte[], byte[]> commands) {
    CommandArgs<byte[], byte[]> arguments =
        new CommandArgs<>(ByteArrayCodec.INSTANCE)
            .add(acknowledgementRequirements.requiredLocalAofCount())
            .add(acknowledgementRequirements.requiredReplicaAofCount())
            .add(acknowledgementRequirements.timeoutMillis());
    List<Object> counts =
        commands.dispatch(
            WaitAofCommand.INSTANCE, new ArrayOutput<>(ByteArrayCodec.INSTANCE), arguments);
    if (counts == null || counts.size() != 2) throw unavailable();
    Object localCount = counts.get(0);
    Object replicaCount = counts.get(1);
    if (!(localCount instanceof Long local)
        || !(replicaCount instanceof Long replicas)
        || local < acknowledgementRequirements.requiredLocalAofCount()
        || replicas < acknowledgementRequirements.requiredReplicaAofCount()) {
      throw unavailable();
    }
    return new Acknowledgement(local, replicas);
  }

  private static byte[] ascii(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }

  private static void requireCanonicalAccountUuid(java.util.UUID value) {
    if (value == null
        || value.equals(new java.util.UUID(0L, 0L))
        || value.version() != 4
        || value.variant() != 2) throw unavailable();
  }

  private static String sha256(byte[] bytes) {
    return digest("SHA-256", bytes);
  }

  private static String sha1(byte[] bytes) {
    return digest("SHA-1", bytes);
  }

  private static String digest(String algorithm, byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
    } catch (NoSuchAlgorithmException ex) {
      throw unavailable();
    }
  }

  private static AccountCoordinationRedisException unavailable() {
    return new AccountCoordinationRedisException();
  }

  public enum PendingRegistrationOutcome {
    CREATED,
    EXACT_RETRY
  }

  /**
   * Exact non-authorizing proof that a PENDING registry value was written and read back after
   * required WAITAOF acknowledgement on one role-checked pinned connection. The private constructor
   * prevents callers from turning Redis presence, a DTO, or a configured role label into
   * registration evidence.
   */
  public static final class PendingRegistrationReceipt {
    private final String tokenKey;
    private final String canonicalRecordSha256;
    private final String aclIdentity;
    private final String operationId;
    private final String requestId;
    private final String requestDigest;
    private final String accountId;
    private final String tokenJti;
    private final String tokenHash;
    private final String kid;
    private final String signerGeneration;
    private final long issuedAtEpochSecond;
    private final long notBeforeEpochSecond;
    private final long expiresAtEpochSecond;
    private final long issuanceFence;
    private final long registryVersion;
    private final GameSessionAccountDelegationRegistryRecord.EvidenceBundleReference
        evidenceBundleReference;
    private final long absoluteExpiryMillis;
    private final PendingRegistrationOutcome outcome;
    private final long localAofCount;
    private final long replicaAofCount;

    private PendingRegistrationReceipt(
        GameSessionAccountDelegationRegistryRecord record,
        String canonicalRecordSha256,
        long absoluteExpiryMillis,
        PendingRegistrationOutcome outcome,
        long localAofCount,
        long replicaAofCount) {
      Objects.requireNonNull(record, "Verified pending registry record is required");
      if (!"pending".equals(record.state())
          || record.registryVersion() != 1L
          || !TOKEN_HASH.matcher(canonicalRecordSha256).matches()
          || absoluteExpiryMillis <= 0L
          || localAofCount < 1L
          || replicaAofCount < 1L) {
        throw unavailable();
      }
      long tokenExpiryMillis;
      try {
        tokenExpiryMillis = Math.multiplyExact(record.expiresAtEpochSecond(), 1_000L);
        long cleanupMarginMillis = Math.subtractExact(absoluteExpiryMillis, tokenExpiryMillis);
        if (cleanupMarginMillis < 0L || cleanupMarginMillis > MAX_CLEANUP_MARGIN_MILLIS) {
          throw unavailable();
        }
      } catch (ArithmeticException ex) {
        throw unavailable();
      }
      this.tokenKey = TOKEN_KEY_PREFIX + record.tokenHash();
      this.canonicalRecordSha256 = canonicalRecordSha256;
      this.aclIdentity = REQUIRED_ACL_IDENTITY;
      this.operationId = record.operationId();
      this.requestId = record.requestId();
      this.requestDigest = record.requestDigest();
      this.accountId = record.accountId();
      this.tokenJti = record.jti();
      this.tokenHash = record.tokenHash();
      this.kid = record.kid();
      this.signerGeneration = record.signerGeneration();
      this.issuedAtEpochSecond = record.issuedAtEpochSecond();
      this.notBeforeEpochSecond = record.notBeforeEpochSecond();
      this.expiresAtEpochSecond = record.expiresAtEpochSecond();
      this.issuanceFence = record.issuanceFence();
      this.registryVersion = record.registryVersion();
      this.evidenceBundleReference = record.evidenceBundleReference();
      this.absoluteExpiryMillis = absoluteExpiryMillis;
      this.outcome = Objects.requireNonNull(outcome);
      this.localAofCount = localAofCount;
      this.replicaAofCount = replicaAofCount;
    }

    public String tokenKey() {
      return tokenKey;
    }

    public String canonicalRecordSha256() {
      return canonicalRecordSha256;
    }

    public String aclIdentity() {
      return aclIdentity;
    }

    public String operationId() {
      return operationId;
    }

    public String requestId() {
      return requestId;
    }

    public String requestDigest() {
      return requestDigest;
    }

    public String accountId() {
      return accountId;
    }

    public String tokenJti() {
      return tokenJti;
    }

    public String tokenHash() {
      return tokenHash;
    }

    public String kid() {
      return kid;
    }

    public String signerGeneration() {
      return signerGeneration;
    }

    public long issuedAtEpochSecond() {
      return issuedAtEpochSecond;
    }

    public long notBeforeEpochSecond() {
      return notBeforeEpochSecond;
    }

    public long expiresAtEpochSecond() {
      return expiresAtEpochSecond;
    }

    public long issuanceFence() {
      return issuanceFence;
    }

    public long registryVersion() {
      return registryVersion;
    }

    public GameSessionAccountDelegationRegistryRecord.EvidenceBundleReference
        evidenceBundleReference() {
      return evidenceBundleReference;
    }

    public long absoluteExpiryMillis() {
      return absoluteExpiryMillis;
    }

    public PendingRegistrationOutcome outcome() {
      return outcome;
    }

    public long localAofCount() {
      return localAofCount;
    }

    public long replicaAofCount() {
      return replicaAofCount;
    }

    @Override
    public String toString() {
      return "PendingRegistrationReceipt[redacted]";
    }
  }

  public enum ActiveRegistrationOutcome {
    ACTIVATED,
    EXACT_RETRY
  }

  /** Redacted pinned-Redis/AOF result for one original-new active transition or exact retry. */
  public static final class OriginalNewActivationReadback {
    private final String tokenHash;
    private final String accountId;
    private final String lineageId;
    private final String tokenJti;
    private final String activeRecordSha256;
    private final long absoluteExpiryMillis;
    private final long localAofCount;
    private final long replicaAofCount;

    private OriginalNewActivationReadback(
        String tokenHash,
        String accountId,
        String lineageId,
        String tokenJti,
        String activeRecordSha256,
        long absoluteExpiryMillis,
        long localAofCount,
        long replicaAofCount) {
      if (tokenHash == null
          || !SHA256.matcher(tokenHash).matches()
          || accountId == null
          || lineageId == null
          || tokenJti == null
          || activeRecordSha256 == null
          || !SHA256.matcher(activeRecordSha256).matches()
          || absoluteExpiryMillis <= 0L
          || localAofCount < 1L
          || replicaAofCount < 1L) {
        throw unavailable();
      }
      this.tokenHash = tokenHash;
      this.accountId = accountId;
      this.lineageId = lineageId;
      this.tokenJti = tokenJti;
      this.activeRecordSha256 = activeRecordSha256;
      this.absoluteExpiryMillis = absoluteExpiryMillis;
      this.localAofCount = localAofCount;
      this.replicaAofCount = replicaAofCount;
    }

    public String tokenHash() {
      return tokenHash;
    }

    public String accountId() {
      return accountId;
    }

    public String lineageId() {
      return lineageId;
    }

    public String tokenJti() {
      return tokenJti;
    }

    public String activeRecordSha256() {
      return activeRecordSha256;
    }

    public long absoluteExpiryMillis() {
      return absoluteExpiryMillis;
    }

    public long localAofCount() {
      return localAofCount;
    }

    public long replicaAofCount() {
      return replicaAofCount;
    }

    @Override
    public String toString() {
      return "OriginalNewActivationReadback[redacted]";
    }
  }

  /**
   * Private-constructor metadata for an exact ACTIVE registry readback. This value is not a token
   * credential and is not proof of player admission, response recovery, or current signer state
   * beyond the committed owner data supplied to the transition.
   */
  public static final class ActiveRegistrationReceipt {
    private final String tokenKey;
    private final String tokenHash;
    private final String operationId;
    private final String requestId;
    private final String accountId;
    private final String canonicalActiveRecordSha256;
    private final String commitProofSha256;
    private final long registryVersion;
    private final long absoluteExpiryMillis;
    private final ActiveRegistrationOutcome outcome;
    private final long localAofCount;
    private final long replicaAofCount;

    private ActiveRegistrationReceipt(
        GameSessionAccountDelegationRegistryRecord record,
        String canonicalActiveRecordSha256,
        String commitProofSha256,
        long absoluteExpiryMillis,
        ActiveRegistrationOutcome outcome,
        long localAofCount,
        long replicaAofCount) {
      Objects.requireNonNull(record, "Verified active registry record is required");
      if (!"active".equals(record.state())
          || record.registryVersion() != 2L
          || !SHA256.matcher(canonicalActiveRecordSha256).matches()
          || !SHA256.matcher(commitProofSha256).matches()
          || absoluteExpiryMillis <= 0L
          || localAofCount < 1L
          || replicaAofCount < 1L) {
        throw unavailable();
      }
      this.tokenKey = TOKEN_KEY_PREFIX + record.tokenHash();
      this.tokenHash = record.tokenHash();
      this.operationId = record.operationId();
      this.requestId = record.requestId();
      this.accountId = record.accountId();
      this.canonicalActiveRecordSha256 = canonicalActiveRecordSha256;
      this.commitProofSha256 = commitProofSha256;
      this.registryVersion = record.registryVersion();
      this.absoluteExpiryMillis = absoluteExpiryMillis;
      this.outcome = Objects.requireNonNull(outcome);
      this.localAofCount = localAofCount;
      this.replicaAofCount = replicaAofCount;
    }

    public String tokenKey() {
      return tokenKey;
    }

    public String tokenHash() {
      return tokenHash;
    }

    public String operationId() {
      return operationId;
    }

    public String requestId() {
      return requestId;
    }

    public String accountId() {
      return accountId;
    }

    public String canonicalActiveRecordSha256() {
      return canonicalActiveRecordSha256;
    }

    public String commitProofSha256() {
      return commitProofSha256;
    }

    public long registryVersion() {
      return registryVersion;
    }

    public long absoluteExpiryMillis() {
      return absoluteExpiryMillis;
    }

    public ActiveRegistrationOutcome outcome() {
      return outcome;
    }

    public long localAofCount() {
      return localAofCount;
    }

    public long replicaAofCount() {
      return replicaAofCount;
    }

    @Override
    public String toString() {
      return "ActiveRegistrationReceipt[redacted]";
    }
  }

  private record Acknowledgement(long localAofCount, long replicaAofCount) {}

  private record SelectedProjectionScript(
      String resourcePath, String sha256, String redisSha1, byte[] source) {
    private SelectedProjectionScript {
      source = source.clone();
    }
  }

  public enum ProjectionPublicationOutcome {
    PUBLISHED,
    EXACT_RETRY
  }

  public static final class AccountCoordinationRedisException extends IllegalStateException {
    private AccountCoordinationRedisException() {
      super("Account Coordination Redis operation is unavailable or ambiguous");
    }
  }

  /** Metadata-only observation of a Redis ACTIVE record; it does not authenticate a caller. */
  public static final class ActiveRegistryReadback {
    private final String tokenHash;
    private final String accountId;
    private final String jti;
    private final long tokenExpiryEpochSecond;
    private final long absoluteExpiryMillis;
    private final String canonicalPendingRecordSha256;

    private ActiveRegistryReadback(
        String tokenHash,
        String accountId,
        String jti,
        long tokenExpiryEpochSecond,
        long absoluteExpiryMillis,
        String canonicalPendingRecordSha256) {
      this.tokenHash = Objects.requireNonNull(tokenHash);
      this.accountId = Objects.requireNonNull(accountId);
      this.jti = Objects.requireNonNull(jti);
      this.tokenExpiryEpochSecond = tokenExpiryEpochSecond;
      this.absoluteExpiryMillis = absoluteExpiryMillis;
      this.canonicalPendingRecordSha256 = Objects.requireNonNull(canonicalPendingRecordSha256);
    }

    public String tokenHash() {
      return tokenHash;
    }

    public String accountId() {
      return accountId;
    }

    public String jti() {
      return jti;
    }

    public long tokenExpiryEpochSecond() {
      return tokenExpiryEpochSecond;
    }

    public long absoluteExpiryMillis() {
      return absoluteExpiryMillis;
    }

    public String canonicalPendingRecordSha256() {
      return canonicalPendingRecordSha256;
    }

    @Override
    public String toString() {
      return "ActiveRegistryReadback[redacted]";
    }
  }

  private enum WaitAofCommand implements ProtocolKeyword {
    INSTANCE;

    private static final byte[] BYTES = ascii("WAITAOF");

    @Override
    public byte[] getBytes() {
      return BYTES.clone();
    }

    @Override
    public String toString() {
      return "WAITAOF";
    }
  }
}
