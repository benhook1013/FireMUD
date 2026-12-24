package net.firedevops.firemud.gamelogic.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleGrpcCodec;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;
import net.firedevops.firemud.entitymanagement.v1.EntityManagementServiceGrpc.EntityManagementServiceBlockingStub;
import net.firedevops.firemud.entitymanagement.v1.ListRoomEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundResponse;
import net.firedevops.firemud.entitymanagement.v1.RunOwnedFixtureLookEntityServiceGrpc.RunOwnedFixtureLookEntityServiceBlockingStub;
import net.firedevops.firemud.gamelogic.service.impl.RunOwnedFixtureLookGrpcService;
import net.firedevops.firemud.gamelogic.v1.ResolveRunOwnedFixtureLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRunOwnedFixtureLookResponse;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.RoomSnapshot;
import net.firedevops.firemud.worldmanagement.v1.RunOwnedFixtureLookWorldServiceGrpc.RunOwnedFixtureLookWorldServiceBlockingStub;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc.WorldManagementServiceBlockingStub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.env.MockEnvironment;

/** Controlled orchestration only; no installed fixture or workload transport qualification. */
class RunOwnedFixtureLookGrpcServiceTest {
  private final RunOwnedFixtureLookWorldServiceBlockingStub world =
      mock(RunOwnedFixtureLookWorldServiceBlockingStub.class);
  private final RunOwnedFixtureLookEntityServiceBlockingStub entity =
      mock(RunOwnedFixtureLookEntityServiceBlockingStub.class);
  private final LookAggregationService look = mock(LookAggregationService.class);
  private final RunOwnedFixtureLookGrpcService service =
      new RunOwnedFixtureLookGrpcService(
          world,
          entity,
          look,
          new MockEnvironment().withProperty(PreV1GateWaivers.PROPERTY, "true"),
          "test",
          false,
          "");

  private static final String INSTALLED_LEAF =
      "b30e506dbd729220ca4db38e0584303854c5999d35b931488cdb4f9ed8814f6a";

  private enum InstalledGuard {
    MATCHING,
    MISSING_CERTIFICATE,
    WRONG_CERTIFICATE,
    MISSING_PLACEMENT
  }

  private enum Outcome {
    SUCCESS,
    POPULATED_GROUND,
    CHANGED_WORLD
  }

  @ParameterizedTest
  @EnumSource(Outcome.class)
  void requiresExactWorldEntityWorldObservationBeforeProjection(Outcome outcome) throws Exception {
    exerciseLook(outcome, null);
  }

  @ParameterizedTest
  @EnumSource(InstalledGuard.class)
  void installedModeRequiresExactLeafAndActorPlacement(InstalledGuard guard) throws Exception {
    exerciseLook(Outcome.SUCCESS, guard);
  }

  private void exerciseLook(Outcome outcome, InstalledGuard guard) throws Exception {
    boolean installed = guard != null;
    String namespace = installed ? "dev" : "test";
    var selectedService = service;
    if (installed) {
      var environment = new MockEnvironment().withProperty(PreV1GateWaivers.PROPERTY, "false");
      environment.setActiveProfiles("installed-play-kind");
      selectedService =
          new RunOwnedFixtureLookGrpcService(
              world, entity, look, environment, namespace, true, INSTALLED_LEAF);
    }
    var selector =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            1,
            UUID.fromString("41000000-0000-4000-8000-000000000002"),
            namespace,
            UUID.fromString("41000000-0000-4000-8000-000000000005"),
            "demo",
            UUID.fromString("41000000-0000-4000-8000-000000000001"),
            UUID.fromString("41000000-0000-4000-8000-000000000003"),
            "SHARED",
            true,
            "fixture-world-operation",
            UUID.fromString("41000000-0000-4000-8000-000000000004"),
            digest('1'),
            digest('2'),
            digest('3'));
    var evidence =
        new WorldRunOwnedFixtureLifecycleEvidence(
            selector, selector.expectedReleaseAttestationDigest(), digest('4'), "ACTIVE", 1, 2);
    var room =
        RoomInstanceRef.newBuilder()
            .setTenantId(selector.canonicalTenantId().toString())
            .setGameInstanceId(selector.canonicalGameInstanceId().toString())
            .setRoomInstanceId("R-1")
            .build();
    var requestBuilder =
        ReadRunOwnedFixtureLookRoomRequest.newBuilder()
            .setLifecycle(WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(selector))
            .setExpectedRoomInstanceKey(room.getRoomInstanceId())
            .setPreferredLocale("en");
    // Game Logic checks presence and forwards the exact placement selector. The World owner
    // validates its contents; this controlled orchestration test does not replace that proof.
    if (installed && guard != InstalledGuard.MISSING_PLACEMENT) {
      requestBuilder.setActorPlacement(
          CanonicalInitialPlayerLocationRequest.newBuilder()
              .setSchemaVersion(3)
              .setPlacementOperationUuid("41000000-0000-4000-8000-000000000006"));
    }
    var request = requestBuilder.build();
    var context =
        Context.ROOT.withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            new GrpcPeerIdentity(
                "spiffe://firemud/ns/" + namespace + "/sa/game-session-service",
                namespace,
                "game-session-service"));
    if (installed && guard != InstalledGuard.MISSING_CERTIFICATE) {
      var leaf = mock(X509Certificate.class);
      when(leaf.getEncoded())
          .thenReturn(
              (guard == InstalledGuard.WRONG_CERTIFICATE ? "other-leaf" : "fixture-leaf")
                  .getBytes(StandardCharsets.UTF_8));
      context =
          context.withValue(
              GrpcPeerCertificateEvidence.CONTEXT_KEY,
              GrpcPeerCertificateEvidence.fromCertificate(leaf).orElseThrow());
    }
    var result = new Result();
    var activeService = selectedService;
    Runnable resolve =
        () ->
            activeService.resolveRunOwnedFixtureLook(
                ResolveRunOwnedFixtureLookRequest.newBuilder().setRoom(request).build(), result);
    if (installed && guard != InstalledGuard.MATCHING) {
      context.run(resolve);
      assertThat(result.failure)
          .isEqualTo(
              guard == InstalledGuard.MISSING_PLACEMENT
                  ? Status.Code.INVALID_ARGUMENT
                  : Status.Code.PERMISSION_DENIED);
      assertThat(result.response).isNull();
      assertThat(result.completed).isFalse();
      verifyNoInteractions(world, entity, look);
      return;
    }
    String readFence =
        room.getTenantId() + ":" + room.getGameInstanceId() + ":" + room.getRoomInstanceId();
    var snapshot =
        RoomSnapshot.newBuilder()
            .setTenantId(room.getTenantId())
            .setGameInstanceId(room.getGameInstanceId())
            .setRoomInstanceId(room.getRoomInstanceId())
            .setRoomName("Fixture room")
            .setWorldSnapshotId(readFence)
            .build();
    var first =
        ReadRunOwnedFixtureLookRoomResponse.newBuilder()
            .setLifecycle(
                WorldCanonicalInstanceLifecycleGrpcCodec.toFixtureResponse(selector, evidence))
            .setSnapshot(snapshot)
            .build();
    var second =
        outcome == Outcome.CHANGED_WORLD
            ? first.toBuilder()
                .setSnapshot(snapshot.toBuilder().setRoomName("Changed room"))
                .build()
            : first;
    var groundRequest =
        ReadRunOwnedFixtureGroundRequest.newBuilder()
            .setRoom(room)
            .setWorldFixtureLifecycle(first.getLifecycle().getCanonicalResponseBytes())
            .build();
    var ground =
        ReadRunOwnedFixtureGroundResponse.newBuilder()
            .setRoom(room)
            .setEmptyGroundVerified(outcome != Outcome.POPULATED_GROUND)
            .setEntitySnapshotId(readFence)
            .build();
    when(world.withDeadlineAfter(2, TimeUnit.SECONDS)).thenReturn(world);
    when(entity.withDeadlineAfter(2, TimeUnit.SECONDS)).thenReturn(entity);
    var calls = new ArrayList<String>();
    when(world.readRunOwnedFixtureLookRoom(request))
        .thenAnswer(ignored -> {
          calls.add("world");
          return calls.size() == 1 ? first : second;
        });
    when(entity.readRunOwnedFixtureGround(groundRequest))
        .thenAnswer(ignored -> {
          calls.add("entity");
          return ground;
        });
    var entities =
        ListRoomEntitiesResponse.newBuilder()
            .setEntitySnapshotId(ground.getEntitySnapshotId())
            .build();
    var ordinaryWorld = mock(WorldManagementServiceBlockingStub.class);
    var ordinaryEntity = mock(EntityManagementServiceBlockingStub.class);
    var projector =
        new LookAggregationService(ordinaryWorld, ordinaryEntity, new LookResultRenderer());
    if (outcome == Outcome.SUCCESS) {
      when(look.project(snapshot, entities))
          .thenAnswer(ignored -> {
            calls.add("project");
            return projector.project(snapshot, entities);
          });
    }

    context.run(resolve);

    List<String> expected =
        switch (outcome) {
          case SUCCESS -> List.of("world", "entity", "world", "project");
          case POPULATED_GROUND -> List.of("world", "entity");
          case CHANGED_WORLD -> List.of("world", "entity", "world");
        };
    assertThat(calls).containsExactlyElementsOf(expected);
    if (outcome == Outcome.SUCCESS) {
      assertThat(result.failure).isNull();
      assertThat(result.completed).isTrue();
      var projected = result.response.getLook();
      assertThat(projected.getRoomInstance()).isEqualTo(room);
      assertThat(projected.getRoomName()).isEqualTo("Fixture room");
      assertThat(projected.getWorldSnapshotId()).isEqualTo(readFence);
      assertThat(projected.getEntitySnapshotId()).isEqualTo(readFence);
      assertThat(projected.getLookSnapshotId()).isEqualTo(readFence);
      assertThat(projected.getEntitiesList()).isEmpty();
    } else {
      assertThat(result.failure).isEqualTo(Status.Code.FAILED_PRECONDITION);
      assertThat(result.completed).isFalse();
      assertThat(result.response).isNull();
      verifyNoInteractions(look);
    }
    verifyNoInteractions(ordinaryWorld, ordinaryEntity);
  }

  @Test
  void wrongWorkloadStopsBeforeDownstreamAccess() {
    var result = new Result();
    runAs(
        "world-management-service",
        () ->
            service.resolveRunOwnedFixtureLook(
                ResolveRunOwnedFixtureLookRequest.getDefaultInstance(), result));
    assertThat(result.failure).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(result.response).isNull();
    assertThat(result.completed).isFalse();
    verifyNoInteractions(world, entity, look);
  }

  private static String digest(char digit) {
    return "sha256:" + String.valueOf(digit).repeat(64);
  }

  private static void runAs(String workload, Runnable action) {
    Context.ROOT
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            new GrpcPeerIdentity("spiffe://firemud/ns/test/sa/" + workload, "test", workload))
        .run(action);
  }

  private static final class Result implements StreamObserver<ResolveRunOwnedFixtureLookResponse> {
    private Status.Code failure;
    private ResolveRunOwnedFixtureLookResponse response;
    private boolean completed;

    @Override
    public void onNext(ResolveRunOwnedFixtureLookResponse response) {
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
