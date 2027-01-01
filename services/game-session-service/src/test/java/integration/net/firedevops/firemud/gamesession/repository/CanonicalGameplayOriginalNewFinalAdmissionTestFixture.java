package net.firedevops.firemud.gamesession.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.Selector;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleGrpcCodec;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationLifecycleConsequence;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationOutcome;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRegionResponse;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationResponse;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRoom;

/** Controlled signer/JWKS inputs; this fixture does not supply Account issuance authority. */
final class CanonicalGameplayOriginalNewFinalAdmissionTestFixture implements AutoCloseable {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
  private final CanonicalGameplayOriginalNewCandidate candidate;
  private final AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewCredential credential;
  private final CanonicalGameplayOriginalNewBoundCredentialVerifier verifier;
  private final String jwt;
  private final byte[] handle = new byte[32];

  CanonicalGameplayOriginalNewFinalAdmissionTestFixture(
      CanonicalGameplayOriginalNewCandidate candidate, Clock clock) throws Exception {
    this.candidate = candidate;
    RANDOM.nextBytes(handle);
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(3072);
    KeyPair keys = generator.generateKeyPair();
    UUID boundJti = UUID.randomUUID();
    var lease = candidate.leaseEvidence().carrier();
    long now = clock.instant().getEpochSecond();
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("iss", GameSessionAccountDelegationProfile.ISSUER);
    claims.put("sub", candidate.bindingIdentity().accountId().toString());
    claims.put("accountId", candidate.bindingIdentity().accountId().toString());
    claims.put("tenantId", candidate.bindingIdentity().tenantId().toString());
    claims.put("aud", GameSessionAccountDelegationProfile.AUDIENCE);
    claims.put("jti", boundJti.toString());
    claims.put("iat", now);
    claims.put("nbf", now);
    claims.put("exp", now + 240L);
    claims.put("tokenGeneration", "1");
    claims.put("issuanceFence", lease.get("issuanceFence"));
    claims.put("authorityTuple", lease.get("authorityTuple"));
    claims.put(
        "membershipVersion",
        ((Map<?, ?>) lease.get("membershipBaseline")).get("membershipVersion"));
    String input =
        base64(
                "{\"alg\":\"RS256\",\"kid\":\"controlled-final-proof\",\"typ\":\"JWT\"}"
                    .getBytes(StandardCharsets.UTF_8))
            + "."
            + base64(JSON.writeValueAsBytes(claims));
    Signature signature = Signature.getInstance("SHA256withRSA");
    signature.initSign(keys.getPrivate());
    signature.update(input.getBytes(StandardCharsets.US_ASCII));
    jwt = input + "." + base64(signature.sign());
    credential =
        AccountGameplayAdmissionLeaseGrpcCodec.originalNewCredential(
            jwt,
            handle,
            UUID.randomUUID(),
            boundJti,
            hash(jwt.getBytes(StandardCharsets.US_ASCII)),
            Long.parseLong((String) lease.get("issuanceFence")),
            UUID.fromString((String) lease.get("leaseId")),
            candidate.leaseEvidence().leaseFence().longValueExact(),
            "42",
            canonicalHash(lease.get("outboxCheckpoints")));

    var pin =
        new AccountPublicJwksCache.SourceIdentity(
            "test",
            "controlled-cluster",
            UUID.randomUUID().toString(),
            "test",
            UUID.randomUUID().toString(),
            UUID.randomUUID().toString(),
            "controlled-binding",
            "https://kubernetes.example:6443",
            "a".repeat(64));
    RSAPublicKey publicKey = (RSAPublicKey) keys.getPublic();
    byte[] jwks =
        JSON.writeValueAsBytes(
            Map.of(
                "keys",
                List.of(
                    Map.of(
                        "kty",
                        "RSA",
                        "use",
                        "sig",
                        "alg",
                        "RS256",
                        "kid",
                        "controlled-final-proof",
                        "n",
                        base64(unsigned(publicKey.getModulus().toByteArray())),
                        "e",
                        base64(unsigned(publicKey.getPublicExponent().toByteArray()))))));
    var cache =
        new AccountPublicJwksCache(
            () -> new AccountPublicJwksCache.PublicJwksSnapshot(pin, jwks),
            pin,
            clock,
            Duration.ofSeconds(30));
    verifier = new CanonicalGameplayOriginalNewBoundCredentialVerifier(cache, clock);
  }

  CanonicalGameplayOriginalNewAuthenticatedSession.Template template() {
    return CanonicalGameplayOriginalNewAuthenticatedSession.template(
        candidate, credential, verifier, 120_000L);
  }

  static net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution
      controlledCapacity(
          CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
          Clock clock) {
    return controlledCapacityForOrigin(
        source,
        clock,
        UUID.fromString((String) source.candidate().leaseEvidence().carrier().get("requestId")));
  }

  /** Controlled alternate origin for SQL custody/budget proofs, never a new lease credential. */
  static net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution
      controlledCapacityForOrigin(
          CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
          Clock clock,
          UUID requestId) {
    var candidate = source.candidate();
    var b = candidate.bindingIdentity();
    var t = candidate.targetEvidence();
    var player =
        new net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.PlayerContext(
            b.accountId(),
            b.tenantId(),
            b.playableStateNamespaceId(),
            b.gameInstanceId(),
            b.characterId(),
            UUID.fromString(b.sessionId()),
            t.realmId(),
            requestId,
            "SHARED");
    var now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    Map<String, Object> target = new LinkedHashMap<>();
    target.put("targetClass", "PUBLIC_PRODUCTION");
    target.put("characterCreationPolicy", "PRESEEDED_ONLY");
    target.put("targetNamespace", t.targetNamespace());
    target.put("tenantId", b.tenantId().toString());
    target.put("tenantSlug", t.tenantSlug());
    target.put("worldSlug", t.worldSlug());
    target.put("realmId", t.realmId().toString());
    target.put("realmSlug", t.realmSlug());
    target.put("playableStateNamespaceId", b.playableStateNamespaceId().toString());
    target.put("playableStateScope", "SHARED");
    target.put("gameInstanceId", b.gameInstanceId().toString());
    target.put("canonicalVersionId", t.canonicalVersionId().toString());
    target.put("catalogRevision", Long.toString(t.catalogRevision()));
    target.put("pointerVersion", Long.toString(t.pointerVersion()));
    target.put("activeWorldEpoch", Long.toString(t.activeWorldEpoch()));
    target.put("evaluatedAt", now.minusSeconds(1).toString());
    target.put("connectScopeExpiresAt", now.plusSeconds(120).toString());
    var request =
        net.firedevops.firemud.common.account.capacity.CapacityAdmissionTestFixture
            .playerRequestFor(
                player,
                candidate.bindingDecisionId(),
                UUID.randomUUID(),
                t.targetNamespace(),
                target,
                now);
    var reservation =
        new net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result(
            request.identity(),
            request.admissionAttemptId(),
            1,
            request.mutationDigest(),
            UUID.randomUUID(),
            1,
            request.evidence().expiresAt(),
            net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State.RESERVED,
            request.evidence().snapshotIdentity(),
            request.evidence().evaluationIdentity());
    return new net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution(
        request,
        reservation,
        candidate.bindingDecisionId(),
        source.candidateDigest(),
        "controlled-owner",
        source.regionAcknowledgement().executorFence().longValueExact());
  }

  Selector selector() throws Exception {
    var lease = candidate.leaseEvidence().carrier();
    return new Selector(
        UUID.fromString((String) lease.get("requestId")),
        candidate.bindingIdentity().accountId(),
        candidate.bindingIdentity().tenantId(),
        UUID.fromString(candidate.bindingIdentity().sessionId()),
        candidate.bindingDecisionId(),
        UUID.fromString((String) lease.get("leaseId")),
        candidate.leaseEvidence().leaseFence().longValueExact(),
        hash(candidate.leaseEvidence().canonicalJson().getBytes(StandardCharsets.UTF_8)),
        credential.tokenSha256(),
        1L,
        credential.issuanceFence(),
        canonicalHash(lease.get("bindingScope")),
        canonicalHash(lease.get("membershipBaseline")),
        canonicalHash(lease.get("outboxCheckpoints")),
        hash(handle));
  }

  AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage lineage() throws Exception {
    var proof = selector();
    return new AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage(
        credential.lineageId(),
        proof.originalLeaseId(),
        proof.originalLeaseFence(),
        proof.originalLeaseEvidenceSha256(),
        proof.tokenSha256(),
        proof.tokenGeneration(),
        proof.issuanceFence());
  }

  Selector wrongTokenSelector() throws Exception {
    var original = selector();
    String wrongHash =
        original.tokenSha256().equals("f".repeat(64)) ? "e".repeat(64) : "f".repeat(64);
    return new Selector(
        original.requestId(),
        original.accountId(),
        original.tenantId(),
        original.sessionId(),
        original.bindingDecisionId(),
        original.originalLeaseId(),
        original.originalLeaseFence(),
        original.originalLeaseEvidenceSha256(),
        wrongHash,
        original.tokenGeneration(),
        original.issuanceFence(),
        original.bindingScopeSha256(),
        original.membershipBaselineSha256(),
        original.checkpointsSha256(),
        original.rebindHandleSha256());
  }

  String jwt() {
    return jwt;
  }

  String initialLoginJti() {
    return (String)
        ((Map<?, ?>) candidate.leaseEvidence().carrier().get("tokenIdentityEvidence"))
            .get("tokenJti");
  }

  UUID boundJti() {
    return credential.tokenJti();
  }

  private static String canonicalHash(Object value) throws Exception {
    return hash(Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value)));
  }

  private static String hash(byte[] value) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
  }

  private static String base64(byte[] value) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
  }

  private static byte[] unsigned(byte[] value) {
    return value.length > 1 && value[0] == 0 ? Arrays.copyOfRange(value, 1, value.length) : value;
  }

  /** Real authenticated client decoding over controlled World/Entity response DTOs and test PKI. */
  static final class ControlledRegionSources implements AutoCloseable {
    enum WorldRead {
      NONE(null),
      PLACEMENT("ReadInitialPlayerLocationRegion"),
      LIFECYCLE("ReadWorldCanonicalInstanceLifecycle");

      private final String rpcMethod;

      WorldRead(String rpcMethod) {
        this.rpcMethod = rpcMethod;
      }
    }

    final java.util.concurrent.CountDownLatch withheldReadEntered =
        new java.util.concurrent.CountDownLatch(1);
    volatile WorldRead withholdWorldRead = WorldRead.NONE;

    volatile Deadline dispatchedWorldReadDeadline;
    volatile Runnable beforeEntityReply = () -> {};
    volatile Runnable beforePlacementReply = () -> {};

    final CanonicalInitialPlayerLocationRequest request;
    private final Map<String, Placement> placements = new ConcurrentHashMap<>();
    private final Map<UUID, CanonicalInitialPlayerLocationRequest> requestsByTransition =
        new ConcurrentHashMap<>();
    private final AtomicLong nextAdditionalRuntimeEntityId = new AtomicLong(7302L);
    private final Placement originalPlacement;
    final net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver
        resolver;
    final net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient
        entity;
    private final net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient
        placement;
    private final net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleClient
        lifecycle;
    private final io.grpc.Server worldServer;
    private final io.grpc.Server entityServer;

    ControlledRegionSources(
        org.jooq.DSLContext dsl,
        CanonicalGameplayAdmissionDecision first,
        CanonicalGameplayAdmissionDecision second,
        java.nio.file.Path directory)
        throws Exception {
      this(dsl, requireIndependentSharedFixture(first, second), directory);
      try {
        var target = second.targetEvidence();
        var identity = second.candidate();
        var secondRequest =
            request.toBuilder()
                .setPlacementOperationUuid(UUID.randomUUID().toString())
                .setCanonicalAccountUuid(identity.accountId().toString())
                .setCharacterUuid(identity.characterId().toString())
                .setAssignmentUuid(UUID.randomUUID().toString())
                .setInitialAdmissionHoldUuid(target.holdId().toString())
                .setInitialAdmissionHoldFence(target.holdFence().toString())
                .setInitialAdmissionRequestId(target.initialAdmissionRequestId())
                .setInitialAdmissionRequestDigest(target.initialAdmissionRequestDigest())
                .setActiveLifecycleEpoch(target.activeWorldEpoch())
                .setTerminalProofDigest(target.ownerProofDigest())
                .setCommittedPointerVersion(target.pointerVersion())
                .setAuditEventId(target.auditEventId())
                .build();
        requestsByTransition.put(
            second.bindingDecisionId(), registerAdditionalPlacement(secondRequest));
      } catch (RuntimeException | Error failure) {
        closeAfterSetupFailure(failure, this);
        throw failure;
      }
    }

    private static CanonicalGameplayAdmissionDecision requireIndependentSharedFixture(
        CanonicalGameplayAdmissionDecision first, CanonicalGameplayAdmissionDecision second) {
      var identity = first.candidate();
      var added = second.candidate();
      var target = first.targetEvidence();
      var addedTarget = second.targetEvidence();
      if (!target.targetNamespace().equals(addedTarget.targetNamespace())
          || !identity.tenantId().equals(added.tenantId())
          || !identity.gameInstanceId().equals(added.gameInstanceId())
          || !identity.regionId().equals(added.regionId())
          || !identity.playableStateNamespaceId().equals(added.playableStateNamespaceId())
          || !target.realmId().equals(addedTarget.realmId())
          || !target.canonicalVersionId().equals(addedTarget.canonicalVersionId())
          || identity.characterId().equals(added.characterId())
          || identity.sessionId().equals(added.sessionId())
          || first.bindingDecisionId().equals(second.bindingDecisionId())) {
        throw new IllegalArgumentException(
            "Controlled region candidates must be independent on the same exact fixture target");
      }
      return first;
    }

    CanonicalInitialPlayerLocationRequest request(UUID transitionId) {
      var registered = requestsByTransition.get(transitionId);
      if (registered == null) throw new IllegalArgumentException("Unknown controlled transition");
      return registered;
    }

    ControlledRegionSources(
        org.jooq.DSLContext dsl,
        net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision decision,
        java.nio.file.Path directory)
        throws Exception {
      var target = decision.targetEvidence();
      var identity = decision.candidate();
      String namespace = target.targetNamespace();
      String caller = "spiffe://firemud/ns/" + namespace + "/sa/game-session-service";
      var pki =
          net.firedevops.firemud.test.LoopbackMtlsTestPki.createInProcess(
              "Controlled final component source CA",
              new net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec(
                  "client", caller, false),
              new net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec(
                  "world",
                  "spiffe://firemud/ns/" + namespace + "/sa/world-management-service",
                  true),
              new net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec(
                  "entity",
                  "spiffe://firemud/ns/" + namespace + "/sa/entity-management-service",
                  true));
      String bindingJson =
          dsl.fetchSingle(
                  "SELECT complete_launch_binding_evidence::text FROM game_session_canonical_instance_launch"
                      + " WHERE game_instance_uuid = ?",
                  identity.gameInstanceId())
              .get(0, String.class);
      var seededBinding =
          tools.jackson.databind.json.JsonMapper.builder()
              .build()
              .readValue(
                  bindingJson,
                  net.firedevops.firemud.common.gamedesign.CompleteLaunchBindingEvidence.class);
      var descriptor = seededBinding.descriptor();
      // The shared GS runtime deliberately retains a minimal schema-1 launch release. It has no
      // World selector. Decode the separately retained complete publication fixture instead and
      // construct a distinct controlled World lifecycle binding through the canonical APIs. No
      // seeded launch bytes or receipt are rewritten or claimed as genuine World publication.
      byte[] policyBytes =
          java.util.Objects.requireNonNull(
              dsl.fetchSingle(
                      "SELECT complete_policy_set_evidence FROM game_session_canonical_realm_catalog"
                          + " WHERE target_namespace = ? AND canonical_tenant_id = ? AND realm_id = ?",
                      namespace,
                      identity.tenantId(),
                      target.realmId())
                  .get(0, byte[].class),
              "Controlled complete publication fixture is required");
      var publishedSet =
          net.firedevops.firemud.common.gamedesign.RealmPolicyPublishedEvidenceCodec.decode(
              policyBytes);
      var publishedRelease =
          net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalEvidence.fromStored(
                  publishedSet.terminalEvidenceBytes())
              .releaseContent();
      var worldSelector = publishedRelease.worldStartLocationEvidence();
      var participants =
          publishedRelease.participantDigests().stream()
              .map(participant ->
                  new net.firedevops.firemud.common.gamedesign
                      .AuthoredWorldReleaseAttestationEvidence.Participant(
                      participant.participantKey(),
                      participant.scopeValue(),
                      false,
                      null,
                      participant.appliedCommitId(),
                      participant.contentDigest(),
                      participant.digestSchemaVersion(),
                      participant.abilitySchemaDigest() != null,
                      participant.abilitySchemaDigest()))
              .toList();
      var release =
          net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence.create(
              descriptor.targetNamespace(),
              descriptor.resultDigest(),
              descriptor.canonicalTenantId(),
              publishedRelease.canonicalVersionId(),
              descriptor.worldSlug(),
              descriptor.authoredWorldSourceOperationId(),
              descriptor.authoredWorldSourceEvidenceDigest(),
              descriptor.launchDescriptorId(),
              descriptor.publishedReleaseBundleRef(),
              descriptor.versionStateEpoch(),
              publishedRelease.publishWorkflowId(),
              worldSelector.request().appliedCommitId(),
              participants,
              publishedRelease.manifestHash(),
              publishedRelease.manifestSchemaVersion(),
              publishedRelease.requiredManifestAssetKeys(),
              publishedRelease.artifactDigests(),
              publishedRelease.commandDefinitions(),
              descriptor.generationConfigRevision(),
              worldSelector);
      var binding =
          new net.firedevops.firemud.common.gamedesign.CompleteLaunchBindingEvidence(
              descriptor, release);
      var selector =
          net.firedevops.firemud.common.world.WorldDraftStartLocationEvidence.fromStored(
              worldSelector.selectorReceiptBytes());
      UUID placementId = UUID.randomUUID();
      UUID assignment = UUID.randomUUID();
      var wireTarget =
          net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget
              .newBuilder()
              .setCanonicalTenantUuid(identity.tenantId().toString())
              .setRealmUuid(target.realmId().toString())
              .setWorldSlug(target.worldSlug())
              .setRealmSlug(target.realmSlug())
              .setGameInstanceId(identity.gameInstanceId().toString())
              .setCatalogRevision(target.catalogRevision())
              .setCanonicalVersionUuid(target.canonicalVersionId().toString())
              .setFrozenPolicyDigest("a".repeat(64))
              .setPublishedReleaseBundleRef(descriptor.publishedReleaseBundleRef())
              .setPlayableStateNamespaceUuid(identity.playableStateNamespaceId().toString())
              .setPlayableStateScope(
                  net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                      .PLAYABLE_STATE_SCOPE_SHARED)
              .build();
      request =
          CanonicalInitialPlayerLocationRequest.newBuilder()
              .setSchemaVersion(1)
              .setPlacementOperationUuid(placementId.toString())
              .setExpectedTarget(wireTarget)
              .setCanonicalAccountUuid(identity.accountId().toString())
              .setCharacterUuid(identity.characterId().toString())
              .setAssignmentUuid(assignment.toString())
              .setAssignmentIntentDigest("b".repeat(64))
              .setInitialAdmissionHoldUuid(target.holdId().toString())
              .setInitialAdmissionHoldFence(target.holdFence().toString())
              .setInitialAdmissionRequestId(target.initialAdmissionRequestId())
              .setInitialAdmissionRequestDigest(target.initialAdmissionRequestDigest())
              .setActiveLifecycleEpoch(target.activeWorldEpoch())
              .setTerminalProofDigest(target.ownerProofDigest())
              .setCommittedPointerVersion(target.pointerVersion())
              .setAuditEventId(target.auditEventId())
              .build();
      UUID lifecycleReadId =
          WorldCanonicalInstanceLifecycleEvidence.initialLocationReadRequestId(placementId);
      var lifecycleRequest =
          new WorldCanonicalInstanceLifecycleEvidence.Request(
              1,
              lifecycleReadId,
              namespace,
              identity.tenantId(),
              target.worldSlug(),
              identity.gameInstanceId(),
              identity.playableStateNamespaceId(),
              "SHARED",
              true,
              descriptor.controlPlaneRequestId(),
              target.canonicalVersionId(),
              descriptor.requestDigest(),
              descriptor.resultDigest(),
              release.evidenceDigest());
      UUID canonicalRegion = UUID.randomUUID();
      var evidence =
          new WorldCanonicalInstanceLifecycleEvidence(
              lifecycleRequest,
              binding,
              selector.startLocation(),
              1042L,
              "ACTIVE",
              target.activeWorldEpoch(),
              0L,
              UUID.randomUUID(),
              selector.graphDigest().substring(7),
              "sha256:" + "e".repeat(64),
              Map.of(canonicalRegion, identity.regionId()));
      originalPlacement = registerPlacement(request, evidence, 7301L);
      requestsByTransition.put(decision.bindingDecisionId(), request);
      var worldPlacementService =
          new net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationServiceGrpc
              .CanonicalInitialPlayerLocationServiceImplBase() {
            @Override
            public void readInitialPlayerLocationRegion(
                net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest
                    incoming,
                io.grpc.stub.StreamObserver<
                        net.firedevops.firemud.worldmanagement.v1
                            .CanonicalInitialPlayerLocationRegionResponse>
                    response) {
              var placement = placements.get(incoming.getPlacementOperationUuid());
              if (!isPeer(caller) || placement == null || !placement.request().equals(incoming)) {
                response.onError(io.grpc.Status.PERMISSION_DENIED.asRuntimeException());
                return;
              }
              if (withholdWorldRead == WorldRead.PLACEMENT) {
                withheldReadEntered.countDown();
                return;
              }
              beforePlacementReply.run();
              response.onNext(placement.observation());
              response.onCompleted();
            }
          };
      var worldLifecycleService =
          new net.firedevops.firemud.worldmanagement.v1
              .WorldCanonicalInstanceLifecycleReadServiceGrpc
              .WorldCanonicalInstanceLifecycleReadServiceImplBase() {
            @Override
            public void readWorldCanonicalInstanceLifecycle(
                net.firedevops.firemud.worldmanagement.v1.ReadWorldCanonicalInstanceLifecycleRequest
                    incoming,
                io.grpc.stub.StreamObserver<
                        net.firedevops.firemud.worldmanagement.v1
                            .ReadWorldCanonicalInstanceLifecycleResponse>
                    response) {
              if (!isPeer(caller)) {
                response.onError(io.grpc.Status.PERMISSION_DENIED.asRuntimeException());
                return;
              }
              final WorldCanonicalInstanceLifecycleEvidence.Request requested;
              try {
                requested = WorldCanonicalInstanceLifecycleGrpcCodec.fromRequest(incoming);
              } catch (IllegalArgumentException invalid) {
                response.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException());
                return;
              }
              var evidence =
                  placements.values().stream()
                      .map(Placement::lifecycle)
                      .filter(capture -> capture.request().equals(requested))
                      .findFirst()
                      .orElse(null);
              if (evidence == null) {
                response.onError(io.grpc.Status.PERMISSION_DENIED.asRuntimeException());
                return;
              }
              if (withholdWorldRead == WorldRead.LIFECYCLE) {
                withheldReadEntered.countDown();
                return;
              }
              response.onNext(
                  WorldCanonicalInstanceLifecycleGrpcCodec.toResponse(requested, evidence));
              response.onCompleted();
            }
          };
      var entityService =
          new net.firedevops.firemud.entitymanagement.v1
              .CanonicalPreseededActorAssignmentServiceGrpc
              .CanonicalPreseededActorAssignmentServiceImplBase() {
            @Override
            public void readPreseededActorRuntimeReference(
                net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorRuntimeReferenceRequest
                    incoming,
                io.grpc.stub.StreamObserver<
                        net.firedevops.firemud.entitymanagement.v1
                            .ReadPreseededActorRuntimeReferenceResponse>
                    response) {
              var placement =
                  placements.values().stream()
                      .filter(entry ->
                          entry.request().getAssignmentUuid().equals(incoming.getAssignmentUuid()))
                      .findFirst()
                      .orElse(null);
              if (!isPeer(caller)
                  || placement == null
                  || !incoming.getExpectedTarget().equals(placement.request().getExpectedTarget())
                  || !incoming
                      .getCanonicalAccountUuid()
                      .equals(placement.request().getCanonicalAccountUuid())
                  || !incoming.getCharacterUuid().equals(placement.request().getCharacterUuid())
                  || !incoming
                      .getIntentDigest()
                      .equals(placement.request().getAssignmentIntentDigest())) {
                response.onError(io.grpc.Status.PERMISSION_DENIED.asRuntimeException());
                return;
              }
              beforeEntityReply.run();
              response.onNext(
                  net.firedevops.firemud.entitymanagement.v1
                      .ReadPreseededActorRuntimeReferenceResponse.newBuilder()
                      .setSchemaVersion(1)
                      .setExpectedTarget(wireTarget)
                      .setAssignmentUuid(incoming.getAssignmentUuid())
                      .setCanonicalAccountUuid(incoming.getCanonicalAccountUuid())
                      .setCharacterUuid(incoming.getCharacterUuid())
                      .setIntentDigest(incoming.getIntentDigest())
                      .setPublishedOwnerProofDigest(target.ownerProofDigest().substring(7))
                      .setRuntimeEntityId(placement.runtimeEntityId())
                      .setProjectionGeneration(1L)
                      .setProjectionFence(1L)
                      .setCorePayload(
                          net.firedevops.firemud.entitymanagement.v1
                              .PreseededActorAssignmentCorePayload.newBuilder()
                              .setActorKind(
                                  net.firedevops.firemud.entitymanagement.v1
                                      .CanonicalGameplayRosterActorKind
                                      .CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                              .setDisplayName("Controlled Final Component Player"))
                      .build());
              response.onCompleted();
            }
          };
      var acquired = new ArrayDeque<AutoCloseable>();
      try {
        worldServer = server(pki, "world", worldPlacementService, worldLifecycleService);
        acquired.push(() -> stopSetupServer(worldServer));
        entityServer = server(pki, "entity", entityService);
        acquired.push(() -> stopSetupServer(entityServer));
        var endpoints = new net.firedevops.firemud.common.config.ServiceEndpointsProperties();
        endpoints.setWorldManagementService("localhost:" + worldServer.getPort());
        endpoints.setEntityManagementService("localhost:" + entityServer.getPort());
        var tls = pki.clientProperties(directory, pki.identity("client"));
        var channels =
            new GrpcChannelFactory() {
              @Override
              public ManagedChannel buildChannel(
                  String target,
                  int defaultPort,
                  CommonGrpcClientProperties properties,
                  boolean keepAlive)
                  throws SSLException {
                var channel = super.buildChannel(target, defaultPort, properties, keepAlive);
                if (!target.equals(endpoints.getWorldManagementService())) return channel;
                return observeWorldReadDeadline(channel);
              }
            };
        placement =
            new net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient(
                endpoints, tls, channels, namespace);
        acquired.push(placement);
        lifecycle =
            new net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleClient(
                endpoints, tls, channels, namespace);
        acquired.push(lifecycle);
        entity =
            new net.firedevops.firemud.gamesession.client
                .CanonicalPreseededActorRuntimeReferenceClient(endpoints, tls, channels, namespace);
        acquired.push(entity);
        placement.init();
        lifecycle.init();
        entity.init();
        resolver =
            new net.firedevops.firemud.gamesession.service
                .CanonicalInitialPlayerLocationRegionResolver(
                placement,
                new net.firedevops.firemud.gamesession.service
                    .CanonicalRegionBootstrapAssignmentResolver(lifecycle));
      } catch (Exception | Error setupFailure) {
        for (var resource : acquired) {
          closeAfterSetupFailure(setupFailure, resource);
        }
        throw setupFailure;
      }
    }

    private ManagedChannel observeWorldReadDeadline(ManagedChannel channel) {
      return new ManagedChannel() {
        private volatile ManagedChannel delegate = channel;

        @Override
        public <RequestT, ResponseT> ClientCall<RequestT, ResponseT> newCall(
            MethodDescriptor<RequestT, ResponseT> method, CallOptions options) {
          var selected = withholdWorldRead;
          if (selected != null && method.getBareMethodName().equals(selected.rpcMethod))
            dispatchedWorldReadDeadline = options.getDeadline();
          return delegate.newCall(method, options);
        }

        @Override
        public String authority() {
          return delegate.authority();
        }

        @Override
        public ManagedChannel shutdown() {
          delegate = delegate.shutdown();
          return this;
        }

        @Override
        public ManagedChannel shutdownNow() {
          delegate = delegate.shutdownNow();
          return this;
        }

        @Override
        public boolean isShutdown() {
          return delegate.isShutdown();
        }

        @Override
        public boolean isTerminated() {
          return delegate.isTerminated();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
          return delegate.awaitTermination(timeout, unit);
        }
      };
    }

    CanonicalInitialPlayerLocationRequest registerSecondPlacement(UUID characterId) {
      UUID placementId = UUID.randomUUID();
      var secondRequest =
          request.toBuilder()
              .setPlacementOperationUuid(placementId.toString())
              .setCharacterUuid(characterId.toString())
              .setAssignmentUuid(UUID.randomUUID().toString())
              .build();
      return registerAdditionalPlacement(secondRequest);
    }

    private CanonicalInitialPlayerLocationRequest registerAdditionalPlacement(
        CanonicalInitialPlayerLocationRequest secondRequest) {
      UUID placementId = UUID.fromString(secondRequest.getPlacementOperationUuid());
      var original = originalPlacement.lifecycle();
      var selected = original.request();
      var lifecycleRequest =
          new WorldCanonicalInstanceLifecycleEvidence.Request(
              selected.schemaVersion(),
              WorldCanonicalInstanceLifecycleEvidence.initialLocationReadRequestId(placementId),
              selected.targetNamespace(),
              selected.canonicalTenantId(),
              selected.worldSlug(),
              selected.canonicalGameInstanceId(),
              selected.playableStateNamespaceId(),
              selected.playableStateScope(),
              selected.publicProduction(),
              selected.controlPlaneRequestId(),
              selected.canonicalVersionId(),
              selected.expectedDescriptorRequestDigest(),
              selected.expectedDescriptorResultDigest(),
              selected.expectedReleaseAttestationDigest());
      var lifecycleEvidence =
          new WorldCanonicalInstanceLifecycleEvidence(
              lifecycleRequest,
              original.launchBinding(),
              original.startLocation(),
              original.runtimeRoomInstanceId(),
              original.lifecycleStatus(),
              original.lifecycleEpoch(),
              original.rowVersion(),
              original.captureId(),
              original.graphSha256(),
              original.preparationInputDigest(),
              original.operationalRegionAssignments());
      return registerPlacement(
              secondRequest, lifecycleEvidence, nextAdditionalRuntimeEntityId.getAndIncrement())
          .request();
    }

    private Placement registerPlacement(
        CanonicalInitialPlayerLocationRequest request,
        WorldCanonicalInstanceLifecycleEvidence evidence,
        long runtimeEntityId) {
      var room = evidence.startLocation();
      var region = evidence.operationalRegionAssignments().entrySet().iterator().next();
      var placementResult =
          CanonicalInitialPlayerLocationResponse.newBuilder()
              .setSchemaVersion(1)
              .setPlacementOperationUuid(request.getPlacementOperationUuid())
              .setRequestDigest("sha256:" + "d".repeat(64))
              .setCanonicalAccountUuid(request.getCanonicalAccountUuid())
              .setCharacterUuid(request.getCharacterUuid())
              .setAssignmentUuid(request.getAssignmentUuid())
              .setAssignmentIntentDigest(request.getAssignmentIntentDigest())
              .setResultDigest("sha256:" + "f".repeat(64))
              .setOutcome(
                  CanonicalInitialPlayerLocationOutcome
                      .CANONICAL_INITIAL_PLAYER_LOCATION_OUTCOME_APPLIED)
              .setStartLocation(
                  CanonicalInitialPlayerLocationRoom.newBuilder()
                      .setCanonicalTenantUuid(room.tenantId().toString())
                      .setCanonicalVersionUuid(room.versionId().toString())
                      .setRoomTemplateUuid(room.roomTemplateId().toString()))
              .setPrivateRuntimeRoomKey("1042")
              .build();
      var observation =
          CanonicalInitialPlayerLocationRegionResponse.newBuilder()
              .setSchemaVersion(1)
              .setPlacementResult(placementResult)
              .setExpectedTarget(request.getExpectedTarget())
              .setCanonicalRegionInstanceUuid(region.getKey().toString())
              .setOperationalRegionUuid(region.getValue().toString())
              .setPrivateWorldInstanceKey(7L)
              .setObservedRuntimeRoomKey(1042L)
              .setLifecycle(
                  CanonicalInitialPlayerLocationLifecycleConsequence.newBuilder()
                      .setCanonicalRequestBytes(
                          com.google.protobuf.ByteString.copyFrom(
                              evidence.request().canonicalBytes()))
                      .setLifecycleStatus(evidence.lifecycleStatus())
                      .setLifecycleEpoch(evidence.lifecycleEpoch())
                      .setRowVersion(evidence.rowVersion())
                      .setCaptureUuid(evidence.captureId().toString())
                      .setGraphSha256(evidence.graphSha256())
                      .setPreparationInputDigest(evidence.preparationInputDigest()))
              .build();
      var placement = new Placement(request, observation, evidence, runtimeEntityId);
      placements.put(request.getPlacementOperationUuid(), placement);
      return placement;
    }

    private record Placement(
        CanonicalInitialPlayerLocationRequest request,
        CanonicalInitialPlayerLocationRegionResponse observation,
        WorldCanonicalInstanceLifecycleEvidence lifecycle,
        long runtimeEntityId) {}

    private static boolean isPeer(String expected) {
      var peer = net.firedevops.firemud.common.grpc.GrpcPeerIdentity.current();
      return peer != null && expected.equals(peer.uri());
    }

    private static io.grpc.Server server(
        net.firedevops.firemud.test.LoopbackMtlsTestPki.Pki pki,
        String identity,
        io.grpc.BindableService... services)
        throws Exception {
      var factory =
          new net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory(
              "127.0.0.1:0",
              List.of(),
              pki.keyManagerFactory(pki.identity(identity)),
              pki.trustManagerFactory(),
              io.grpc.TlsServerCredentials.ClientAuth.REQUIRE,
              net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy.ordinary(),
              net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy.ORDINARY_MAXIMUM_BYTES);
      for (var service : services)
        factory.addService(
            io.grpc.ServerInterceptors.intercept(
                service, new net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor()));
      var server = factory.createServer();
      try {
        return server.start();
      } catch (Exception | Error setupFailure) {
        closeAfterSetupFailure(setupFailure, () -> stopSetupServer(server));
        throw setupFailure;
      }
    }

    private static void stopSetupServer(io.grpc.Server server) throws InterruptedException {
      server.shutdownNow();
      if (!server.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
        throw new IllegalStateException("Controlled source server did not terminate during setup");
      }
    }

    private static void closeAfterSetupFailure(Throwable failure, AutoCloseable resource) {
      try {
        resource.close();
      } catch (Exception | Error cleanupFailure) {
        if (failure != cleanupFailure) {
          failure.addSuppressed(cleanupFailure);
        }
      }
    }

    @Override
    public void close() throws Exception {
      try {
        entity.close();
      } finally {
        try {
          placement.close();
        } finally {
          try {
            lifecycle.close();
          } finally {
            worldServer.shutdownNow();
            entityServer.shutdownNow();
            if (!worldServer.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)
                || !entityServer.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
              throw new IllegalStateException("Controlled source servers did not terminate");
            }
          }
        }
      }
    }
  }

  @Override
  public void close() {
    credential.close();
    Arrays.fill(handle, (byte) 0);
  }
}
