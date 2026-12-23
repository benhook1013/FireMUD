package unit.net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.security.cert.X509Certificate;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleGrpcCodec;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;
import net.firedevops.firemud.worldmanagement.service.RoomService;
import net.firedevops.firemud.worldmanagement.service.impl.RunOwnedFixtureLookWorldGrpcService;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationService;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceLifecycleReadGrpcService;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceLifecycleReadRepository;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureStartRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureStartRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadWorldCanonicalInstanceLifecycleRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadWorldCanonicalInstanceLifecycleResponse;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class WorldCanonicalInstanceLifecycleReadGrpcServiceTest {
  @Test
  void rejectsActualOrSynchronizationTransactionBeforeParsingOrOwnerAccess() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
    var malformed = ReadWorldCanonicalInstanceLifecycleRequest.getDefaultInstance();
    Collector<ReadWorldCanonicalInstanceLifecycleResponse> actual;
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      actual = call(service, malformed, peer("game-session-service", "test"));
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    Collector<ReadWorldCanonicalInstanceLifecycleResponse> synchronization;
    TransactionSynchronizationManager.initSynchronization();
    try {
      synchronization = call(service, malformed, peer("game-session-service", "test"));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
    assertThat(actual.error).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(synchronization.error).isEqualTo(Status.Code.FAILED_PRECONDITION);
    verifyNoInteractions(repository);
  }

  @Test
  void rejectsWrongServiceOrNamespaceBeforeDecodingAndStorageAccess() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
    var malformed =
        ReadWorldCanonicalInstanceLifecycleRequest.newBuilder()
            .setCanonicalRequestBytes(ByteString.copyFromUtf8("not-json"))
            .build();

    var wrongService = call(service, malformed, peer("account-service", "test"));
    var wrongNamespace = call(service, malformed, peer("game-session-service", "other"));
    var wrongRequestNamespace =
        call(
            service,
            WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(request("other")),
            peer("game-session-service", "test"));
    assertThat(wrongService.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(wrongNamespace.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(wrongRequestNamespace.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(repository);
  }

  @Test
  void rejectsMissingPeerIdentityAsUnauthenticatedBeforeStorageAccess() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");

    var result =
        call(service, ReadWorldCanonicalInstanceLifecycleRequest.getDefaultInstance(), null);

    assertThat(result.error).isEqualTo(Status.Code.UNAUTHENTICATED);
    verifyNoInteractions(repository);
  }

  @Test
  void rejectsAuthenticatedEndUserContextBeforeDecodingOrStorageAccess() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
    SessionContext.setContext("11111111-1111-4111-8111-111111111111", List.of(), Map.of());
    Collector<ReadWorldCanonicalInstanceLifecycleResponse> result;
    try {
      result =
          call(
              service,
              ReadWorldCanonicalInstanceLifecycleRequest.getDefaultInstance(),
              peer("game-session-service", "test"));
    } finally {
      SessionContext.clear();
    }
    assertThat(result.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(repository);
  }

  @Test
  void exactSameNamespaceGameSessionPeerReachesOnlyExactLifecycleRequest() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
    var read = request("test");
    when(repository.readLifecycleVariant(read)).thenReturn(Optional.empty());

    var result =
        call(
            service,
            WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(read),
            peer("game-session-service", "test"));

    assertThat(result.error).isEqualTo(Status.Code.NOT_FOUND);
    verify(repository).readLifecycleVariant(read);
  }

  @Test
  void fixtureLifecycleUsesTheSelectedOwnerVariantWithoutASecondRead() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
    var read = request("test");
    var evidence =
        new WorldRunOwnedFixtureLifecycleEvidence(
            read,
            read.expectedReleaseAttestationDigest(),
            "sha256:" + "e".repeat(64),
            "ACTIVE",
            3,
            4);
    when(repository.readLifecycleVariant(read))
        .thenReturn(
            Optional.of(
                new WorldCanonicalInstanceLifecycleReadRepository.LifecycleVariant.Fixture(
                    evidence)));

    var result =
        call(
            service,
            WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(read),
            peer("game-session-service", "test"));

    assertThat(result.error).isNull();
    assertThat(result.completed).isTrue();
    assertThat(WorldCanonicalInstanceLifecycleGrpcCodec.fromFixtureResponse(read, result.value))
        .isEqualTo(evidence);
    verify(repository).readLifecycleVariant(read);
    verifyNoMoreInteractions(repository);
  }

  @Test
  void authoredOnlyCompositionDoesNotReadFixtureLifecycleOrStartRoom() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = WorldCanonicalInstanceLifecycleReadGrpcService.authoredOnly(repository, "test");
    var read = request("test");
    when(repository.read(read)).thenReturn(Optional.empty());
    var result =
        call(
            service,
            WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(read),
            peer("game-session-service", "test"));
    assertThat(result.error).isEqualTo(Status.Code.NOT_FOUND);
    var room = new Collector<ReadRunOwnedFixtureStartRoomResponse>();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer("game-session-service", "test"))
        .run(
            () ->
                service.readRunOwnedFixtureStartRoom(
                    ReadRunOwnedFixtureStartRoomRequest.getDefaultInstance(), room));
    assertThat(room.error).isEqualTo(Status.Code.UNIMPLEMENTED);
    verify(repository).read(read);
    verifyNoMoreInteractions(repository);
  }

  @Test
  void fixtureOnlyCompositionReadsTheFixtureOwnerOnce() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = WorldCanonicalInstanceLifecycleReadGrpcService.fixtureOnly(repository, "test");
    var read = request("test");
    var evidence =
        new WorldRunOwnedFixtureLifecycleEvidence(
            read,
            read.expectedReleaseAttestationDigest(),
            "sha256:" + "e".repeat(64),
            "ACTIVE",
            3,
            4);
    when(repository.readRunOwnedFixture(read)).thenReturn(Optional.of(evidence));

    var result =
        call(
            service,
            WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(read),
            peer("game-session-service", "test"));

    assertThat(result.error).isNull();
    assertThat(result.completed).isTrue();
    assertThat(WorldCanonicalInstanceLifecycleGrpcCodec.fromFixtureResponse(read, result.value))
        .isEqualTo(evidence);
    verify(repository).readRunOwnedFixture(read);
    verifyNoMoreInteractions(repository);
  }

  @Test
  void mapsSpringResourceFailureToUnavailableWithoutLeakingStorageDetails() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
    var read = request("test");
    when(repository.readLifecycleVariant(read))
        .thenThrow(new DataAccessResourceFailureException("private storage detail"));

    var result =
        call(
            service,
            WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(read),
            peer("game-session-service", "test"));

    assertThat(result.error).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(result.description).doesNotContain("private storage detail");
    verify(repository).readLifecycleVariant(read);
  }

  @Test
  void mapsTransactionCreationFailureToUnavailableWithoutLeakingStorageDetails() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
    var read = request("test");
    when(repository.readLifecycleVariant(read))
        .thenThrow(new CannotCreateTransactionException("private transaction detail"));

    var result =
        call(
            service,
            WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(read),
            peer("game-session-service", "test"));

    assertThat(result.error).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(result.description)
        .isEqualTo("Canonical World lifecycle storage is temporarily unavailable")
        .doesNotContain("private transaction detail");
    verify(repository).readLifecycleVariant(read);
  }

  @Test
  void classifiesJooqAndSpringStorageFailuresAtTheLifecycleRpcBoundary() {
    List<StorageFailureCase> failures =
        List.of(
            new StorageFailureCase(jooqFailure("22P02"), Status.Code.INTERNAL),
            new StorageFailureCase(jooqFailure("40001"), Status.Code.ABORTED),
            new StorageFailureCase(springFailure("22P02"), Status.Code.INTERNAL),
            new StorageFailureCase(springFailure("40001"), Status.Code.ABORTED));

    for (StorageFailureCase failure : failures) {
      var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
      var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
      var read = request("test");
      when(repository.readLifecycleVariant(read)).thenThrow(failure.failure);

      var result =
          call(
              service,
              WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(read),
              peer("game-session-service", "test"));

      assertThat(result.error).isEqualTo(failure.expectedCode);
      assertThat(result.description).doesNotContain("private SQL detail");
      verify(repository).readLifecycleVariant(read);
    }
  }

  @Test
  void mapsNonSqlTooManyRowsToFailedPreconditionWithoutLeakingDetails() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
    var read = request("test");
    when(repository.readLifecycleVariant(read))
        .thenThrow(new org.jooq.exception.TooManyRowsException("private duplicate evidence"));

    var result =
        call(
            service,
            WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(read),
            peer("game-session-service", "test"));

    assertThat(result.error).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(result.description).doesNotContain("private duplicate evidence");
    verify(repository).readLifecycleVariant(read);
  }

  @Test
  void authenticatedPeerWithMalformedRequestFailsBeforeStorageAccess() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
    var malformed =
        ReadWorldCanonicalInstanceLifecycleRequest.newBuilder()
            .setCanonicalRequestBytes(ByteString.copyFromUtf8("not-json"))
            .build();

    var result = call(service, malformed, peer("game-session-service", "test"));

    assertThat(result.error).isEqualTo(Status.Code.INVALID_ARGUMENT);
    verifyNoInteractions(repository);
  }

  @Test
  void fixtureStartRoomRequiresTheExactGameSessionPeerAndReturnsTheOwnerRoom() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
    var read = request("test");
    var request =
        ReadRunOwnedFixtureStartRoomRequest.newBuilder()
            .setLifecycle(WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(read))
            .build();

    var rejected = new Collector<ReadRunOwnedFixtureStartRoomResponse>();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer("game-logic-service", "test"))
        .run(() -> service.readRunOwnedFixtureStartRoom(request, rejected));
    assertThat(rejected.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(repository);

    var evidence =
        new WorldRunOwnedFixtureLifecycleEvidence(
            read,
            read.expectedReleaseAttestationDigest(),
            "sha256:" + "e".repeat(64),
            "ACTIVE",
            3,
            4);
    when(repository.readRunOwnedFixtureStartRoom(read))
        .thenReturn(
            Optional.of(
                new WorldCanonicalInstanceLifecycleReadRepository.FixtureStartRoom(
                    evidence, "R-37")));
    var admitted = new Collector<ReadRunOwnedFixtureStartRoomResponse>();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer("game-session-service", "test"))
        .run(() -> service.readRunOwnedFixtureStartRoom(request, admitted));

    assertThat(admitted.error).isNull();
    assertThat(admitted.completed).isTrue();
    assertThat(admitted.value.getRoomInstanceKey()).isEqualTo("R-37");
    assertThat(admitted.value.hasRegion()).isFalse();
    assertThat(
            WorldCanonicalInstanceLifecycleGrpcCodec.fromFixtureResponse(
                read, admitted.value.getLifecycle()))
        .isEqualTo(evidence);
    verify(repository).readRunOwnedFixtureStartRoom(read);
  }

  @Test
  void fixtureStartRegionRequiresExactEpochAndAuthenticatedOwnerRead() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var service = WorldCanonicalInstanceLifecycleReadGrpcService.fixtureOnly(repository, "test");
    var selector = request("test");
    var request =
        ReadRunOwnedFixtureStartRoomRequest.newBuilder()
            .setLifecycle(WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(selector))
            .setExpectedRegionLifecycleEpoch(3)
            .build();
    var fixture =
        new WorldRunOwnedFixtureLifecycleEvidence(
            selector,
            selector.expectedReleaseAttestationDigest(),
            "sha256:" + "e".repeat(64),
            "ACTIVE",
            3,
            4);
    UUID template = UUID.randomUUID();
    UUID canonical = UUID.randomUUID();
    UUID operational = UUID.randomUUID();
    when(repository.readFixturePlacementTopology(selector, 3))
        .thenReturn(
            Optional.of(
                new WorldCanonicalInstanceLifecycleReadRepository.FixturePlacementTopology(
                    fixture, 21, template, 37, 37, canonical, operational)));
    when(repository.readFixturePlacementTopology(selector, 4)).thenReturn(Optional.empty());

    var rejected = new Collector<ReadRunOwnedFixtureStartRoomResponse>();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer("game-logic-service", "test"))
        .run(() -> service.readRunOwnedFixtureStartRoom(request, rejected));
    assertThat(rejected.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(repository);

    var admitted = new Collector<ReadRunOwnedFixtureStartRoomResponse>();
    var stale = new Collector<ReadRunOwnedFixtureStartRoomResponse>();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer("game-session-service", "test"))
        .run(() -> {
          service.readRunOwnedFixtureStartRoom(request, admitted);
          service.readRunOwnedFixtureStartRoom(
              request.toBuilder().setExpectedRegionLifecycleEpoch(4).build(), stale);
        });
    assertThat(admitted.error).isNull();
    assertThat(admitted.value.getRoomInstanceKey()).isEqualTo("R-37");
    assertThat(admitted.completed).isTrue();
    assertThat(admitted.value.hasRegion()).isTrue();
    assertThat(
            WorldCanonicalInstanceLifecycleGrpcCodec.fromFixtureResponse(
                selector, admitted.value.getLifecycle()))
        .isEqualTo(fixture);
    assertThat(admitted.value.getRegion().getPrivateWorldInstanceKey()).isEqualTo(21);
    assertThat(admitted.value.getRegion().getRoomTemplateUuid()).isEqualTo(template.toString());
    assertThat(admitted.value.getRegion().getCanonicalRegionInstanceUuid())
        .isEqualTo(canonical.toString());
    assertThat(admitted.value.getRegion().getOperationalRegionUuid())
        .isEqualTo(operational.toString());
    assertThat(stale.error).isEqualTo(Status.Code.NOT_FOUND);
  }

  @Test
  void installedFixtureLookRequiresThePinnedGameLogicLeaf() throws Exception {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var rooms = mock(RoomService.class);
    var placements = mock(CanonicalInitialPlayerLocationService.class);
    var pinnedLeaf = mock(X509Certificate.class);
    when(pinnedLeaf.getEncoded()).thenReturn(new byte[] {1});
    var pinned = GrpcPeerCertificateEvidence.fromCertificate(pinnedLeaf).orElseThrow();
    var otherLeaf = mock(X509Certificate.class);
    when(otherLeaf.getEncoded()).thenReturn(new byte[] {2});
    var other = GrpcPeerCertificateEvidence.fromCertificate(otherLeaf).orElseThrow();
    var look =
        RunOwnedFixtureLookWorldGrpcService.installed(
            repository, rooms, "dev", placements, pinned.leafSha256());
    var request = ReadRunOwnedFixtureLookRoomRequest.getDefaultInstance();
    var peerContext =
        Context.current()
            .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer("game-logic-service", "dev"));
    var absent = new Collector<ReadRunOwnedFixtureLookRoomResponse>();
    var rejected = new Collector<ReadRunOwnedFixtureLookRoomResponse>();
    var admitted = new Collector<ReadRunOwnedFixtureLookRoomResponse>();

    peerContext.run(() -> look.readRunOwnedFixtureLookRoom(request, absent));
    peerContext
        .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, other)
        .run(() -> look.readRunOwnedFixtureLookRoom(request, rejected));
    peerContext
        .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, pinned)
        .run(() -> look.readRunOwnedFixtureLookRoom(request, admitted));

    assertThat(absent.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(rejected.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(admitted.error).isEqualTo(Status.Code.INVALID_ARGUMENT);
    verifyNoInteractions(repository, rooms, placements);
  }

  @Test
  void fixtureRoomReadsDistinguishInconsistentEvidenceFromUnavailableAndMissing() {
    var repository = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    var rooms = mock(RoomService.class);
    var start = new WorldCanonicalInstanceLifecycleReadGrpcService(repository, "test");
    var look = new RunOwnedFixtureLookWorldGrpcService(repository, rooms, "test");
    var selector = request("test");
    var lifecycleRequest = WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(selector);
    var startRequest =
        ReadRunOwnedFixtureStartRoomRequest.newBuilder().setLifecycle(lifecycleRequest).build();
    var lookRequest =
        ReadRunOwnedFixtureLookRoomRequest.newBuilder()
            .setLifecycle(lifecycleRequest)
            .setExpectedRoomInstanceKey("R-37")
            .setPreferredLocale("en")
            .build();
    var invalid =
        new WorldCanonicalInstanceLifecycleReadRepository.InvalidLifecycleEvidenceException(
            "private fixture evidence");
    var unavailable = new CannotCreateTransactionException("private fixture transaction");
    var transientStorage =
        new org.jooq.exception.DataAccessException(
            "private fixture storage", new SQLException("private fixture connection", "08006"));
    var permanentStorage =
        new org.jooq.exception.DataAccessException(
            "private fixture storage", new SQLException("private fixture schema", "42703"));
    var duplicate = new org.jooq.exception.TooManyRowsException("private fixture rows");
    var unexpected = new IllegalStateException("private fixture implementation");
    when(repository.readRunOwnedFixtureStartRoom(selector))
        .thenThrow(invalid, unavailable, transientStorage, permanentStorage, duplicate, unexpected)
        .thenReturn(Optional.empty());
    when(repository.readRunOwnedFixtureStartRoomView(selector, "R-37", "en", rooms))
        .thenThrow(invalid, unavailable, transientStorage, permanentStorage, duplicate, unexpected)
        .thenReturn(Optional.empty());

    for (var code :
        List.of(
            Status.Code.FAILED_PRECONDITION,
            Status.Code.UNAVAILABLE,
            Status.Code.UNAVAILABLE,
            Status.Code.INTERNAL,
            Status.Code.FAILED_PRECONDITION,
            Status.Code.INTERNAL,
            Status.Code.NOT_FOUND)) {
      var startResult = new Collector<ReadRunOwnedFixtureStartRoomResponse>();
      Context.current()
          .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer("game-session-service", "test"))
          .run(() -> start.readRunOwnedFixtureStartRoom(startRequest, startResult));
      assertThat(startResult.error).isEqualTo(code);
      assertThat(String.valueOf(startResult.description)).doesNotContain("private fixture");

      var lookResult = new Collector<ReadRunOwnedFixtureLookRoomResponse>();
      Context.current()
          .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer("game-logic-service", "test"))
          .run(() -> look.readRunOwnedFixtureLookRoom(lookRequest, lookResult));
      assertThat(lookResult.error).isEqualTo(code);
      assertThat(String.valueOf(lookResult.description)).doesNotContain("private fixture");
    }
    verifyNoInteractions(rooms);
  }

  private static Collector<ReadWorldCanonicalInstanceLifecycleResponse> call(
      WorldCanonicalInstanceLifecycleReadGrpcService service,
      ReadWorldCanonicalInstanceLifecycleRequest request,
      GrpcPeerIdentity peer) {
    var response = new Collector<ReadWorldCanonicalInstanceLifecycleResponse>();
    Context context =
        peer == null
            ? Context.ROOT
            : Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer);
    Context previous = context.attach();
    try {
      service.readWorldCanonicalInstanceLifecycle(request, response);
    } finally {
      context.detach(previous);
    }
    return response;
  }

  private static WorldCanonicalInstanceLifecycleEvidence.Request request(String namespace) {
    return new WorldCanonicalInstanceLifecycleEvidence.Request(
        1,
        UUID.fromString("11111111-1111-4111-8111-111111111111"),
        namespace,
        UUID.fromString("22222222-2222-4222-8222-222222222222"),
        "starter-world",
        UUID.fromString("33333333-3333-4333-8333-333333333333"),
        UUID.fromString("44444444-4444-4444-8444-444444444444"),
        "SHARED",
        true,
        "control-request",
        UUID.fromString("55555555-5555-4555-8555-555555555555"),
        "sha256:" + "a".repeat(64),
        "sha256:" + "b".repeat(64),
        "sha256:" + "c".repeat(64));
  }

  private static GrpcPeerIdentity peer(String service, String namespace) {
    return new GrpcPeerIdentity(
        "spiffe://firemud/ns/" + namespace + "/sa/" + service, namespace, service);
  }

  private static org.jooq.exception.DataAccessException jooqFailure(String sqlState) {
    return new org.jooq.exception.DataAccessException(
        "private SQL detail", new SQLException("private SQL detail", sqlState));
  }

  private static org.springframework.dao.DataAccessException springFailure(String sqlState) {
    return new org.springframework.dao.DataAccessException(
        "private SQL detail", new SQLException("private SQL detail", sqlState)) {};
  }

  private record StorageFailureCase(Throwable failure, Status.Code expectedCode) {}

  private static final class Collector<T> implements StreamObserver<T> {
    private T value;
    private Status.Code error;
    private String description;
    private boolean completed;

    @Override
    public void onNext(T response) {
      value = response;
    }

    @Override
    public void onError(Throwable failure) {
      assertThat(value).isNull();
      assertThat(completed).isFalse();
      error = Status.fromThrowable(failure).getCode();
      description = Status.fromThrowable(failure).getDescription();
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }
}
