package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorEvidence;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.OriginKind;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.OwnerProofOutcome;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.Target;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.world.CanonicalGameplayRosterOwnerReadEvidence;
import net.firedevops.firemud.common.world.CanonicalGameplayRunOwnedFixtureSourceEvidence;
import net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleClient;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;
import net.firedevops.firemud.gamesession.client.GameDesignPublishedRealmPolicyClient;
import net.firedevops.firemud.gamesession.data.RunOwnedInitialAdmissionLaunchEvidence;
import net.firedevops.firemud.gamesession.data.RunOwnedInitialAdmissionLaunchEvidenceTestFixture;
import net.firedevops.firemud.gamesession.dto.CanonicalGameInstanceLaunchAssociation;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionLaunchTarget;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionRequest;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.CanonicalRealmCatalogSnapshot;
import net.firedevops.firemud.gamesession.dto.StartSessionRequest;
import net.firedevops.firemud.gamesession.repository.GameSessionAuthoredWorldSourceRepository.IntakeReceipt;
import net.firedevops.firemud.gamesession.security.CanonicalGameplayAdmissionDecisionReadWorkloadGuard;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.impl.CanonicalGameplayAdmissionDecisionReadGrpcService;
import net.firedevops.firemud.gamesession.v1.GetPublishedRealmAdmissionOwnerReadResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/** Closed run-owned fixture variant of the Account published-realm owner-read wire contract. */
class CanonicalGameplayAdmissionPublishedFixtureCodecTest {
  private static final String NAMESPACE = "dev";
  private static final UUID TENANT = UUID.fromString("9db3ab6f-cc09-49d2-8f93-84484397a120");
  private static final UUID SOURCE_OPERATION_ID =
      UUID.fromString("3f773701-e812-44f5-8ae0-7268d543beed");
  private static final UUID REALM = UUID.fromString("23d39978-9d44-4e1a-8659-998ff9239b01");
  private static final UUID PLAYABLE_NAMESPACE =
      UUID.fromString("ed1b4d88-81f8-4404-af7c-9a5dc91d3043");
  private static final UUID INSTANCE = UUID.fromString("7556e829-d531-4c61-b8d4-350c8514c4f1");
  private static final UUID VERSION = UUID.fromString("10000000-0000-4000-8000-000000000011");

  @Test
  void roundTripsRunOwnedFixtureVariant() {
    var valid = validRoundTrip();
    var response = valid.response();
    var evidence = valid.evidence();
    assertThat(response.getPublishedSourceCount()).isZero();
    assertThat(response.getRunOwnedFixtureSourceCount()).isOne();
    assertThat(evidence.isRunOwnedFixture()).isTrue();
    assertThat(evidence.selector()).isEqualTo(valid.source().request());
    assertThat(evidence.currentTarget()).isEqualTo(valid.target());
    assertThat(evidence.fixtureSource()).isEqualTo(valid.source());
    assertThat(evidence.fixtureLifecycleEvidence()).isEqualTo(valid.lifecycle());
  }

  @Test
  void refusesHumanAccessorsAndAbsentOrMixedVariants() {
    var valid = validRoundTrip();
    var parsed = valid.parsed();
    var response = valid.response();
    var evidence = valid.evidence();
    assertThatThrownBy(evidence::sourceEvidence).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(evidence::worldLifecycleEvidence).isInstanceOf(IllegalStateException.class);

    // Exactly one source variant: a fixture response may not also carry a Human source slot.
    var both =
        response.toBuilder()
            .addPublishedSource(
                net.firedevops.firemud.gamesession.v1.GetCanonicalGameplayRosterOwnerReadResponse
                    .getDefaultInstance())
            .build();
    assertThatThrownBy(() ->
            CanonicalGameplayAdmissionDecisionReadGrpcCodec.fromPublishedRealmResponse(
                parsed, both))
        .isInstanceOf(IllegalArgumentException.class);
    var neither = response.toBuilder().clearRunOwnedFixtureSource().build();
    assertThatThrownBy(() ->
            CanonicalGameplayAdmissionDecisionReadGrpcCodec.fromPublishedRealmResponse(
                parsed, neither))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void malformedFixtureSourceAndLifecycleUseTheSameRedactedErrorWithoutParserCause() {
    var valid = validRoundTrip();
    var malformed = ByteString.copyFromUtf8("{\"synthetic-untrusted-proof\":");
    for (var response :
        java.util.List.of(
            valid.response().toBuilder().setRunOwnedFixtureSource(0, malformed).build(),
            valid.response().toBuilder().setWorldLifecycleEvidence(0, malformed).build())) {
      assertThatThrownBy(() ->
              CanonicalGameplayAdmissionDecisionReadGrpcCodec.fromPublishedRealmResponse(
                  valid.parsed(), response))
          .isExactlyInstanceOf(IllegalArgumentException.class)
          .hasMessage("Run-owned fixture source or lifecycle evidence is invalid")
          .hasNoCause();
    }
  }

  @Test
  void refusesInactiveOrWrongEpochLifecycleAndForgedSeal() {
    var launch = fixtureEvidence();
    var source = fixtureSource(launch, launch.fixturePolicySeal().evidenceDigest());
    var parsed =
        CanonicalGameplayAdmissionDecisionReadGrpcCodec.parsePublishedRealmRequest(
            CanonicalGameplayAdmissionDecisionReadGrpcCodec.toPublishedRealmRequest(
                source.request()));
    var target = target(source);
    for (var lifecycle :
        java.util.List.of(
            lifecycle(source, "TERMINATING", 82L), lifecycle(source, "ACTIVE", 83L))) {
      assertThatThrownBy(() ->
              CanonicalGameplayAdmissionDecisionReadGrpcCodec.toPublishedRealmFixtureResponse(
                  parsed, source, target, lifecycle))
          .isInstanceOf(IllegalArgumentException.class);
    }
    var tampered =
        CanonicalGameplayAdmissionDecisionReadGrpcCodec.toPublishedRealmFixtureResponse(
                parsed, source, target, lifecycle(source, "ACTIVE", 82L))
            .toBuilder()
            .setWorldLifecycleEvidence(
                0,
                ByteString.copyFrom(
                    new WorldRunOwnedFixtureLifecycleEvidence(
                            lifecycleRequest(source, "sha256:" + "9".repeat(64)),
                            "sha256:" + "9".repeat(64),
                            "sha256:" + "8".repeat(64),
                            "ACTIVE",
                            82L,
                            1L)
                        .canonicalBytes()))
            .build();
    assertThatThrownBy(() ->
            CanonicalGameplayAdmissionDecisionReadGrpcCodec.fromPublishedRealmResponse(
                parsed, tampered))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> fixtureSource(launch, "sha256:" + "9".repeat(64)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private record ValidRoundTrip(
      CanonicalGameplayAdmissionDecisionReadGrpcCodec.PublishedRealmRequest parsed,
      Target target,
      CanonicalGameplayRunOwnedFixtureSourceEvidence source,
      WorldRunOwnedFixtureLifecycleEvidence lifecycle,
      net.firedevops.firemud.gamesession.v1.GetPublishedRealmAdmissionOwnerReadResponse response,
      CanonicalGameplayAdmissionDecisionReadGrpcCodec.PublishedRealmEvidence evidence) {}

  private static ValidRoundTrip validRoundTrip() {
    var launch = fixtureEvidence();
    var source = fixtureSource(launch, launch.fixturePolicySeal().evidenceDigest());
    assertThat(CanonicalGameplayRunOwnedFixtureSourceEvidence.fromStored(source.canonicalBytes()))
        .isEqualTo(source);

    var parsed =
        CanonicalGameplayAdmissionDecisionReadGrpcCodec.parsePublishedRealmRequest(
            CanonicalGameplayAdmissionDecisionReadGrpcCodec.toPublishedRealmRequest(
                source.request()));
    var target = target(source);
    var lifecycle = lifecycle(source, "ACTIVE", 82L);
    var response =
        CanonicalGameplayAdmissionDecisionReadGrpcCodec.toPublishedRealmFixtureResponse(
            parsed, source, target, lifecycle);
    var evidence =
        CanonicalGameplayAdmissionDecisionReadGrpcCodec.fromPublishedRealmResponse(
            parsed, response);
    return new ValidRoundTrip(parsed, target, source, lifecycle, response, evidence);
  }

  private static CanonicalGameplayRunOwnedFixtureSourceEvidence fixtureSource(
      RunOwnedInitialAdmissionLaunchEvidence launch, String sealEvidenceDigest) {
    var request =
        new CanonicalGameplayRosterOwnerReadEvidence.Request(
            UUID.fromString("11111111-1111-4111-8111-111111111111"),
            UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
            NAMESPACE,
            TENANT,
            "demo",
            REALM,
            "production",
            PLAYABLE_NAMESPACE,
            "SHARED",
            INSTANCE,
            VERSION,
            1L,
            73L,
            82L);
    var holdRequest =
        new WorldCanonicalInitialAdmissionHold.Request(
            NAMESPACE,
            TENANT,
            "demo",
            REALM,
            PLAYABLE_NAMESPACE,
            "SHARED",
            INSTANCE,
            VERSION,
            82L,
            "first-open-request-1",
            "a".repeat(64),
            WorldCanonicalInitialAdmissionHold.InitialAdmissionOrigin.NO_PRIOR_POINTER,
            1L,
            null);
    var proof =
        new GameSessionCanonicalInitialAdmissionOwnerProof(
            new WorldCanonicalInitialAdmissionHold.HoldIdentity(
                holdRequest,
                UUID.fromString("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"),
                UUID.fromString("ffffffff-ffff-4fff-8fff-ffffffffffff")),
            GameSessionCanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED,
            73L,
            91L,
            "sha256:" + "b".repeat(64),
            false,
            Instant.parse("2026-10-08T03:04:05Z"));
    var seal = launch.fixturePolicySeal();
    return new CanonicalGameplayRunOwnedFixtureSourceEvidence(
        request,
        "1".repeat(64),
        proof,
        launch.fixturePolicyRequestBytes(),
        seal.operationId(),
        seal.requestDigest(),
        sealEvidenceDigest);
  }

  private static Target target(CanonicalGameplayRunOwnedFixtureSourceEvidence source) {
    var request = source.request();
    var proof = source.gameSessionOwnerProof();
    var hold = proof.holdIdentity();
    return new Target(
        request.targetNamespace(),
        "fixture-tenant",
        request.canonicalTenantUuid(),
        request.worldSlug(),
        "Demo World",
        request.realmUuid(),
        request.realmSlug(),
        "Live Realm",
        1L,
        71L,
        request.playableStateNamespaceUuid(),
        request.playableStateScope(),
        request.canonicalGameInstanceUuid(),
        request.canonicalVersionUuid(),
        source.fixturePolicy().launchReadEvidence().publishedReleaseBundle().getVersionId(),
        request.expectedCatalogRevision(),
        request.expectedPointerVersion(),
        source.admissionPointerSnapshotDigest(),
        request.expectedActiveWorldEpoch(),
        hold.request().initialAdmissionRequestId(),
        hold.request().initialAdmissionRequestDigest(),
        OriginKind.NO_PRIOR_POINTER,
        null,
        hold.holdId(),
        hold.holdFence(),
        hold.holdBindingDigest(),
        proof.auditEventId(),
        proof.proofDigest(),
        OwnerProofOutcome.COMMITTED,
        false,
        proof.terminalAt(),
        "PRESEEDED_ONLY");
  }

  private static WorldRunOwnedFixtureLifecycleEvidence lifecycle(
      CanonicalGameplayRunOwnedFixtureSourceEvidence source, String status, long epoch) {
    String provenance = source.fixturePolicySealEvidenceDigest();
    return new WorldRunOwnedFixtureLifecycleEvidence(
        lifecycleRequest(source, provenance),
        provenance,
        "sha256:" + "f".repeat(64),
        status,
        epoch,
        1L);
  }

  private static WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest(
      CanonicalGameplayRunOwnedFixtureSourceEvidence source, String attestationDigest) {
    var request = source.request();
    var descriptor =
        source.fixturePolicy().launchReadEvidence().launchDescriptor().getAuthoredWorldBinding();
    return new WorldCanonicalInstanceLifecycleEvidence.Request(
        1,
        request.requestUuid(),
        request.targetNamespace(),
        request.canonicalTenantUuid(),
        request.worldSlug(),
        request.canonicalGameInstanceUuid(),
        request.playableStateNamespaceUuid(),
        request.playableStateScope(),
        true,
        source.fixturePolicySealOperationId().toString(),
        request.canonicalVersionUuid(),
        descriptor.getRequestDigest(),
        descriptor.getResultDigest(),
        attestationDigest);
  }

  @Test
  void realAdmissionSourceReadsRetainedFixtureSealWithoutGameDesign() {
    var fixture = fixtureEvidence();
    var seal = fixture.fixturePolicySeal();
    var source = fixture.sourceEvidence();
    var expected = fixtureSource(fixture, seal.evidenceDigest());
    var request = expected.request();
    var current = target(expected);
    var proof = expected.gameSessionOwnerProof();
    var hold = proof.holdIdentity();
    var route =
        new CanonicalPlayableTarget(
            NAMESPACE,
            "fixture-tenant",
            TENANT,
            request.worldSlug(),
            "Demo World",
            REALM,
            request.realmSlug(),
            "Live Realm",
            1L,
            71L,
            PLAYABLE_NAMESPACE,
            "SHARED",
            INSTANCE,
            VERSION,
            current.runtimeVersionId(),
            request.expectedCatalogRevision(),
            request.expectedPointerVersion(),
            expected.admissionPointerSnapshotDigest(),
            request.expectedActiveWorldEpoch(),
            hold.request().initialAdmissionRequestId(),
            hold.request().initialAdmissionRequestDigest(),
            CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER,
            null,
            hold.holdId(),
            hold.holdFence(),
            hold.holdBindingDigest(),
            proof.auditEventId(),
            proof.proofDigest(),
            CanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED,
            false,
            proof.terminalAt(),
            "PRESEEDED_ONLY");

    var policy =
        new CanonicalRealmCatalogSnapshot.FixturePolicy(
            fixture.fixturePolicyRequestBytes(),
            seal.operationId(),
            seal.requestDigest(),
            seal.evidenceDigest());
    var receipt = mock(IntakeReceipt.class);
    when(receipt.source()).thenReturn(source);
    var catalog = mock(CanonicalRealmCatalogSnapshot.class);
    when(catalog.targetNamespace()).thenReturn(NAMESPACE);
    when(catalog.tenantId()).thenReturn(TENANT);
    when(catalog.worldSlug()).thenReturn(request.worldSlug());
    when(catalog.realmId()).thenReturn(REALM);
    when(catalog.realmSlug()).thenReturn(request.realmSlug());
    when(catalog.playableStateNamespaceId()).thenReturn(PLAYABLE_NAMESPACE);
    when(catalog.stateScope()).thenReturn("SHARED");
    when(catalog.visible()).thenReturn(true);
    when(catalog.publicProduction()).thenReturn(true);
    when(catalog.isRunOwnedFixture()).thenReturn(true);
    when(catalog.characterCreationPolicy()).thenReturn("PRESEEDED_ONLY");
    when(catalog.sourceIntakeReceipt()).thenReturn(receipt);
    when(catalog.fixturePolicy()).thenReturn(policy);

    var descriptor = mock(AuthoredWorldLaunchDescriptorEvidence.class);
    when(descriptor.targetNamespace()).thenReturn(NAMESPACE);
    when(descriptor.canonicalTenantId()).thenReturn(TENANT);
    when(descriptor.worldSlug()).thenReturn(request.worldSlug());
    when(descriptor.authoredWorldSourceOperationId()).thenReturn(source.operationId());
    when(descriptor.authoredWorldSourceEvidenceDigest()).thenReturn(source.evidenceDigest());
    when(descriptor.controlPlaneRequestId()).thenReturn(seal.operationId().toString());
    var sealedDescriptor = fixture.launchDescriptor().getAuthoredWorldBinding();
    when(descriptor.requestDigest()).thenReturn(sealedDescriptor.getRequestDigest());
    when(descriptor.resultDigest()).thenReturn(sealedDescriptor.getResultDigest());
    when(descriptor.launchDescriptorId()).thenReturn("fixture-descriptor");
    when(descriptor.versionId()).thenReturn(current.runtimeVersionId());
    when(descriptor.versionStateEpoch()).thenReturn(fixture.versionState().getVersionStateEpoch());
    when(descriptor.publishedReleaseBundleRef())
        .thenReturn(fixture.publishedReleaseBundle().getPublishedReleaseBundleRef());

    var association = mock(CanonicalGameInstanceLaunchAssociation.class);
    when(association.isRunOwnedFixture()).thenReturn(true);
    when(association.targetNamespace()).thenReturn(NAMESPACE);
    when(association.canonicalTenantId()).thenReturn(TENANT);
    when(association.tenantAssociationOperationId()).thenReturn(SOURCE_OPERATION_ID);
    when(association.gameInstanceUuid()).thenReturn(INSTANCE);
    when(association.worldSlug()).thenReturn(request.worldSlug());
    when(association.playableStateNamespaceId()).thenReturn(PLAYABLE_NAMESPACE);
    when(association.playableStateScope()).thenReturn(RealmEntryPolicy.StateScope.SHARED);
    when(association.publicProduction()).thenReturn(true);
    when(association.currentGameInstanceStatus())
        .thenReturn(CanonicalGameInstanceLaunchAssociation.CurrentGameInstanceStatus.RUNNING);
    when(association.controlPlaneRequestId()).thenReturn(seal.operationId().toString());
    when(association.attestationDigest()).thenReturn(seal.evidenceDigest());
    when(association.gameSessionTenantId()).thenReturn(route.gameSessionTenantId());
    when(association.launchDescriptorId()).thenReturn("fixture-descriptor");
    when(association.descriptor()).thenReturn(descriptor);
    when(association.canonicalVersionId()).thenReturn(VERSION);
    when(association.fixtureCanonicalVersionId()).thenReturn(VERSION);
    when(association.fixtureProvenanceDigest()).thenReturn(seal.evidenceDigest());
    var launch =
        new CanonicalInitialAdmissionLaunchTarget(
            association, REALM, route.gameInstanceId(), route.runtimeVersionId());

    var routes = mock(CanonicalPlayerRouteReadService.class);
    var catalogs = mock(GameSessionCanonicalRealmCatalogRepository.class);
    var launches = mock(CanonicalGameInstanceLaunchAssociationRepository.class);
    var gameDesign = mock(GameDesignPublishedRealmPolicyClient.class);
    when(routes.readCurrentTarget(TENANT)).thenReturn(route);
    when(catalogs.readUniqueVisiblePublicProduction(NAMESPACE, TENANT))
        .thenReturn(Optional.of(catalog));
    when(launches.readForInitialAdmission(NAMESPACE, TENANT, REALM, INSTANCE))
        .thenReturn(Optional.of(launch));
    var service =
        new CanonicalPublishedPlayerRouteReadService(
            NAMESPACE, routes, catalogs, launches, gameDesign);

    assertThatThrownBy(() -> service.readCurrent(request))
        .isInstanceOf(CanonicalPublishedPlayerRouteReadService.InvalidAuthorityException.class)
        .hasMessage("Run-owned fixture launch has no canonical publication evidence");
    when(catalog.fixturePolicy()).thenReturn(null);
    assertThatThrownBy(() -> service.readCurrentAdmissionSource(request))
        .isInstanceOf(CanonicalPublishedPlayerRouteReadService.InvalidAuthorityException.class)
        .hasMessage("Run-owned fixture route requires its catalog-retained fixture policy");
    when(catalog.fixturePolicy()).thenReturn(policy);

    var result = service.readCurrentAdmissionSource(request);
    assertThat(result.isRunOwnedFixture()).isTrue();
    assertThat(
            CanonicalGameplayRunOwnedFixtureSourceEvidence.fromStored(
                result.runOwnedFixture().canonicalBytes()))
        .isEqualTo(expected);

    var world = mock(WorldCanonicalInstanceLifecycleClient.class);
    var activeLifecycle = lifecycle(expected, "ACTIVE", request.expectedActiveWorldEpoch());
    when(world.readRunOwnedFixture(activeLifecycle.request(), null)).thenReturn(activeLifecycle);
    var handler =
        new CanonicalGameplayAdmissionDecisionReadGrpcService(
            mock(CanonicalGameplayBindingInventoryRepository.class),
            mock(CanonicalGameplayAdmissionDecisionReadWorkloadGuard.class),
            NAMESPACE,
            null,
            routes,
            service,
            launches,
            world);
    var wireRequest =
        CanonicalGameplayAdmissionDecisionReadGrpcCodec.toPublishedRealmRequest(request);
    StreamObserver<GetPublishedRealmAdmissionOwnerReadResponse> observer = Mockito.mock();
    handler.getPublishedRealmAdmissionOwnerRead(wireRequest, observer);

    var response = ArgumentCaptor.forClass(GetPublishedRealmAdmissionOwnerReadResponse.class);
    var calls = Mockito.inOrder(world, observer);
    calls.verify(world).readRunOwnedFixture(activeLifecycle.request(), null);
    calls.verify(observer).onNext(response.capture());
    calls.verify(observer).onCompleted();
    Mockito.verifyNoMoreInteractions(observer);
    var decoded =
        CanonicalGameplayAdmissionDecisionReadGrpcCodec.fromPublishedRealmResponse(
            CanonicalGameplayAdmissionDecisionReadGrpcCodec.parsePublishedRealmRequest(wireRequest),
            response.getValue());
    assertThat(decoded.fixtureSource()).isEqualTo(expected);
    assertThat(decoded.currentTarget()).isEqualTo(current);
    assertThat(decoded.fixtureLifecycleEvidence()).isEqualTo(activeLifecycle);

    when(association.fixtureProvenanceDigest()).thenReturn("sha256:" + "0".repeat(64));
    assertThatThrownBy(() -> service.readCurrentAdmissionSource(request))
        .isInstanceOf(CanonicalPublishedPlayerRouteReadService.InvalidAuthorityException.class)
        .hasMessageContaining("Retained fixture policy");
    verifyNoInteractions(gameDesign);
  }

  private static RunOwnedInitialAdmissionLaunchEvidence fixtureEvidence() {
    String operationId = RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId();
    StartSessionRequest start = new StartSessionRequest(1L, 17L, operationId, 27L);
    UUID requestId = UUID.fromString(operationId);
    String tenantSlug = "fixture-tenant";
    String worldSlug = "demo";
    String worldDisplayName = "Demo World";
    long sourceGameRowId = 29L;
    String sourceGameTenantKey = "1";
    String provenanceKind = "NEW_GAME_ROW";
    String requestDigest =
        AuthoredWorldSourceDigest.requestDigest(
            NAMESPACE, requestId, TENANT, tenantSlug, worldSlug, worldDisplayName);
    AuthoredWorldSourceEvidence source =
        new AuthoredWorldSourceEvidence(
            1,
            NAMESPACE,
            requestId,
            SOURCE_OPERATION_ID,
            requestDigest,
            TENANT,
            tenantSlug,
            worldSlug,
            worldDisplayName,
            sourceGameRowId,
            sourceGameTenantKey,
            provenanceKind,
            AuthoredWorldSourceDigest.evidenceDigest(
                NAMESPACE,
                requestId,
                SOURCE_OPERATION_ID,
                requestDigest,
                TENANT,
                tenantSlug,
                worldSlug,
                worldDisplayName,
                sourceGameRowId,
                sourceGameTenantKey,
                provenanceKind));
    return RunOwnedInitialAdmissionLaunchEvidenceTestFixture.create(start, source);
  }
}
