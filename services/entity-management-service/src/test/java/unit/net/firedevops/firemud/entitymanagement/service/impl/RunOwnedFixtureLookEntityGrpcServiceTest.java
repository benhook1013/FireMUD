package unit.net.firedevops.firemud.entitymanagement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptService;
import net.firedevops.firemud.entitymanagement.service.impl.RunOwnedFixtureLookEntityGrpcService;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentFixturePolicySeal;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureActorReceiptRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureActorReceiptResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundResponse;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class RunOwnedFixtureLookEntityGrpcServiceTest {
  private final DSLContext dsl = mock(DSLContext.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final RunOwnedFixtureLookEntityGrpcService service =
      new RunOwnedFixtureLookEntityGrpcService(
          dsl,
          transactions,
          new MockEnvironment().withProperty(PreV1GateWaivers.PROPERTY, "true"),
          "test",
          "fixture-run",
          "fixture-compose",
          "unused-capability",
          "unused-receipt");

  @Test
  void springStartsTheConfiguredFixtureService() {
    try (var context = new AnnotationConfigApplicationContext()) {
      context.setEnvironment(
          new MockEnvironment()
              .withProperty("FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED", "true")
              .withProperty(PreV1GateWaivers.PROPERTY, "true")
              .withProperty("firemud.grpc.workload-namespace", "test")
              .withProperty("FIREMUD_SMOKE_RUN_ID", "fixture-run")
              .withProperty("FIREMUD_SMOKE_COMPOSE_PROJECT_NAME", "fixture-compose"));
      context.registerBean(DSLContext.class, () -> dsl);
      context.registerBean(
          "transactionManager", PlatformTransactionManager.class, () -> transactions);
      context.register(RunOwnedFixtureLookEntityGrpcService.class);
      context.refresh();

      assertThat(context.getBeansOfType(RunOwnedFixtureLookEntityGrpcService.class)).hasSize(1);
      verifyNoInteractions(dsl, transactions);
    }
  }

  @Test
  void expectedWorkloadReachesOrdinaryRequestHandling() {
    var request = mock(ReadRunOwnedFixtureGroundRequest.class);
    var requestHandling = new IllegalStateException("unit request handling witness");
    when(request.getRoom()).thenThrow(requestHandling);

    assertThatThrownBy(() ->
            runAs(
                "game-logic-service",
                "test",
                () -> service.readRunOwnedFixtureGround(request, new Result())))
        .isSameAs(requestHandling);
    verifyNoInteractions(dsl, transactions);
  }

  @Test
  void absentPeerStopsBeforeReadingRequest() {
    assertRefused(Context.ROOT, Status.Code.UNAUTHENTICATED);
  }

  @Test
  void otherWorkloadOrNamespaceStopsBeforeReadingRequest() {
    runAs(
        "world-management-service",
        "test",
        () -> assertRefused(Context.current(), Status.Code.PERMISSION_DENIED));
    runAs(
        "game-logic-service",
        "other",
        () -> assertRefused(Context.current(), Status.Code.PERMISSION_DENIED));
  }

  @Test
  void ambientCallerStopsBeforeReadingRequest() {
    SessionContext.setContext("unit-account", List.of(), Map.of());
    try {
      runAs(
          "game-logic-service",
          "test",
          () -> assertRefused(Context.current(), Status.Code.PERMISSION_DENIED));
    } finally {
      SessionContext.clear();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void verifiedFixtureGroundVerdictRequiresAnEmptyScope(boolean populated, @TempDir Path dir)
      throws IOException {
    var qualified = groundFixture(dir, true);
    String game = qualified.request().getRoom().getGameInstanceId();
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    when(dsl.fetchValue(
            any(String.class),
            org.mockito.ArgumentMatchers.eq(game),
            org.mockito.ArgumentMatchers.eq(game),
            org.mockito.ArgumentMatchers.eq(game),
            org.mockito.ArgumentMatchers.eq(game)))
        .thenReturn(populated);
    var result = new Result();
    runAs(
        "game-logic-service",
        "dev",
        () -> qualified.service().readRunOwnedFixtureGround(qualified.request(), result));

    verify(dsl).execute("SET LOCAL statement_timeout = '1000ms'");
    if (populated) {
      assertThat(result.failure).isEqualTo(Status.Code.FAILED_PRECONDITION);
      assertThat(result.response).isNull();
      assertThat(result.completed).isFalse();
    } else {
      assertThat(result.failure).isNull();
      assertThat(result.completed).isTrue();
      assertThat(result.response.getRoom()).isEqualTo(qualified.request().getRoom());
      assertThat(result.response.getEmptyGroundVerified()).isTrue();
      assertThat(result.response.getEntitySnapshotId())
          .isEqualTo(qualified.request().getRoom().getTenantId() + ":" + game + ":R-1");
    }
  }

  @Test
  void otherFixtureProvenanceRefusesBeforeGroundQuery(@TempDir Path dir) throws IOException {
    var qualified = groundFixture(dir, false);
    var result = new Result();
    runAs(
        "game-logic-service",
        "dev",
        () -> qualified.service().readRunOwnedFixtureGround(qualified.request(), result));
    assertThat(result.failure).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(result.response).isNull();
    assertThat(result.completed).isFalse();
    verifyNoInteractions(dsl, transactions);
  }

  @Test
  void changedValidFixtureSealAfterGroundReadRefuses(@TempDir Path dir) throws IOException {
    var qualified = groundFixture(dir, true);
    Path capability = dir.resolve("capability.json");
    Path receipt = dir.resolve("receipt.json");
    var wire =
        RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(Files.readAllBytes(capability));
    var original =
        RunOwnedInitialAdmissionFixtureWireCodec.parseSourceReceipt(
            Files.readAllBytes(receipt), wire);
    String changedReceipt =
        RunOwnedInitialAdmissionFixtureWireTestData.changedVersionObservationSourceReceiptJson();
    var changed =
        RunOwnedInitialAdmissionFixtureWireCodec.parseSourceReceipt(
            changedReceipt.getBytes(java.nio.charset.StandardCharsets.UTF_8), wire);
    assertThat(changed.creationEvidence()).isEqualTo(original.creationEvidence());
    assertThat(changed.fixturePolicySeal()).isNotEqualTo(original.fixturePolicySeal());

    String game = qualified.request().getRoom().getGameInstanceId();
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    when(dsl.fetchValue(
            any(String.class),
            org.mockito.ArgumentMatchers.eq(game),
            org.mockito.ArgumentMatchers.eq(game),
            org.mockito.ArgumentMatchers.eq(game),
            org.mockito.ArgumentMatchers.eq(game)))
        .thenAnswer(ignored -> {
          Files.writeString(receipt, changedReceipt);
          return false;
        });
    var result = new Result();
    runAs(
        "game-logic-service",
        "dev",
        () -> qualified.service().readRunOwnedFixtureGround(qualified.request(), result));

    verify(dsl).execute("SET LOCAL statement_timeout = '1000ms'");
    assertThat(result.failure).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(result.response).isNull();
    assertThat(result.completed).isFalse();
  }

  @Test
  void installedActorReadRejectsMissingOrQuarantinedOwnerReceiptAndUnpinnedPeer(@TempDir Path dir)
      throws Exception {
    Path capability =
        Files.writeString(
            dir.resolve("capability.json"),
            RunOwnedInitialAdmissionFixtureWireTestData.validCapabilityJson());
    Path receipt =
        Files.writeString(
            dir.resolve("receipt.json"),
            RunOwnedInitialAdmissionFixtureWireTestData.validSourceReceiptJson());
    var wire =
        RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(Files.readAllBytes(capability));
    var source =
        RunOwnedInitialAdmissionFixtureWireCodec.parseSourceReceipt(
            Files.readAllBytes(receipt), wire);
    Files.setPosixFilePermissions(capability, PosixFilePermissions.fromString("r--------"));
    Files.setPosixFilePermissions(receipt, PosixFilePermissions.fromString("r--------"));
    var certificate = mock(X509Certificate.class);
    when(certificate.getEncoded()).thenReturn(new byte[] {4, 5, 6});
    var peer = GrpcPeerCertificateEvidence.fromCertificate(certificate).orElseThrow();
    var receipts = mock(PreseededActorAssignmentReceiptService.class);
    when(receipts.read(any())).thenReturn(Optional.empty());
    var receiver =
        RunOwnedFixtureLookEntityGrpcService.installed(
            dsl,
            transactions,
            "dev",
            wire.runId(),
            capability.toString(),
            receipt.toString(),
            peer.leafSha256(),
            receipts);
    var seal = source.fixturePolicySeal();
    var request =
        ReadPreseededActorAssignmentReceiptRequest.newBuilder()
            .setSchemaVersion(2)
            .setPlacementOperationUuid("41000000-0000-4000-8000-000000000006")
            .setAssignmentUuid("41000000-0000-4000-8000-000000000007")
            .setCanonicalAccountUuid("41000000-0000-4000-8000-000000000008")
            .setCharacterUuid("41000000-0000-4000-8000-000000000009")
            .setIntentDigest("a".repeat(64))
            .setExpectedTarget(
                PreseededActorAssignmentExpectedTarget.newBuilder()
                    .setCanonicalTenantUuid(
                        source.creationEvidence().canonicalTenantId().toString())
                    .setRealmUuid("41000000-0000-4000-8000-000000000005")
                    .setWorldSlug("demo")
                    .setRealmSlug("demo")
                    .setGameInstanceId("41000000-0000-4000-8000-000000000001")
                    .setCatalogRevision(1)
                    .setCanonicalVersionUuid("41000000-0000-4000-8000-000000000004")
                    .setFrozenPolicyDigest(seal.evidenceDigest().substring("sha256:".length()))
                    .setPlayableStateNamespaceUuid("41000000-0000-4000-8000-000000000003")
                    .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
                    .setFixturePolicySeal(
                        PreseededActorAssignmentFixturePolicySeal.newBuilder()
                            .setOperationUuid(seal.operationId().toString())
                            .setEvidenceDigest(seal.evidenceDigest())))
            .build();
    var actorWire =
        ReadRunOwnedFixtureActorReceiptRequest.newBuilder()
            .setCanonicalReceiptSelector(request.toByteString())
            .build();
    var observer = new ActorResult();
    runAs(
        "game-logic-service",
        "dev",
        () -> receiver.readRunOwnedFixtureActorReceipt(actorWire, observer));
    assertThat(observer.failure).isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(receipts);
    var qualified = new ActorResult();
    // The Compose fixture test data has different run and project names; the
    // installed loader uses the same name for both. Supply the qualified decoded
    // fixture here, while the installed service still reads immutable files.
    var installedCapability = mock(RunOwnedInitialAdmissionFixtureWireCodec.Capability.class);
    when(installedCapability.runId()).thenReturn(wire.runId());
    when(installedCapability.composeProjectName()).thenReturn(wire.runId());
    try (var codec = mockStatic(RunOwnedInitialAdmissionFixtureWireCodec.class)) {
      codec
          .when(() -> RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(any(byte[].class)))
          .thenReturn(installedCapability);
      codec
          .when(() ->
              RunOwnedInitialAdmissionFixtureWireCodec.parseSourceReceipt(
                  any(byte[].class), org.mockito.ArgumentMatchers.eq(installedCapability)))
          .thenReturn(source);
      var context =
          Context.ROOT
              .withValue(
                  GrpcPeerIdentity.CONTEXT_KEY,
                  new GrpcPeerIdentity(
                      "spiffe://firemud/ns/dev/sa/game-logic-service", "dev", "game-logic-service"))
              .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, peer);
      var noncanonical = new ActorResult();
      var duplicate =
          actorWire.toBuilder()
              .setCanonicalReceiptSelector(request.toByteString().concat(request.toByteString()))
              .build();
      context.run(() -> receiver.readRunOwnedFixtureActorReceipt(duplicate, noncanonical));
      assertThat(noncanonical.failure).isEqualTo(Status.Code.INVALID_ARGUMENT);
      var otherSeal = new ActorResult();
      var mismatch =
          request.toBuilder()
              .setExpectedTarget(
                  request.getExpectedTarget().toBuilder()
                      .setFixturePolicySeal(
                          request.getExpectedTarget().getFixturePolicySeal().toBuilder()
                              .setOperationUuid("41000000-0000-4000-8000-000000000099")))
              .build();
      var mismatchWire =
          actorWire.toBuilder().setCanonicalReceiptSelector(mismatch.toByteString()).build();
      context.run(() -> receiver.readRunOwnedFixtureActorReceipt(mismatchWire, otherSeal));
      assertThat(otherSeal.failure).isEqualTo(Status.Code.PERMISSION_DENIED);
      verifyNoInteractions(receipts);
      context.run(() -> receiver.readRunOwnedFixtureActorReceipt(actorWire, qualified));
    }
    assertThat(qualified.failure).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(qualified.response).isNull();
    verify(receipts).read(any());
    verifyNoInteractions(dsl, transactions);
  }

  private static final class ActorResult
      implements StreamObserver<ReadRunOwnedFixtureActorReceiptResponse> {
    private Status.Code failure;
    private ReadRunOwnedFixtureActorReceiptResponse response;

    @Override
    public void onNext(ReadRunOwnedFixtureActorReceiptResponse value) {
      response = value;
    }

    @Override
    public void onError(Throwable error) {
      failure = Status.fromThrowable(error).getCode();
    }

    @Override
    public void onCompleted() {}
  }

  private GroundFixture groundFixture(Path dir, boolean sameProvenance) throws IOException {
    Path capability =
        Files.writeString(
            dir.resolve("capability.json"),
            RunOwnedInitialAdmissionFixtureWireTestData.validCapabilityJson());
    Path receipt =
        Files.writeString(
            dir.resolve("receipt.json"),
            RunOwnedInitialAdmissionFixtureWireTestData.validSourceReceiptJson());
    var wire =
        RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(Files.readAllBytes(capability));
    var source =
        RunOwnedInitialAdmissionFixtureWireCodec.parseSourceReceipt(
            Files.readAllBytes(receipt), wire);
    UUID tenant = source.creationEvidence().canonicalTenantId();
    UUID game = UUID.fromString("41000000-0000-4000-8000-000000000001");
    String provenance = sameProvenance ? source.fixturePolicySeal().evidenceDigest() : digest('9');
    var world =
        new WorldRunOwnedFixtureLifecycleEvidence(
            new WorldCanonicalInstanceLifecycleEvidence.Request(
                1,
                UUID.fromString("41000000-0000-4000-8000-000000000002"),
                "dev",
                tenant,
                "demo",
                game,
                UUID.fromString("41000000-0000-4000-8000-000000000003"),
                "SHARED",
                true,
                "fixture-world-operation",
                UUID.fromString("41000000-0000-4000-8000-000000000004"),
                digest('1'),
                digest('2'),
                provenance),
            provenance,
            digest('3'),
            "ACTIVE",
            1,
            2);
    var request =
        ReadRunOwnedFixtureGroundRequest.newBuilder()
            .setRoom(
                RoomInstanceRef.newBuilder()
                    .setTenantId(tenant.toString())
                    .setGameInstanceId(game.toString())
                    .setRoomInstanceId("R-1"))
            .setWorldFixtureLifecycle(ByteString.copyFrom(world.canonicalBytes()))
            .build();
    var receiver =
        new RunOwnedFixtureLookEntityGrpcService(
            dsl,
            transactions,
            new MockEnvironment().withProperty(PreV1GateWaivers.PROPERTY, "true"),
            "dev",
            wire.runId(),
            wire.composeProjectName(),
            capability.toString(),
            receipt.toString());
    return new GroundFixture(receiver, request);
  }

  private static String digest(char digit) {
    return "sha256:" + String.valueOf(digit).repeat(64);
  }

  private record GroundFixture(
      RunOwnedFixtureLookEntityGrpcService service, ReadRunOwnedFixtureGroundRequest request) {}

  private void assertRefused(Context context, Status.Code expected) {
    var request = mock(ReadRunOwnedFixtureGroundRequest.class);
    var result = new Result();
    context.run(() -> service.readRunOwnedFixtureGround(request, result));
    assertThat(result.failure).isEqualTo(expected);
    assertThat(result.response).isNull();
    assertThat(result.completed).isFalse();
    verifyNoInteractions(request, dsl, transactions);
  }

  private static void runAs(String workload, String namespace, Runnable action) {
    Context.ROOT
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            new GrpcPeerIdentity(
                "spiffe://firemud/ns/" + namespace + "/sa/" + workload, namespace, workload))
        .run(action);
  }

  private static final class Result implements StreamObserver<ReadRunOwnedFixtureGroundResponse> {
    private Status.Code failure;
    private ReadRunOwnedFixtureGroundResponse response;
    private boolean completed;

    @Override
    public void onNext(ReadRunOwnedFixtureGroundResponse response) {
      this.response = response;
    }

    @Override
    public void onError(Throwable error) {
      failure = Status.fromThrowable(error).getCode();
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }
}
