package net.firedevops.firemud.gamedesign.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Status;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityClient;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityEvidence;
import net.firedevops.firemud.common.authoring.WorldMountedAuthoringTargetClient;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateEvidence;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeClient;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec.CommittedReceipt;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec.IntakeRequest;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec.ReadRequest;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository.DeliveryClaim;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceRepository;
import net.firedevops.firemud.gamedesign.v1.VersionLifecycleState;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class OrdinaryDevAuthoredSourceDeliveryTest {
  private static final String NS = "playable-dev";
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private final DevInitialDraftCreationService drafts = mock(DevInitialDraftCreationService.class);
  private final GameAuthoredWorldSourceRepository sources =
      mock(GameAuthoredWorldSourceRepository.class);
  private final GameAuthoredWorldSourceDeliveryRepository deliveries =
      mock(GameAuthoredWorldSourceDeliveryRepository.class);
  private final WorldAuthoredSourceIntakeClient world = mock(WorldAuthoredSourceIntakeClient.class);
  private final WorldAuthoredVersionIdentityClient versions =
      mock(WorldAuthoredVersionIdentityClient.class);
  private final WorldMountedAuthoringTargetClient mount =
      mock(WorldMountedAuthoringTargetClient.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

  @Test
  void factoryRefusesDisabledFixtureOrImplicitWorldEndpointBeforeOwnerAccess() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            OrdinaryDevAuthoredSourceDeliveryFactory.open(false, NS, null, null, null, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            OrdinaryDevAuthoredSourceDeliveryFactory.open(
                true, "dev", null, null, null, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            OrdinaryDevAuthoredSourceDeliveryFactory.open(true, NS, null, null, null, null, null));
  }

  @Test
  void ownerLocalTaskRequiresActualExactAccountSettlement() {
    var s = scenario();
    var original = s.initial.request();
    var grant = new DevOperatorGrant(original.action(), UUID.randomUUID(), DIGEST, 100L);
    var initial =
        new DevInitialDraftCreationReceipt(
            original,
            s.initial.target(),
            s.initial.genesisReceiptId(),
            s.initial.reviewedBaseDigest(),
            grant.digest(),
            s.initial.source(),
            s.initial.worldIntakeRequestId());
    OrdinaryDevAuthoredSourceDeliveryFactory.requireSettled(
        original,
        initial,
        new DevOperatorCustody(grant, DevOperatorCustody.Outcome.COMMITTED, initial.digest()));
    assertThrows(
        IllegalStateException.class,
        () ->
            OrdinaryDevAuthoredSourceDeliveryFactory.requireSettled(
                original,
                initial,
                new DevOperatorCustody(grant, DevOperatorCustody.Outcome.HELD, null)));
    assertThrows(
        IllegalStateException.class,
        () ->
            OrdinaryDevAuthoredSourceDeliveryFactory.requireSettled(
                original,
                initial,
                new DevOperatorCustody(grant, DevOperatorCustody.Outcome.COMMITTED, DIGEST)));
    assertThrows(
        IllegalStateException.class,
        () ->
            OrdinaryDevAuthoredSourceDeliveryFactory.requireSettled(
                original,
                s.initial,
                new DevOperatorCustody(
                    grant, DevOperatorCustody.Outcome.COMMITTED, s.initial.digest())));
    verifyNoInteractions(world, versions, transactions);
  }

  @Test
  void refusesChangedDurableOutboxIdentityBeforeDispatch() {
    var s = scenario();
    var alteredIntake =
        new IntakeRequest(
            1,
            NS,
            UUID.randomUUID(),
            s.source.canonicalTenantId(),
            s.source.worldSlug(),
            s.source.operationId(),
            s.source.evidenceDigest());
    when(drafts.readCommitted(s.initial.request())).thenReturn(Optional.of(s.initial));
    when(sources.read(
            s.source.operationId(), s.source.canonicalTenantId(), s.source.worldSlug(), NS))
        .thenReturn(Optional.of(s.source));
    when(deliveries.read(s.source.operationId()))
        .thenReturn(Optional.of(new DeliveryClaim(s.source, alteredIntake, Optional.empty())));
    assertThrows(IllegalStateException.class, () -> deliver(s));
    verifyNoInteractions(world, versions, transactions);
  }

  @Test
  void refusesAbsentSourceWithoutDispatch() {
    var s = scenario();
    when(drafts.readCommitted(s.initial.request())).thenReturn(Optional.of(s.initial));
    assertThrows(IllegalStateException.class, () -> deliver(s));
    verifyNoInteractions(deliveries, world, versions, transactions);
  }

  @Test
  void confirmsReadBeforeDurableAckThenAssociatesExactVersionAndReplaysWithoutWrite() {
    var s = scenario();
    var pending = new DeliveryClaim(s.source, s.intake, Optional.empty());
    var ack = new DeliveryClaim(s.source, s.intake, Optional.of(s.receipt));
    when(drafts.readCommitted(s.initial.request())).thenReturn(Optional.of(s.initial));
    when(sources.read(
            s.source.operationId(), s.source.canonicalTenantId(), s.source.worldSlug(), NS))
        .thenReturn(Optional.of(s.source));
    when(deliveries.read(s.source.operationId()))
        .thenReturn(Optional.of(pending), Optional.of(ack), Optional.of(ack), Optional.of(ack));
    when(world.intake(s.intake)).thenReturn(s.receipt);
    when(world.read(new ReadRequest(s.intake, s.sourceReadId)))
        .thenThrow(Status.NOT_FOUND.asRuntimeException())
        .thenReturn(s.receipt);
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    when(deliveries.acknowledge(pending, s.receipt)).thenReturn(ack);
    when(versions.associate(s.association)).thenReturn(s.associated);
    assertSame(s.associated, deliver(s));
    var order = org.mockito.Mockito.inOrder(mount, world, deliveries, transactions, versions);
    order.verify(mount).verify(s.initial);
    order.verify(world).read(new ReadRequest(s.intake, s.sourceReadId));
    order.verify(world).intake(s.intake);
    order.verify(world).read(new ReadRequest(s.intake, s.sourceReadId));
    order.verify(deliveries).acknowledge(pending, s.receipt);
    order.verify(transactions).commit(any());
    order.verify(deliveries).read(s.source.operationId());
    order.verify(versions).associate(s.association);
    assertSame(s.associated, deliver(s));
    verify(world).intake(s.intake);
    verify(deliveries).acknowledge(pending, s.receipt);
  }

  @Test
  void conflictingWorldReceiptNeverAcknowledgesOrAssociates() {
    var s = scenario();
    var pending = new DeliveryClaim(s.source, s.intake, Optional.empty());
    when(drafts.readCommitted(s.initial.request())).thenReturn(Optional.of(s.initial));
    when(sources.read(
            s.source.operationId(), s.source.canonicalTenantId(), s.source.worldSlug(), NS))
        .thenReturn(Optional.of(s.source));
    when(deliveries.read(s.source.operationId())).thenReturn(Optional.of(pending));
    when(world.intake(s.intake)).thenReturn(s.receipt);
    when(world.read(new ReadRequest(s.intake, s.sourceReadId)))
        .thenThrow(Status.NOT_FOUND.asRuntimeException())
        .thenReturn(receipt(s.intake));
    assertThrows(IllegalStateException.class, () -> deliver(s));
    verify(deliveries, never()).acknowledge(any(), any());
    verifyNoInteractions(versions, transactions);
  }

  @Test
  void unavailableOrWrongMountedVersionPreventsAllSourceAndAckEffects() {
    var s = scenario();
    preparePending(s);
    doThrow(Status.PERMISSION_DENIED.asRuntimeException()).when(mount).verify(s.initial);
    assertThrows(io.grpc.StatusRuntimeException.class, () -> deliver(s));
    verifyNoInteractions(world, versions, transactions);
    verify(deliveries, never()).acknowledge(any(), any());
  }

  @Test
  void successorDeliveryUsesInstalledMountAndAssociatesSuccessorVersion() {
    var installed = scenario();
    var successor = successorScenario(installed);
    var pending = new DeliveryClaim(successor.source, successor.intake, Optional.empty());
    var ack = new DeliveryClaim(successor.source, successor.intake, Optional.of(successor.receipt));
    preparePending(successor);
    when(drafts.installedDraft(successor.initial.request())).thenReturn(installed.initial);
    when(deliveries.read(successor.source.operationId()))
        .thenReturn(Optional.of(pending), Optional.of(ack));
    when(world.read(new ReadRequest(successor.intake, successor.sourceReadId)))
        .thenReturn(successor.receipt);
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    when(deliveries.acknowledge(pending, successor.receipt)).thenReturn(ack);
    when(versions.associate(successor.association)).thenReturn(successor.associated);

    assertSame(successor.associated, deliver(successor));
    var order = org.mockito.Mockito.inOrder(mount, world, deliveries, transactions, versions);
    order.verify(mount).verify(installed.initial);
    order.verify(world).read(new ReadRequest(successor.intake, successor.sourceReadId));
    order.verify(deliveries).acknowledge(pending, successor.receipt);
    order.verify(transactions).commit(any());
    order.verify(versions).associate(successor.association);
    verify(world, never()).intake(any());
    verify(mount, never()).verify(successor.initial);
  }

  @Test
  void successorDeliveryStopsWhenInstalledMountIsUnavailable() {
    var installed = scenario();
    var successor = successorScenario(installed);
    preparePending(successor);
    when(drafts.installedDraft(successor.initial.request())).thenReturn(installed.initial);
    doThrow(Status.UNAVAILABLE.asRuntimeException()).when(mount).verify(installed.initial);

    assertThrows(io.grpc.StatusRuntimeException.class, () -> deliver(successor));
    verify(mount).verify(installed.initial);
    verifyNoInteractions(world, versions, transactions);
    verify(deliveries, never()).acknowledge(any(), any());
  }

  @Test
  void unknownSourceReadDoesNotDispatchAndPreviouslyCommittedReadOnlyRecoversOriginal() {
    var s = scenario();
    preparePending(s);
    var read = new ReadRequest(s.intake, s.sourceReadId);
    when(world.read(read)).thenThrow(Status.UNAVAILABLE.asRuntimeException()).thenReturn(s.receipt);
    assertThrows(io.grpc.StatusRuntimeException.class, () -> deliver(s));
    verify(world, never()).intake(any());
    verify(deliveries, never()).acknowledge(any(), any());
    var pending = new DeliveryClaim(s.source, s.intake, Optional.empty());
    var ack = new DeliveryClaim(s.source, s.intake, Optional.of(s.receipt));
    when(deliveries.read(s.source.operationId()))
        .thenReturn(Optional.of(pending), Optional.of(ack));
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    when(deliveries.acknowledge(pending, s.receipt)).thenReturn(ack);
    when(versions.associate(s.association)).thenReturn(s.associated);
    assertSame(s.associated, deliver(s));
    verify(world, never()).intake(any());
    verify(deliveries).acknowledge(pending, s.receipt);
  }

  @Test
  void exactReceiptWireAndDeterministicReadsDoNotAcceptOtherVersionOrOriginal() {
    var s = scenario();
    var codec = DevInitialDraftSourceDeliveryGrpcCodec.request(s.initial);
    assertEquals(s.initial, DevInitialDraftSourceDeliveryGrpcCodec.fromRequest(codec));
    var canonical = DevInitialDraftSourceDeliveryGrpcCodec.fromRequest(codec);
    assertEquals(
        DevInitialDraftSourceDeliveryGrpcCodec.sourceReadId(s.initial),
        DevInitialDraftSourceDeliveryGrpcCodec.sourceReadId(canonical));
    assertNotEquals(
        DevInitialDraftSourceDeliveryGrpcCodec.versionReadId(s.initial),
        DevInitialDraftSourceDeliveryGrpcCodec.sourceReadId(s.initial));
    assertNotEquals(
        DevInitialDraftSourceDeliveryGrpcCodec.mountReadId(s.initial),
        DevInitialDraftSourceDeliveryGrpcCodec.versionReadId(s.initial));
    var altered =
        new DevInitialDraftCreationReceipt(
            s.initial.request(),
            s.initial.target(),
            UUID.randomUUID(),
            s.initial.reviewedBaseDigest(),
            s.initial.originalGrantDigest(),
            s.initial.source(),
            s.initial.worldIntakeRequestId());
    assertThrows(
        IllegalStateException.class,
        () -> OrdinaryDevAuthoredSourceDeliveryFactory.requireExactOriginal(altered, s.initial));
    var association = DevInitialDraftSourceDeliveryGrpcCodec.associationRequest(s.initial);
    var result =
        new WorldAuthoredVersionIdentityEvidence.Result(
            association,
            s.associated.operationId(),
            s.receipt,
            s.associated.versionStateEvidence());
    var response = DevInitialDraftSourceDeliveryGrpcCodec.response(s.initial, result);
    assertEquals(
        result, DevInitialDraftSourceDeliveryGrpcCodec.verifyResponse(s.initial, response));
    assertThrows(
        IllegalArgumentException.class,
        () -> DevInitialDraftSourceDeliveryGrpcCodec.verifyResponse(altered, response));
    var mounted = DevInitialDraftSourceDeliveryGrpcCodec.mountedRequest(s.initial);
    var wrong =
        net.firedevops.firemud.worldmanagement.v1.VerifyMountedAuthoringTargetResponse.newBuilder()
            .setRequest(
                mounted.toBuilder().setCanonicalVersionId(UUID.randomUUID().toString()).build())
            .build();
    assertThrows(
        IllegalArgumentException.class,
        () -> DevInitialDraftSourceDeliveryGrpcCodec.verifyMountedResponse(mounted, wrong));
  }

  private void preparePending(Scenario s) {
    when(drafts.readCommitted(s.initial.request())).thenReturn(Optional.of(s.initial));
    when(sources.read(
            s.source.operationId(), s.source.canonicalTenantId(), s.source.worldSlug(), NS))
        .thenReturn(Optional.of(s.source));
    when(deliveries.read(s.source.operationId()))
        .thenReturn(Optional.of(new DeliveryClaim(s.source, s.intake, Optional.empty())));
  }

  private WorldAuthoredVersionIdentityEvidence.Result deliver(Scenario s) {
    return new OrdinaryDevAuthoredSourceDelivery(
            true, NS, drafts, sources, deliveries, world, versions, mount, transactions)
        .deliver(s.initial.request(), s.sourceReadId, s.association.readRequestId());
  }

  private static CommittedReceipt receipt(IntakeRequest request) {
    return new CommittedReceipt(
        1,
        NS,
        request.intakeRequestId(),
        UUID.randomUUID(),
        request.canonicalTenantId(),
        request.worldSlug(),
        request.sourceOperationId(),
        request.expectedSourceEvidenceDigest(),
        WorldAuthoredSourceIntakeGrpcCodec.requestDigest(request),
        DIGEST);
  }

  private static Scenario scenario() {
    UUID tenant = UUID.randomUUID(),
        birthRequest = UUID.randomUUID(),
        birthOperation = UUID.randomUUID();
    UUID registration = UUID.randomUUID(), sourceOperation = UUID.randomUUID();
    var initial =
        new DevInitialDraftCreationRequest(
            UUID.randomUUID(),
            UUID.randomUUID(),
            new Binding(NS, birthRequest, UUID.randomUUID(), UUID.randomUUID(), DIGEST, DIGEST),
            new FreshTenantCreationEvidence(
                1,
                NS,
                birthRequest,
                birthOperation,
                DIGEST,
                tenant,
                2L,
                "tenant-key",
                "NEW_GAME_ROW",
                GameTenantCreationDigest.evidenceDigest(
                    NS,
                    birthRequest,
                    birthOperation,
                    DIGEST,
                    tenant,
                    2L,
                    "tenant-key",
                    "NEW_GAME_ROW")),
            DIGEST,
            "Initial Draft",
            registration,
            "tenant",
            "two-room",
            "Two Room");
    var target =
        new DraftCommitBinding.TargetProof(
            tenant, UUID.randomUUID(), 1L, "tenant-key", 2L, "tenant-key", "NEW_GAME_ROW");
    String sourceRequestDigest =
        AuthoredWorldSourceDigest.requestDigest(
            NS, registration, tenant, "tenant", "two-room", "Two Room");
    var source =
        new AuthoredWorldSourceEvidence(
            1,
            NS,
            registration,
            sourceOperation,
            sourceRequestDigest,
            tenant,
            "tenant",
            "two-room",
            "Two Room",
            2L,
            "tenant-key",
            "NEW_GAME_ROW",
            AuthoredWorldSourceDigest.evidenceDigest(
                NS,
                registration,
                sourceOperation,
                sourceRequestDigest,
                tenant,
                "tenant",
                "two-room",
                "Two Room",
                2L,
                "tenant-key",
                "NEW_GAME_ROW"));
    var intake =
        new IntakeRequest(
            1,
            NS,
            UUID.randomUUID(),
            tenant,
            source.worldSlug(),
            sourceOperation,
            source.evidenceDigest());
    var created =
        new DevInitialDraftCreationReceipt(
            initial, target, UUID.randomUUID(), DIGEST, DIGEST, source, intake.intakeRequestId());
    var receipt = receipt(intake);
    var association =
        new WorldAuthoredVersionIdentityEvidence.Request(
            1,
            NS,
            tenant,
            source.worldSlug(),
            sourceOperation,
            source.evidenceDigest(),
            target.canonicalVersionId(),
            target.gameDesignVersionRowId(),
            UUID.randomUUID());
    var associated =
        new WorldAuthoredVersionIdentityEvidence.Result(
            association,
            UUID.randomUUID(),
            receipt,
            AuthoredWorldVersionStateEvidence.create(
                association.versionReadRequest(),
                source,
                target.canonicalVersionId(),
                VersionLifecycleState.VERSION_LIFECYCLE_STATE_DRAFT,
                1L));
    return new Scenario(
        created, source, intake, receipt, association, associated, UUID.randomUUID());
  }

  private static Scenario successorScenario(Scenario installed) {
    var original = installed.initial.request();
    var prior = installed.initial.target();
    var request =
        new DevInitialDraftCreationRequest(
            UUID.randomUUID(),
            UUID.randomUUID(),
            original.tenantOriginal(),
            original.tenantReceipt(),
            original.accountTenantCreationReceiptDigest(),
            "Successor Draft",
            original.registrationRequestId(),
            original.tenantSlug(),
            original.worldSlug(),
            original.worldDisplayName(),
            prior.canonicalVersionId());
    var target =
        new DraftCommitBinding.TargetProof(
            prior.canonicalTenantId(),
            UUID.randomUUID(),
            prior.gameDesignVersionRowId() + 1,
            prior.gameDesignVersionTenantKey(),
            prior.sourceGameRowId(),
            prior.sourceGameTenantKey(),
            prior.sourceProvenanceKind());
    var created =
        new DevInitialDraftCreationReceipt(
            request,
            target,
            UUID.randomUUID(),
            DIGEST,
            DIGEST,
            installed.source,
            installed.intake.intakeRequestId());
    var association =
        new WorldAuthoredVersionIdentityEvidence.Request(
            1,
            NS,
            target.canonicalTenantId(),
            installed.source.worldSlug(),
            installed.source.operationId(),
            installed.source.evidenceDigest(),
            target.canonicalVersionId(),
            target.gameDesignVersionRowId(),
            UUID.randomUUID());
    var associated =
        new WorldAuthoredVersionIdentityEvidence.Result(
            association,
            UUID.randomUUID(),
            installed.receipt,
            AuthoredWorldVersionStateEvidence.create(
                association.versionReadRequest(),
                installed.source,
                target.canonicalVersionId(),
                VersionLifecycleState.VERSION_LIFECYCLE_STATE_DRAFT,
                1L));
    return new Scenario(
        created,
        installed.source,
        installed.intake,
        installed.receipt,
        association,
        associated,
        UUID.randomUUID());
  }

  private record Scenario(
      DevInitialDraftCreationReceipt initial,
      AuthoredWorldSourceEvidence source,
      IntakeRequest intake,
      CommittedReceipt receipt,
      WorldAuthoredVersionIdentityEvidence.Request association,
      WorldAuthoredVersionIdentityEvidence.Result associated,
      UUID sourceReadId) {}
}
