package net.firedevops.firemud.accountservice.charactercreate;

import static net.firedevops.firemud.accountservice.charactercreate.AccountCharacterCreateOwnerSourceFixture.FIXTURE_ID;
import static net.firedevops.firemud.accountservice.charactercreate.AccountCharacterCreateOwnerSourceFixture.NAMESPACE;
import static net.firedevops.firemud.accountservice.charactercreate.AccountCharacterCreateOwnerSourceFixture.digest;
import static net.firedevops.firemud.accountservice.charactercreate.AccountCharacterCreateOwnerSourceFixture.fixture;
import static net.firedevops.firemud.accountservice.charactercreate.AccountCharacterCreateOwnerSourceFixture.sourceBinding;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import io.grpc.Server;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamedesign.AuthoredInitialActorCoreProjection;
import net.firedevops.firemud.common.gamedesign.AuthoredInitialActorCoreReadEvidence;
import net.firedevops.firemud.common.gamedesign.AuthoredInitialActorCoreReadGrpcCodec;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamesession.v1.CharacterCreatePublicSourceServiceGrpc;
import net.firedevops.firemud.gamesession.v1.ReadCharacterCreatePublicSourceRequest;
import net.firedevops.firemud.gamesession.v1.ReadCharacterCreatePublicSourceResponse;
import net.firedevops.firemud.gamesession.v1.ResolveCharacterCreatePublicTargetRequest;
import net.firedevops.firemud.gamesession.v1.ResolveCharacterCreatePublicTargetResponse;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Production client init/channel and closed owner-codec proof over controlled loopback PKI. Valid
 * owner-shaped results are stipulated fixtures with a matching closed authored projection. This
 * proves transport and complete byte/target binding, not genuine production publication, bootstrap
 * issuance, issued scope, membership, protection, allocation or admission.
 */
@Timeout(120)
class AccountCharacterCreatePublicSourceClientMtlsTest {
  @TempDir static Path directory;
  private static LoopbackMtlsTestPki.Pki pki;
  private static AccountCharacterCreateOwnerSourceFixture.Fixture fixture;

  @BeforeAll
  static void setUp() throws Exception {
    pki =
        LoopbackMtlsTestPki.create(
            directory,
            "Account public source test CA",
            new LoopbackMtlsTestPki.IdentitySpec(
                "account", "spiffe://firemud/ns/test/sa/account-service", false),
            new LoopbackMtlsTestPki.IdentitySpec(
                "server", "spiffe://firemud/ns/test/sa/game-session-service", true),
            new LoopbackMtlsTestPki.IdentitySpec(
                "wrong-service", "spiffe://firemud/ns/test/sa/social-groups-service", true),
            new LoopbackMtlsTestPki.IdentitySpec(
                "wrong-namespace", "spiffe://firemud/ns/other/sa/game-session-service", true));
    fixture = fixture();
  }

  @Test
  void resolvesFriendlySelectorsToExactOwnerCanonicalTargetWithoutCallerIdentities()
      throws Exception {
    try (var owner = owner("server");
        var client = client(owner)) {
      client.init();
      var result = client.resolve("synthetic-world", "realm", FIXTURE_ID);
      assertThat(owner.targetReceived).containsExactly(targetRequest());
      assertThat(result.response().toByteArray()).containsExactly(targetResponse().toByteArray());
      assertThat(result.response().getCanonicalGameInstanceId())
          .isEqualTo(fixture.world().request().canonicalGameInstanceId().toString());
      assertThat(result.response().getCatalog().getPlayableStateNamespaceId())
          .isEqualTo(fixture.world().request().playableStateNamespaceId().toString());
      assertThat(result.response().getPointer().getUpdatedAt())
          .isEqualTo("2026-10-24T00:00:00.123456789Z");
      assertThat(owner.received).isEmpty();
    }
  }

  @Test
  void targetResolutionRejectsWrongServerBeforeAnyRpc() throws Exception {
    for (String identity : List.of("wrong-service", "wrong-namespace")) {
      try (var owner = owner(identity);
          var client = client(owner)) {
        client.init();
        assertThatThrownBy(() -> client.resolve("synthetic-world", "realm", FIXTURE_ID))
            .isInstanceOf(StatusRuntimeException.class);
        assertThat(owner.targetReceived).isEmpty();
        assertThat(owner.received).isEmpty();
      }
    }
  }

  @Test
  void targetResolutionRejectsMalformedSelectorsUninitializedClientAndAmbientSqlBeforeRpc()
      throws Exception {
    try (var owner = owner("server");
        var client = client(owner)) {
      assertThatThrownBy(() -> client.resolve("synthetic-world", "realm", FIXTURE_ID))
          .isInstanceOf(IllegalStateException.class);
      client.init();
      for (String slug : List.of("", "World", " world", "world_1", "x".repeat(16 * 1024))) {
        assertThatThrownBy(() -> client.resolve(slug, "realm", FIXTURE_ID))
            .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> client.resolve("synthetic-world", slug, FIXTURE_ID))
            .isInstanceOf(RuntimeException.class);
      }
      assertThatThrownBy(() -> client.resolve("synthetic-world", "realm", new UUID(0, 0)))
          .isInstanceOf(RuntimeException.class);
      assertThatThrownBy(() -> client.resolve("synthetic-world", "realm", null))
          .isInstanceOf(RuntimeException.class);
      TransactionSynchronizationManager.initSynchronization();
      try {
        assertThatThrownBy(() -> client.resolve("synthetic-world", "realm", FIXTURE_ID))
            .isInstanceOf(IllegalStateException.class);
      } finally {
        TransactionSynchronizationManager.clearSynchronization();
      }
      assertThat(owner.targetReceived).isEmpty();
    }
  }

  @Test
  void targetResolutionRejectsChangedEchoPrivatePolicyAndInconsistentOwnerMetadata()
      throws Exception {
    var good = targetResponse();
    try (var owner = owner("server");
        var client = client(owner)) {
      client.init();
      for (var changed :
          List.of(
              good.toBuilder()
                  .setRequest(
                      targetRequest().toBuilder().setReadRequestId(UUID.randomUUID().toString()))
                  .build(),
              good.toBuilder()
                  .setRequest(targetRequest().toBuilder().setTargetNamespace("other"))
                  .build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().setPublicProduction(false))
                  .build(),
              good.toBuilder().setCatalog(good.getCatalog().toBuilder().setVisible(false)).build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().setCharacterCreationPolicy("PRESEEDED"))
                  .build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().setStateScope("ISOLATED"))
                  .build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().setWorldSlug("other-world"))
                  .build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().setRealmSlug("other-realm"))
                  .build(),
              good.toBuilder()
                  .setCatalog(
                      good.getCatalog().toBuilder().setRealmId(UUID.randomUUID().toString()))
                  .build(),
              good.toBuilder()
                  .setCatalog(
                      good.getCatalog().toBuilder().setTenantId(UUID.randomUUID().toString()))
                  .build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().clearPlayableStateNamespaceId())
                  .build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().clearWorldDisplayName())
                  .build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().setCatalogRevision(0))
                  .build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().setUnknownFields(unknown()))
                  .build(),
              good.toBuilder()
                  .setPointer(good.getPointer().toBuilder().setCatalogRevision(99))
                  .build(),
              good.toBuilder()
                  .setPointer(good.getPointer().toBuilder().setPointerVersion(0))
                  .build(),
              good.toBuilder()
                  .setPointer(good.getPointer().toBuilder().setAdmissionState("CLOSED"))
                  .build(),
              good.toBuilder().setPointer(good.getPointer().toBuilder().clearUpdatedAt()).build(),
              good.toBuilder()
                  .setPointer(good.getPointer().toBuilder().setUnknownFields(unknown()))
                  .build(),
              good.toBuilder().setCanonicalGameInstanceId(UUID.randomUUID().toString()).build(),
              good.toBuilder().setCanonicalVersionId("42").build(),
              good.toBuilder().setActiveLifecycleEpoch(0).build(),
              good.toBuilder().setUnknownFields(unknown()).build(),
              good.toBuilder().clearCatalog().build(),
              good.toBuilder().clearPointer().build())) {
        owner.targetResponse.set(changed);
        assertThatThrownBy(() -> client.resolve("synthetic-world", "realm", FIXTURE_ID))
            .isInstanceOf(RuntimeException.class);
      }
      owner.targetResponse.set(good);
      assertThat(client.resolve("synthetic-world", "realm", FIXTURE_ID).response()).isEqualTo(good);
    }
  }

  @Test
  void targetResolutionPreservesOwnerAmbiguityErrorAndEnforces64KiBTransportBound()
      throws Exception {
    try (var owner = owner("server");
        var client = client(owner)) {
      client.init();
      owner.targetError.set(
          io.grpc.Status.FAILED_PRECONDITION.withDescription("Ambiguous public target"));
      assertThatThrownBy(() -> client.resolve("synthetic-world", "realm", FIXTURE_ID))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode())
                    .isEqualTo(io.grpc.Status.Code.FAILED_PRECONDITION);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Ambiguous public target");
              });
      owner.targetError.set(null);
      owner.targetResponse.set(
          targetResponse().toBuilder()
              .setCatalog(
                  targetResponse().getCatalog().toBuilder()
                      .setWorldDisplayName(
                          "x"
                              .repeat(
                                  AccountCharacterCreatePublicSourceClient.MAX_TARGET_WIRE_BYTES)))
              .build());
      assertThatThrownBy(() -> client.resolve("synthetic-world", "realm", FIXTURE_ID))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(io.grpc.Status.Code.RESOURCE_EXHAUSTED));
      assertThat(owner.targetReceived).containsExactly(targetRequest(), targetRequest());
    }
  }

  private static ResolveCharacterCreatePublicTargetRequest targetRequest() {
    return ResolveCharacterCreatePublicTargetRequest.newBuilder()
        .setSchemaVersion(1)
        .setReadRequestId(FIXTURE_ID.toString())
        .setTargetNamespace(NAMESPACE)
        .setWorldSlug("synthetic-world")
        .setRealmSlug("realm")
        .build();
  }

  private static ResolveCharacterCreatePublicTargetResponse targetResponse() {
    return ResolveCharacterCreatePublicTargetResponse.newBuilder()
        .setSchemaVersion(1)
        .setRequest(targetRequest())
        .setCatalog(fixture.response().getCatalog())
        .setPointer(fixture.response().getPointer())
        .setCanonicalGameInstanceId(fixture.request().getCanonicalGameInstanceId())
        .setCanonicalVersionId(fixture.response().getCanonicalVersionId())
        .setActiveLifecycleEpoch(fixture.response().getActiveLifecycleEpoch())
        .build();
  }

  @Test
  void actualInitializedClientPreservesExactRequestAndCompleteTypedOwnerSources() throws Exception {
    try (var owner = owner("server");
        var client = client(owner)) {
      client.init();
      var result = client.read(fixture.request());
      assertThat(owner.received).containsExactly(fixture.request());
      assertThat(result.response().toByteArray()).containsExactly(fixture.response().toByteArray());
      assertThat(result.authored().canonicalBytes())
          .containsExactly(fixture.authored().canonicalBytes());
      assertThat(result.authored().projections()).hasSize(1);
      assertThat(result.world().canonicalBytes()).containsExactly(fixture.world().canonicalBytes());
      assertThat(result.response().getOriginalControlPlaneRequestId())
          .isEqualTo("world-lifecycle-control-request");
      assertThat(result.response().getPointer().getUpdatedAt())
          .isEqualTo("2026-10-24T00:00:00.123456789Z");
    }
  }

  @Test
  void wrongServerServiceAndNamespaceAreRejectedBeforeAnyReceivedRpc() throws Exception {
    for (String identity : List.of("wrong-service", "wrong-namespace")) {
      try (var owner = owner(identity);
          var client = client(owner)) {
        client.init();
        assertThatThrownBy(() -> client.read(fixture.request()))
            .isInstanceOf(StatusRuntimeException.class);
        assertThat(owner.received).isEmpty();
      }
    }
  }

  @Test
  void absentInitializationAndAmbientSqlRefuseBeforeAnyReceivedRpc() throws Exception {
    try (var owner = owner("server");
        var client = client(owner)) {
      assertThatThrownBy(() -> client.read(fixture.request()))
          .isInstanceOf(IllegalStateException.class);
      client.init();
      TransactionSynchronizationManager.initSynchronization();
      try {
        assertThatThrownBy(() -> client.read(fixture.request()))
            .isInstanceOf(IllegalStateException.class);
      } finally {
        TransactionSynchronizationManager.clearSynchronization();
      }
      TransactionSynchronizationManager.setActualTransactionActive(true);
      try {
        assertThatThrownBy(() -> client.read(fixture.request()))
            .isInstanceOf(IllegalStateException.class);
      } finally {
        TransactionSynchronizationManager.setActualTransactionActive(false);
      }
      assertThat(owner.received).isEmpty();
    }
  }

  @Test
  void malformedAndChangedRequestSelectorsRefuseBeforeAnyReceivedRpc() throws Exception {
    var request = fixture.request();
    try (var owner = owner("server");
        var client = client(owner)) {
      client.init();
      for (var changed :
          List.of(
              request.toBuilder().setSchemaVersion(2).build(),
              request.toBuilder().setTargetNamespace("other").build(),
              request.toBuilder().setPlayableStateScope("ISOLATED").build(),
              request.toBuilder().setCanonicalGameInstanceId("invalid").build(),
              request.toBuilder().setWorldSlug("x".repeat(16 * 1024)).build(),
              request.toBuilder().setUnknownFields(unknown()).build(),
              request.toBuilder().setConnectScopeExpiresAt(request.getEvaluatedAt()).build())) {
        assertThatThrownBy(() -> client.read(changed)).isInstanceOf(RuntimeException.class);
      }
      assertThat(owner.received).isEmpty();
    }
  }

  @Test
  void changedEchoTargetsProvenanceClosedBodiesAndInactiveWorldFailClosed() throws Exception {
    var good = fixture.response();
    var world = fixture.world();
    var inactive =
        new WorldCanonicalInstanceLifecycleEvidence(
            world.request(),
            world.launchBinding(),
            world.startLocation(),
            world.runtimeRoomInstanceId(),
            "TERMINATING",
            world.lifecycleEpoch(),
            world.rowVersion(),
            world.captureId(),
            world.graphSha256(),
            world.preparationInputDigest(),
            world.operationalRegionAssignments());
    var otherLaunch = fixture("other-authored-launch-descriptor").world();
    var authored = fixture.authored();
    var noProjections =
        AuthoredInitialActorCoreReadGrpcCodec.toResponse(
            new AuthoredInitialActorCoreReadEvidence.ReadResult(
                authored.request(), authored.associationRead(), authored.descriptor(), List.of()));
    var extraProjection =
        AuthoredInitialActorCoreProjection.fromValidatedBinding(
            UUID.randomUUID(),
            sourceBinding(
                authored.associationRead().association(),
                authored.associationRead().association().sourceOperationId()));
    var ambiguousProjections =
        AuthoredInitialActorCoreReadGrpcCodec.toResponse(
            new AuthoredInitialActorCoreReadEvidence.ReadResult(
                authored.request(),
                authored.associationRead(),
                authored.descriptor(),
                List.of(authored.projections().getFirst(), extraProjection)));
    try (var owner = owner("server");
        var client = client(owner)) {
      client.init();
      for (var changed :
          List.of(
              good.toBuilder()
                  .setRequest(good.getRequest().toBuilder().setPointerVersion(99))
                  .build(),
              good.toBuilder()
                  .setCatalog(
                      good.getCatalog().toBuilder().setRealmId(UUID.randomUUID().toString()))
                  .build(),
              good.toBuilder()
                  .setPointer(
                      good.getPointer().toBuilder()
                          .setAdmissibleGameInstanceId(UUID.randomUUID().toString()))
                  .build(),
              good.toBuilder().setCatalog(good.getCatalog().toBuilder().setVisible(false)).build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().setWorldDisplayName("Different world"))
                  .build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().setRealmDisplayName("Different realm"))
                  .build(),
              good.toBuilder()
                  .setPointer(good.getPointer().toBuilder().setAdmissionState("CLOSED"))
                  .build(),
              good.toBuilder()
                  .setCatalog(good.getCatalog().toBuilder().setUnknownFields(unknown()))
                  .build(),
              good.toBuilder()
                  .setPointer(good.getPointer().toBuilder().setUnknownFields(unknown()))
                  .build(),
              good.toBuilder().setCanonicalVersionId(UUID.randomUUID().toString()).build(),
              good.toBuilder().setOriginalControlPlaneRequestId("different-original").build(),
              good.toBuilder().setOriginalOwnerAttemptId(UUID.randomUUID().toString()).build(),
              good.toBuilder().setOriginalOwnerFence(good.getOriginalOwnerFence() + 1).build(),
              good.toBuilder().setActiveLifecycleEpoch(good.getActiveLifecycleEpoch() + 1).build(),
              good.toBuilder().setAuthoredSource(noProjections).build(),
              good.toBuilder().setAuthoredSource(ambiguousProjections).build(),
              good.toBuilder()
                  .setAuthoredSource(
                      good.getAuthoredSource().toBuilder()
                          .setCanonicalResultBytes(ByteString.copyFromUtf8("{}")))
                  .build(),
              good.toBuilder()
                  .setAuthoredSource(
                      good.getAuthoredSource().toBuilder().setResultDigest(digest('0')))
                  .build(),
              good.toBuilder()
                  .setAuthoredSource(
                      good.getAuthoredSource().toBuilder().setUnknownFields(unknown()))
                  .build(),
              good.toBuilder().setWorldLifecycleEvidence(ByteString.copyFromUtf8("{}")).build(),
              good.toBuilder()
                  .setWorldLifecycleEvidence(ByteString.copyFrom(inactive.canonicalBytes()))
                  .build(),
              good.toBuilder()
                  .setWorldLifecycleEvidence(ByteString.copyFrom(otherLaunch.canonicalBytes()))
                  .build(),
              good.toBuilder().setUnknownFields(unknown()).build())) {
        owner.response.set(changed);
        assertThatThrownBy(() -> client.read(fixture.request()))
            .isInstanceOf(RuntimeException.class);
      }
      assertThat(owner.received).isNotEmpty().allMatch(fixture.request()::equals);
      owner.response.set(good);
      assertThat(client.read(fixture.request()).response()).isEqualTo(good);
    }
  }

  @Test
  void inboundTransportRejectsResponseBeyond32MiBBeforeSourceDecoding() throws Exception {
    try (var owner = owner("server");
        var client = client(owner)) {
      client.init();
      owner.response.set(
          fixture.response().toBuilder()
              .setWorldLifecycleEvidence(
                  ByteString.copyFrom(
                      new byte[AccountCharacterCreatePublicSourceClient.MAX_SOURCE_WIRE_BYTES]))
              .build());
      assertThatThrownBy(() -> client.read(fixture.request()))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(io.grpc.Status.Code.RESOURCE_EXHAUSTED));
      assertThat(owner.received).containsExactly(fixture.request());
    }
  }

  private static UnknownFieldSet unknown() {
    return UnknownFieldSet.newBuilder()
        .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
        .build();
  }

  private static AccountCharacterCreatePublicSourceClient client(Owner owner) throws Exception {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setGameSessionService("127.0.0.1:" + owner.server.getPort());
    return new AccountCharacterCreatePublicSourceClient(
        endpoints,
        pki.clientProperties(directory, pki.identity("account")),
        new GrpcChannelFactory(),
        NAMESPACE);
  }

  private static Owner owner(String name) throws Exception {
    var response = new AtomicReference<>(fixture.response());
    var received = new CopyOnWriteArrayList<ReadCharacterCreatePublicSourceRequest>();
    var targetResponse = new AtomicReference<>(targetResponse());
    var targetReceived = new CopyOnWriteArrayList<ResolveCharacterCreatePublicTargetRequest>();
    var targetError = new AtomicReference<io.grpc.Status>();
    var identity = pki.identity(name);
    Server server =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(identity.privateKey(), identity.certificate()))
                    .trustManager(pki.caCertificate())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build())
            .addService(
                new CharacterCreatePublicSourceServiceGrpc
                    .CharacterCreatePublicSourceServiceImplBase() {
                  @Override
                  public void readCharacterCreatePublicSource(
                      ReadCharacterCreatePublicSourceRequest request,
                      StreamObserver<ReadCharacterCreatePublicSourceResponse> observer) {
                    received.add(request);
                    observer.onNext(response.get());
                    observer.onCompleted();
                  }

                  @Override
                  public void resolveCharacterCreatePublicTarget(
                      ResolveCharacterCreatePublicTargetRequest request,
                      StreamObserver<ResolveCharacterCreatePublicTargetResponse> observer) {
                    targetReceived.add(request);
                    var error = targetError.get();
                    if (error != null) {
                      observer.onError(error.asRuntimeException());
                      return;
                    }
                    observer.onNext(targetResponse.get());
                    observer.onCompleted();
                  }
                })
            .build()
            .start();
    return new Owner(server, response, received, targetResponse, targetReceived, targetError);
  }

  private record Owner(
      Server server,
      AtomicReference<ReadCharacterCreatePublicSourceResponse> response,
      List<ReadCharacterCreatePublicSourceRequest> received,
      AtomicReference<ResolveCharacterCreatePublicTargetResponse> targetResponse,
      List<ResolveCharacterCreatePublicTargetRequest> targetReceived,
      AtomicReference<io.grpc.Status> targetError)
      implements AutoCloseable {
    @Override
    public void close() throws InterruptedException {
      server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }
}
