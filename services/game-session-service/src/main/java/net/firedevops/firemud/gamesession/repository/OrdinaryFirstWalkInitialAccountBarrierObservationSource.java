package net.firedevops.firemud.gamesession.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Deadline;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureImmutableFileReader;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.BudgetedProtectedObservationChannel;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ObservationRequest;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.OwnerKind;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ProtectedObservationChannel;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.SignedObservation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.TrustedConfiguration;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkIssuerLayoutSource.Storage;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAccountInitialBarrierRedisScriptContribution;
import org.jooq.DSLContext;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The ordinary {@code playable-dev} source of the INITIAL Account barrier's signed observation.
 *
 * <p>The challenge, signature and verifier are the existing ones. The install tool's RSA public key
 * is the only thing pinned in the mounted trust file. Every other expected value comes from World's
 * current registration, so the signer cannot choose what it attests to. The fixture's trust file,
 * wire schema and key ID are refused.
 */
final class OrdinaryFirstWalkInitialAccountBarrierObservationSource {
  static final String SCHEMA_PREFIX = "firemud-playable-dev-initial-account-barrier-observation-";
  static final String KEY_ID = "playable_dev_initial_account";
  private static final String NAMESPACE = "playable-dev";
  private static final int MAX_SIGNED_BYTES = 16 * 1024;
  private static final Duration OBSERVATION_TTL = Duration.ofSeconds(10);
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final OrdinaryFirstWalkIssuerCurrentness currentness;
  private final OrdinaryFirstWalkIssuerLayoutSource layouts;
  private final CanonicalGameplayAccountInitialBarrierInitializerRepository sql;
  private final CanonicalGameplayTenantGameplayTagRepository tags;
  private final RedisScriptCatalog scripts;
  private final ProtectedObservationChannel transport;
  private final Path trustFile;
  private final Clock clock;
  private volatile RSAPublicKey pinnedKey;

  /**
   * @param privateOwner the private directory with {@code coordination.sock}, {@code trust.json}
   *     and {@code expected-digest}
   */
  OrdinaryFirstWalkInitialAccountBarrierObservationSource(
      String namespace,
      DSLContext dsl,
      OrdinaryFirstWalkIssuerCurrentness currentness,
      Path privateOwner,
      Clock clock) {
    this(
        namespace,
        dsl,
        currentness,
        privateOwner,
        new InstalledInitialAccountBarrierObservationSource(
            privateOwner.resolve("coordination.sock"), clock, SCHEMA_PREFIX),
        clock);
  }

  @SuppressFBWarnings(
      value = "CT_CONSTRUCTOR_THROW",
      justification = "The class is final and holds no partially constructed authority.")
  OrdinaryFirstWalkInitialAccountBarrierObservationSource(
      String namespace,
      DSLContext dsl,
      OrdinaryFirstWalkIssuerCurrentness currentness,
      Path privateOwner,
      ProtectedObservationChannel transport,
      Clock clock) {
    if (!NAMESPACE.equals(namespace)) throw unavailable();
    this.currentness = Objects.requireNonNull(currentness);
    this.layouts = new OrdinaryFirstWalkIssuerLayoutSource(currentness);
    this.clock = Objects.requireNonNull(clock);
    this.sql = new CanonicalGameplayAccountInitialBarrierInitializerRepository(dsl, clock);
    this.tags = new CanonicalGameplayTenantGameplayTagRepository(dsl, NAMESPACE, 1);
    this.scripts =
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayAccountInitialBarrierRedisScriptContribution()));
    this.transport = Objects.requireNonNull(transport);
    this.trustFile = privateOwner.resolve("trust.json");
  }

  /**
   * Pins the install tool's public key once. Call it while preparing the first JOIN; it is a local
   * file read and never happens again inside FINAL.
   */
  synchronized void loadTrust() {
    if (pinnedKey == null) pinnedKey = readPinnedKey(trustFile);
  }

  /**
   * The existing INITIAL Redis owner for one exact target under one current registration. Its
   * observations check that registration again before and after the signed answer.
   */
  CanonicalGameplayAccountInitialBarrierRedisOwner owner(
      Identity registration,
      CanonicalPlayableTarget target,
      Deadline deadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    if (!NAMESPACE.equals(target.targetNamespace())) throw unavailable();
    var key = pinnedKey;
    if (key == null) throw unavailable();
    var expected = layouts.prepare(registration, deadline, budget).storage();
    var trust =
        new TrustedConfiguration(
            binding(registration),
            expected.digest(),
            Map.of(KEY_ID, key),
            expected.deployment(),
            expected.coordOpsRoAclDigest(),
            expected.coordRedisConfigObservedDigest(),
            MAX_SIGNED_BYTES,
            expected.deployment().canonicalNodeSet().size(),
            OBSERVATION_TTL);
    BudgetedProtectedObservationChannel channel =
        (request, observationBudget) ->
            observe(request, observationBudget, registration, target, expected);
    return new CanonicalGameplayAccountInitialBarrierRedisOwner(
        currentness.writer(),
        scripts,
        sql,
        tags,
        new CanonicalGameplayProtectedIncarnationReceiver(sql, tags, channel, trust, clock));
  }

  private SignedObservation observe(
      ObservationRequest request,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      Identity registration,
      CanonicalPlayableTarget target,
      Storage expected) {
    var context = request.context();
    if (context.ownerKind() != OwnerKind.INITIAL_ACCOUNT_BARRIER
        || !NAMESPACE.equals(context.workloadNamespace())
        || !target.canonicalTenantId().equals(context.tenantId())
        || !target.playableStateNamespaceId().equals(context.playableStateNamespaceId())) {
      throw unavailable();
    }
    requireSame(request, budget, registration, expected);
    var signed = transport.observe(request);
    requireSame(request, budget, registration, expected);
    return signed;
  }

  private void requireSame(
      ObservationRequest request,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      Identity registration,
      Storage expected) {
    var deadline =
        Deadline.after(request.expiresAtEpochMillis() - clock.millis(), TimeUnit.MILLISECONDS);
    if (!expected.equals(
        layouts
            .prepare(
                registration,
                budget == null ? deadline : deadline.minimum(budget.operationDeadline()),
                budget)
            .storage())) {
      throw unavailable();
    }
  }

  static String binding(Identity registration) {
    return "firemud-playable-dev-initial-account:" + registration.namespaceUid();
  }

  /** Reads the closed trust file whose digest the install tool pinned beside it. */
  static RSAPublicKey readPinnedKey(Path trustFile) {
    byte[] pin = read(trustFile.resolveSibling("expected-digest"), 72);
    byte[] manifest = read(trustFile, MAX_SIGNED_BYTES);
    if (!(CanonicalGameplayIssuerMemberV2Codec.sha256(manifest) + "\n")
        .equals(new String(pin, StandardCharsets.US_ASCII))) {
      throw unavailable();
    }
    try {
      JsonNode trust = JSON.readTree(manifest);
      if (trust == null
          || !trust.isObject()
          || !Set.copyOf(trust.propertyNames())
              .equals(Set.of("schema", "attestorKeyId", "attestorPublicKeySpkiBase64"))
          || !(SCHEMA_PREFIX + "trust/v1").equals(trust.get("schema").textValue())
          || !KEY_ID.equals(trust.get("attestorKeyId").textValue())
          || !trust.get("attestorPublicKeySpkiBase64").isTextual()) {
        throw unavailable();
      }
      return (RSAPublicKey)
          KeyFactory.getInstance("RSA")
              .generatePublic(
                  new X509EncodedKeySpec(
                      Base64.getDecoder()
                          .decode(trust.get("attestorPublicKeySpkiBase64").textValue())));
    } catch (GeneralSecurityException | JacksonException | IllegalArgumentException invalid) {
      throw unavailable();
    }
  }

  private static byte[] read(Path path, int maximum) {
    return RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
        path, maximum, OrdinaryFirstWalkInitialAccountBarrierObservationSource::unavailable);
  }

  private static ObservationUnavailableException unavailable() {
    return new ObservationUnavailableException(
        "First-walk INITIAL Account observation is unavailable");
  }
}
