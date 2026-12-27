package net.firedevops.firemud.gamesession.repository;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import jdk.net.ExtendedSocketOptions;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureImmutableFileReader;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ExpectedTargetDeploymentEvidence;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ObservationRequest;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.OwnerKind;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ProtectedObservationChannel;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.SignedObservation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.TrustedConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Private installed-run transport for the existing INITIAL Account observation verifier. */
final class InstalledInitialAccountBarrierObservationSource implements ProtectedObservationChannel {
  private static final Logger LOG =
      LoggerFactory.getLogger(InstalledInitialAccountBarrierObservationSource.class);
  private static final String SCHEMA_PREFIX = "firemud-kind-initial-account-barrier-observation-";
  private static final int MAX_SIGNED_BYTES = 16 * 1024;
  private static final int MAX_WIRE_BYTES = 24 * 1024;
  private static final int MAX_NODES = 32;
  private static final Duration OBSERVATION_TTL = Duration.ofSeconds(10);
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final Path socket;
  private final Clock clock;
  private final String schemaPrefix;

  private InstalledInitialAccountBarrierObservationSource(Path socket, Clock clock) {
    this(socket, clock, SCHEMA_PREFIX);
  }

  /** The same private transport with another installation's closed wire schema. */
  InstalledInitialAccountBarrierObservationSource(Path socket, Clock clock, String schemaPrefix) {
    if (socket == null || !socket.isAbsolute() || !socket.equals(socket.normalize())) {
      throw unavailable();
    }
    this.socket = socket;
    this.clock = Objects.requireNonNull(clock);
    this.schemaPrefix = Objects.requireNonNull(schemaPrefix);
  }

  static CanonicalGameplayProtectedIncarnationReceiver compose(
      CanonicalGameplayAccountInitialBarrierInitializerRepository initialRepository,
      CanonicalGameplayTenantGameplayTagRepository tenantTags,
      Path socket,
      Path trustManifest,
      String runId,
      Clock clock) {
    byte[] pin =
        RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
            socket.resolveSibling("expected-digest"),
            72,
            InstalledInitialAccountBarrierObservationSource::unavailable);
    String expectedManifestSha256 = new String(pin, StandardCharsets.US_ASCII);
    if (!expectedManifestSha256.matches("sha256:[0-9a-f]{64}\\n")) throw unavailable();
    return new CanonicalGameplayProtectedIncarnationReceiver(
        initialRepository,
        tenantTags,
        new InstalledInitialAccountBarrierObservationSource(socket, clock),
        readTrust(trustManifest, expectedManifestSha256.strip(), runId),
        clock);
  }

  private static TrustedConfiguration readTrust(
      Path manifest, String expectedSha256, String runId) {
    byte[] bytes =
        RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
            manifest,
            MAX_SIGNED_BYTES,
            InstalledInitialAccountBarrierObservationSource::unavailable);
    try {
      String actual =
          "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
      if (!actual.equals(expectedSha256)) throw unavailable();
      JsonNode trust = JSON.readTree(bytes);
      requireFields(
          trust,
          Set.of(
              "schema",
              "attestorBinding",
              "attestorKeyId",
              "attestorPublicKeySpkiBase64",
              "acceptedAttestationDigest",
              "targetDeploymentEvidence",
              "coordOpsRoAclDigest",
              "coordRedisConfigObservedDigest"));
      if (!(SCHEMA_PREFIX + "trust/v1").equals(text(trust, "schema"))
          || !("firemud-kind-initial-account:" + runId).equals(text(trust, "attestorBinding"))) {
        throw unavailable();
      }
      var publicKey =
          (RSAPublicKey)
              KeyFactory.getInstance("RSA")
                  .generatePublic(
                      new X509EncodedKeySpec(base64(trust, "attestorPublicKeySpkiBase64")));
      return new TrustedConfiguration(
          text(trust, "attestorBinding"),
          text(trust, "acceptedAttestationDigest"),
          Map.of(text(trust, "attestorKeyId"), publicKey),
          readTarget(trust.get("targetDeploymentEvidence")),
          text(trust, "coordOpsRoAclDigest"),
          text(trust, "coordRedisConfigObservedDigest"),
          MAX_SIGNED_BYTES,
          MAX_NODES,
          OBSERVATION_TTL);
    } catch (GeneralSecurityException | JacksonException | IllegalArgumentException invalid) {
      throw unavailable();
    }
  }

  private static ExpectedTargetDeploymentEvidence readTarget(JsonNode target) {
    requireFields(
        target,
        Set.of(
            "deploymentIdentity",
            "deploymentGeneration",
            "canonicalNodeSet",
            "redisBuildIdentity",
            "luaScriptRegistryVersion",
            "luaScriptRegistryDigest",
            "startupState",
            "bootGeneration",
            "startupGeneration",
            "storageGeneration",
            "aofGeneration"));
    var nodes = target.get("canonicalNodeSet");
    if (!nodes.isArray() || nodes.size() > MAX_NODES) throw unavailable();
    var names = new ArrayList<String>(nodes.size());
    for (JsonNode node : nodes) {
      if (!node.isTextual() || node.asString().isBlank()) throw unavailable();
      names.add(node.asString());
    }
    return new ExpectedTargetDeploymentEvidence(
        text(target, "deploymentIdentity"),
        text(target, "deploymentGeneration"),
        names,
        text(target, "redisBuildIdentity"),
        text(target, "luaScriptRegistryVersion"),
        text(target, "luaScriptRegistryDigest"),
        text(target, "startupState"),
        text(target, "bootGeneration"),
        text(target, "startupGeneration"),
        text(target, "storageGeneration"),
        text(target, "aofGeneration"));
  }

  @Override
  public SignedObservation observe(ObservationRequest request) {
    long remainingMillis = request.expiresAtEpochMillis() - clock.millis();
    if (remainingMillis <= 0) {
      LOG.warn("Installed INITIAL Account observation transport failed reason=REQUEST_EXPIRED");
      throw unavailable();
    }
    long deadline =
        System.nanoTime()
            + TimeUnit.MILLISECONDS.toNanos(Math.min(remainingMillis, OBSERVATION_TTL.toMillis()));
    TransportFailure failure = TransportFailure.SOCKET_OPEN;
    try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        var selector = Selector.open()) {
      failure = TransportFailure.SOCKET_METADATA;
      var self = Files.getOwner(Path.of("/proc/self"));
      var parent = socket.getParent();
      if (parent == null) throw unavailable();
      var directory = Files.readAttributes(parent, PosixFileAttributes.class, NOFOLLOW_LINKS);
      var entry = Files.readAttributes(socket, PosixFileAttributes.class, NOFOLLOW_LINKS);
      int mode = (int) Files.getAttribute(socket, "unix:mode", NOFOLLOW_LINKS);
      if (!parent.equals(parent.toRealPath())
          || !directory.isDirectory()
          || !directory.permissions().equals(PosixFilePermissions.fromString("rwx------"))
          || !self.equals(directory.owner())
          || !self.equals(entry.owner())
          || (mode & 0170000) != 0140000) {
        throw unavailable();
      }
      failure = TransportFailure.SOCKET_CONNECT;
      channel.configureBlocking(false);
      if (!channel.connect(UnixDomainSocketAddress.of(socket))) {
        while (!channel.finishConnect()) {
          await(channel, selector, SelectionKey.OP_CONNECT, deadline);
        }
      }
      failure = TransportFailure.PEER_CREDENTIAL;
      if (!self.equals(channel.getOption(ExtendedSocketOptions.SO_PEERCRED).user())) {
        throw unavailable();
      }
      failure = TransportFailure.REQUEST_ENCODING;
      var outgoing = ByteBuffer.wrap(encodeRequest(request, schemaPrefix));
      failure = TransportFailure.REQUEST_WRITE;
      while (outgoing.hasRemaining()) {
        requireRemaining(deadline);
        if (channel.write(outgoing) == 0) await(channel, selector, SelectionKey.OP_WRITE, deadline);
      }
      failure = TransportFailure.RESPONSE_READ;
      byte[] response = readLine(channel, selector, deadline);
      requireRemaining(deadline);
      failure = TransportFailure.RESPONSE_ENVELOPE;
      return decodeResponse(response, schemaPrefix);
    } catch (IOException | IllegalArgumentException | SecurityException invalid) {
      logTransportFailure(
          invalid instanceof EOFException ? TransportFailure.RESPONSE_EOF : failure, deadline);
      throw unavailable();
    } catch (RuntimeException invalid) {
      logTransportFailure(failure, deadline);
      throw invalid;
    }
  }

  private static byte[] encodeRequest(ObservationRequest request, String schemaPrefix)
      throws IOException {
    var context = request.context();
    if (context.ownerKind() != OwnerKind.INITIAL_ACCOUNT_BARRIER) throw unavailable();
    var wire = JSON.createObjectNode();
    wire.put("schema", schemaPrefix + "request/v1");
    wire.put("attestorBinding", request.attestorBinding());
    wire.put("acceptedAttestationDigest", request.acceptedAttestationDigest());
    wire.put("observationNonce", request.nonce());
    wire.put("observationIssuedAtEpochMillis", request.issuedAtEpochMillis());
    wire.put("observationExpiresAtEpochMillis", request.expiresAtEpochMillis());
    wire.put("coordOpsRoAclDigest", request.coordOpsRoAclDigest());
    wire.put("coordRedisConfigObservedDigest", request.coordRedisConfigObservedDigest());

    var owner = wire.putObject("owner");
    owner.put("ownerKind", context.ownerKind().name());
    owner.put("initializerId", context.operationId().toString());
    owner.put("originalRequestId", context.requestId().toString());
    owner.put("originalCallerContextId", context.originalCallerContextId().toString());
    owner.put("originalAttemptFence", context.originalAttemptFence());
    owner.put("accountId", context.accountId().toString());
    owner.put("sourceControlState", context.sourceControlState());
    owner.put("sourceControlEpoch", context.sourceControlEpoch());
    owner.put("inventorySnapshotRevision", context.inventorySnapshotRevision());
    owner.put("accountLoginEvidenceDigest", context.accountLoginEvidenceDigest());
    owner.put("sourceControlDigest", context.sourceControlDigest());
    owner.put("targetDigest", context.barrierTargetDigest());

    var target = wire.putObject("target");
    target.put("targetOrdinal", context.targetOrdinal());
    target.put("tenantId", context.tenantId().toString());
    target.put("playableStateNamespaceId", context.playableStateNamespaceId().toString());
    target.put("tenantGameplayTag", context.tenantGameplayTag());
    target.put("workloadNamespace", context.workloadNamespace());
    target.put("allocationVersion", context.allocationVersion());
    wire.set("targetDeploymentEvidence", JSON.valueToTree(request.expectedEvidence()));

    byte[] bytes = Rfc8785CanonicalJson.canonicalizeStrictUtf8(wire.toString());
    if (bytes.length >= MAX_WIRE_BYTES) throw unavailable();
    return ByteBuffer.allocate(bytes.length + 1).put(bytes).put((byte) '\n').array();
  }

  static SignedObservation decodeResponse(byte[] response) {
    return decodeResponse(response, SCHEMA_PREFIX);
  }

  static SignedObservation decodeResponse(byte[] response, String schemaPrefix) {
    if (response == null || response.length == 0 || response.length >= MAX_WIRE_BYTES) {
      throw unavailable();
    }
    try {
      JsonNode envelope = JSON.readTree(response);
      requireFields(envelope, Set.of("schema", "keyId", "payloadBase64", "signatureBase64"));
      if (!(schemaPrefix + "response/v1").equals(text(envelope, "schema"))) throw unavailable();
      String keyId = text(envelope, "keyId");
      byte[] payload = base64(envelope, "payloadBase64");
      byte[] signature = base64(envelope, "signatureBase64");
      if (!keyId.matches("[A-Za-z0-9_-]{1,64}")
          || payload.length + signature.length > MAX_SIGNED_BYTES) {
        throw unavailable();
      }
      return new SignedObservation(keyId, payload, signature);
    } catch (JacksonException | IllegalArgumentException invalid) {
      throw unavailable();
    }
  }

  private static byte[] readLine(SocketChannel channel, Selector selector, long deadline)
      throws IOException {
    var line = new ByteArrayOutputStream();
    var chunk = ByteBuffer.allocate(512);
    while (line.size() < MAX_WIRE_BYTES) {
      requireRemaining(deadline);
      int count = channel.read(chunk);
      if (count < 0) throw new EOFException();
      if (count == 0) {
        await(channel, selector, SelectionKey.OP_READ, deadline);
        continue;
      }
      chunk.flip();
      while (chunk.hasRemaining()) {
        byte value = chunk.get();
        if (value == '\n') {
          if (chunk.hasRemaining()) throw unavailable();
          return line.toByteArray();
        }
        if (value < ' ' || value > '~' || line.size() >= MAX_WIRE_BYTES) {
          throw unavailable();
        }
        line.write(value);
      }
      chunk.clear();
    }
    throw unavailable();
  }

  private static void await(SocketChannel channel, Selector selector, int interest, long deadline)
      throws IOException {
    channel.register(selector, interest);
    while (selector.select(Math.max(1, TimeUnit.NANOSECONDS.toMillis(requireRemaining(deadline))))
        == 0) {
      // The selector may wake before the requested operation is ready.
    }
    selector.selectedKeys().clear();
  }

  private static long requireRemaining(long deadline) {
    long remaining = deadline - System.nanoTime();
    if (remaining <= 0 || Thread.currentThread().isInterrupted()) throw unavailable();
    return remaining;
  }

  private static void requireFields(JsonNode object, Set<String> fields) {
    if (object == null
        || !object.isObject()
        || object.size() != fields.size()
        || !object.propertyNames().containsAll(fields)) {
      throw unavailable();
    }
  }

  private static String text(JsonNode object, String key) {
    JsonNode value = object.get(key);
    if (value == null || !value.isTextual() || value.asString().isBlank()) throw unavailable();
    return value.asString();
  }

  private static byte[] base64(JsonNode object, String key) {
    String encoded = text(object, key);
    byte[] decoded = Base64.getDecoder().decode(encoded.getBytes(StandardCharsets.US_ASCII));
    if (!Base64.getEncoder().encodeToString(decoded).equals(encoded)) throw unavailable();
    return decoded;
  }

  private static ObservationUnavailableException unavailable() {
    return new ObservationUnavailableException(
        "Installed INITIAL Account observation is unavailable");
  }

  private static void logTransportFailure(TransportFailure failure, long deadline) {
    LOG.warn(
        "Installed INITIAL Account observation transport failed reason={} deadlineExpired={}",
        failure,
        deadline - System.nanoTime() <= 0);
  }

  private enum TransportFailure {
    SOCKET_OPEN,
    SOCKET_METADATA,
    SOCKET_CONNECT,
    PEER_CREDENTIAL,
    REQUEST_ENCODING,
    REQUEST_WRITE,
    RESPONSE_READ,
    RESPONSE_EOF,
    RESPONSE_ENVELOPE
  }
}
