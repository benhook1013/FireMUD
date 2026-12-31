package unit.net.firedevops.firemud.entitymanagement.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.world.CanonicalGameplayRunOwnedFixtureSourceEvidence;
import net.firedevops.firemud.common.world.PreseededActorAssignmentOwnerReadEvidence;
import net.firedevops.firemud.common.world.PreseededActorAssignmentOwnerReadGrpcCodec;
import net.firedevops.firemud.entitymanagement.client.GameSessionPreseededActorAssignmentOwnerReadClient;
import net.firedevops.firemud.gamesession.v1.CanonicalGameplayRosterOwnerReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.GetPreseededActorAssignmentOwnerReadRequest;
import net.firedevops.firemud.gamesession.v1.GetPreseededActorAssignmentOwnerReadResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

class GameSessionPreseededActorAssignmentOwnerReadClientTest {
  private static final String NAMESPACE = "gameplay";
  private static final UUID ASSIGNMENT = uuid("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
  private static final UUID ACCOUNT = uuid("11111111-1111-4111-8111-111111111111");
  private static final UUID TENANT = uuid("22222222-2222-4222-8222-222222222222");
  private static final UUID REALM = uuid("33333333-3333-4333-8333-333333333333");
  private static final UUID PLAYABLE_NAMESPACE = uuid("44444444-4444-4444-8444-444444444444");
  private static final UUID INSTANCE = uuid("55555555-5555-4555-8555-555555555555");
  private static final UUID VERSION = uuid("66666666-6666-4666-8666-666666666666");

  @Test
  void requiresStrictFileBackedMtlsAndValidWorkloadNamespace() {
    GrpcChannelFactory channelFactory = mock(GrpcChannelFactory.class);
    CommonGrpcClientProperties plaintext = mtlsProperties();
    plaintext.setPlaintext(true);

    assertThatThrownBy(() ->
            new GameSessionPreseededActorAssignmentOwnerReadClient(
                new ServiceEndpointsProperties(), plaintext, channelFactory, NAMESPACE))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("mTLS");
    assertThatThrownBy(() ->
            new GameSessionPreseededActorAssignmentOwnerReadClient(
                new ServiceEndpointsProperties(), null, channelFactory, NAMESPACE))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("TLS configuration is required");

    for (CommonGrpcClientProperties incomplete :
        List.of(
            incompleteMtlsProperties(null, "entity.key", "gs-ca.crt"),
            incompleteMtlsProperties("entity.crt", null, "gs-ca.crt"),
            incompleteMtlsProperties("entity.crt", "entity.key", null))) {
      assertThatThrownBy(() ->
              new GameSessionPreseededActorAssignmentOwnerReadClient(
                  new ServiceEndpointsProperties(), incomplete, channelFactory, NAMESPACE))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("certificate, key, and CA");
    }

    for (CommonGrpcClientProperties classpath :
        List.of(
            incompleteMtlsProperties("classpath:entity.crt", "entity.key", "gs-ca.crt"),
            incompleteMtlsProperties("entity.crt", "classpath:entity.key", "gs-ca.crt"),
            incompleteMtlsProperties("entity.crt", "entity.key", "classpath:gs-ca.crt"))) {
      assertThatThrownBy(() ->
              new GameSessionPreseededActorAssignmentOwnerReadClient(
                  new ServiceEndpointsProperties(), classpath, channelFactory, NAMESPACE))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("file-backed");
    }

    assertThatThrownBy(() ->
            new GameSessionPreseededActorAssignmentOwnerReadClient(
                new ServiceEndpointsProperties(), mtlsProperties(), channelFactory, "bad.ns"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("one DNS label");
    verifyNoInteractions(channelFactory);
  }

  @Test
  void rejectsCrossNamespaceSelectorsBeforeStubInitialization() {
    GrpcChannelFactory channelFactory = mock(GrpcChannelFactory.class);
    var client =
        new GameSessionPreseededActorAssignmentOwnerReadClient(
            new ServiceEndpointsProperties(), mtlsProperties(), channelFactory, NAMESPACE);

    assertThatThrownBy(() -> client.getPreseededActorAssignmentOwnerRead(request("other")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("does not match Entity Management");
    assertThatThrownBy(() -> client.getPreseededActorAssignmentOwnerRead(request(NAMESPACE)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not initialized");
    verifyNoInteractions(channelFactory);
  }

  @Test
  void forwardsExactSelectorAndReturnsCodecValidatedEvidence() throws Exception {
    var request = request(NAMESPACE);
    var response =
        GetPreseededActorAssignmentOwnerReadResponse.newBuilder()
            .setRequest(PreseededActorAssignmentOwnerReadGrpcCodec.toRequest(request))
            .setGameSessionOwnerProof(ByteString.copyFrom(new byte[] {1}))
            .setPublishedPolicySetEvidence(ByteString.copyFrom(new byte[] {2}))
            .setAdmissionPointerSnapshotDigest("a".repeat(64))
            .build();
    var evidence = mock(PreseededActorAssignmentOwnerReadEvidence.class);
    var stub = mockStub();
    when(stub.getPreseededActorAssignmentOwnerRead(any())).thenReturn(response);

    try (MockedStatic<PreseededActorAssignmentOwnerReadGrpcCodec> codec =
        Mockito.mockStatic(PreseededActorAssignmentOwnerReadGrpcCodec.class)) {
      codec
          .when(() -> PreseededActorAssignmentOwnerReadGrpcCodec.toRequest(request))
          .thenCallRealMethod();
      codec
          .when(() -> PreseededActorAssignmentOwnerReadGrpcCodec.fromResponse(request, response))
          .thenReturn(evidence);

      assertThat(newClient(stub).getPreseededActorAssignmentOwnerRead(request)).isSameAs(evidence);

      ArgumentCaptor<GetPreseededActorAssignmentOwnerReadRequest> captor =
          ArgumentCaptor.forClass(GetPreseededActorAssignmentOwnerReadRequest.class);
      // The published policies grow with the world, past gRPC's own 4 MiB default.
      verify(stub)
          .withMaxInboundMessageSize(PreseededActorAssignmentOwnerReadGrpcCodec.MAX_RESPONSE_BYTES);
      verify(stub).withDeadlineAfter(5L, TimeUnit.SECONDS);
      verify(stub).getPreseededActorAssignmentOwnerRead(captor.capture());
      var wire = captor.getValue();
      assertThat(wire.getSchemaVersion()).isEqualTo(1);
      assertThat(wire.getAssignmentUuid()).isEqualTo(ASSIGNMENT.toString());
      assertThat(wire.getCanonicalAccountUuid()).isEqualTo(ACCOUNT.toString());
      assertThat(wire.getTargetNamespace()).isEqualTo(NAMESPACE);
      assertThat(wire.getCanonicalTenantUuid()).isEqualTo(TENANT.toString());
      assertThat(wire.getWorldSlug()).isEqualTo("earth");
      assertThat(wire.getRealmUuid()).isEqualTo(REALM.toString());
      assertThat(wire.getRealmSlug()).isEqualTo("main");
      assertThat(wire.getPlayableStateNamespaceUuid()).isEqualTo(PLAYABLE_NAMESPACE.toString());
      assertThat(wire.getPlayableStateScope()).isEqualTo("SHARED");
      assertThat(wire.getCanonicalGameInstanceUuid()).isEqualTo(INSTANCE.toString());
      assertThat(wire.getCanonicalVersionUuid()).isEqualTo(VERSION.toString());
      assertThat(wire.getExpectedCatalogRevision()).isEqualTo(71L);
      assertThat(wire.getExpectedPolicyDigest()).isEqualTo("a".repeat(64));
      assertThat(wire.getExpectedPublishedReleaseBundleRef()).isEqualTo("release:exact");
      assertThat(wire.getUnknownFields().asMap()).isEmpty();
      codec.verify(
          () -> PreseededActorAssignmentOwnerReadGrpcCodec.fromResponse(request, response));
    }
  }

  @Test
  void rejectsAbsentResponseAndWrapsCodecRejectedResponse() throws Exception {
    var request = request(NAMESPACE);
    var absentStub = mockStub();
    when(absentStub.getPreseededActorAssignmentOwnerRead(any())).thenReturn(null);
    assertThatThrownBy(() -> newClient(absentStub).getPreseededActorAssignmentOwnerRead(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("response is absent");

    var response =
        GetPreseededActorAssignmentOwnerReadResponse.newBuilder()
            .setRequest(PreseededActorAssignmentOwnerReadGrpcCodec.toRequest(request))
            .setGameSessionOwnerProof(ByteString.copyFrom(new byte[] {1}))
            .setPublishedPolicySetEvidence(ByteString.copyFrom(new byte[] {2}))
            .setAdmissionPointerSnapshotDigest("a".repeat(64))
            .build();
    var stub = mockStub();
    when(stub.getPreseededActorAssignmentOwnerRead(any())).thenReturn(response);
    var invalid = new IllegalArgumentException("changed selector or owner evidence");
    try (MockedStatic<PreseededActorAssignmentOwnerReadGrpcCodec> codec =
        Mockito.mockStatic(PreseededActorAssignmentOwnerReadGrpcCodec.class)) {
      codec
          .when(() -> PreseededActorAssignmentOwnerReadGrpcCodec.toRequest(request))
          .thenCallRealMethod();
      codec
          .when(() -> PreseededActorAssignmentOwnerReadGrpcCodec.fromResponse(request, response))
          .thenThrow(invalid);

      assertThatThrownBy(() -> newClient(stub).getPreseededActorAssignmentOwnerRead(request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("response is invalid")
          .hasCause(invalid);
    }
  }

  @Test
  void initIsIdempotentAndClosedClientRefusesCallsWithoutUsingTheStaleStub(@TempDir Path directory)
      throws Exception {
    GrpcChannelFactory channelFactory = mock(GrpcChannelFactory.class);
    ManagedChannel channel = mock(ManagedChannel.class);
    when(channelFactory.buildChannel(
            eq("game-session-service:6565"),
            eq(6565),
            any(CommonGrpcClientProperties.class),
            eq(true)))
        .thenReturn(channel);
    var client =
        new GameSessionPreseededActorAssignmentOwnerReadClient(
            new ServiceEndpointsProperties(), mtlsProperties(directory), channelFactory, NAMESPACE);

    client.init();
    client.init();
    var staleStub =
        mock(
            CanonicalGameplayRosterOwnerReadServiceGrpc
                .CanonicalGameplayRosterOwnerReadServiceBlockingStub.class);
    setStub(client, staleStub);
    client.close();

    assertThatThrownBy(() -> client.getPreseededActorAssignmentOwnerRead(request(NAMESPACE)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not initialized");
    verifyNoInteractions(staleStub);
    verify(channelFactory, times(1))
        .buildChannel(
            eq("game-session-service:6565"),
            eq(6565),
            any(CommonGrpcClientProperties.class),
            eq(true));
  }

  @Test
  void fixtureReadKeepsSelectedChannelUntilRpcCompletesAcrossReload(@TempDir Path directory)
      throws Exception {
    var request =
        new PreseededActorAssignmentOwnerReadEvidence.FixtureRequest(
            ASSIGNMENT,
            ACCOUNT,
            NAMESPACE,
            TENANT,
            "earth",
            REALM,
            "main",
            PLAYABLE_NAMESPACE,
            INSTANCE,
            VERSION,
            71L,
            ASSIGNMENT,
            "sha256:" + "a".repeat(64));
    var wire = PreseededActorAssignmentOwnerReadGrpcCodec.toFixtureRequest(request);
    var response =
        GetPreseededActorAssignmentOwnerReadResponse.newBuilder()
            .setRequest(wire)
            .setRunOwnedFixtureSourceEvidence(ByteString.copyFrom(new byte[] {1}))
            .build();
    var evidence = mock(CanonicalGameplayRunOwnedFixtureSourceEvidence.class);
    ManagedChannel original = mock(ManagedChannel.class);
    ManagedChannel replacement = mock(ManagedChannel.class);
    GrpcChannelFactory factory = mock(GrpcChannelFactory.class);
    when(factory.buildChannel(
            eq("game-session-service:6565"),
            eq(6565),
            any(CommonGrpcClientProperties.class),
            eq(true)))
        .thenReturn(original, replacement);

    try (var client =
            new GameSessionPreseededActorAssignmentOwnerReadClient(
                new ServiceEndpointsProperties(), mtlsProperties(directory), factory, NAMESPACE);
        MockedStatic<PreseededActorAssignmentOwnerReadGrpcCodec> codec =
            Mockito.mockStatic(PreseededActorAssignmentOwnerReadGrpcCodec.class)) {
      client.init(); // Publish an actual channel generation, not merely a reflected stub.
      var selected = mockStub();
      Method reload = AbstractReloadingBlockingGrpcClient.class.getDeclaredMethod("reloadChannel");
      reload.setAccessible(true);
      when(selected.withDeadlineAfter(5L, TimeUnit.SECONDS))
          .thenAnswer(invocation -> {
            // Deterministic interleaving: TLS replacement occurs after selecting the old stub but
            // before the blocking RPC starts. Previously reload shut down the old channel here.
            reload.invoke(client);
            verify(original, never()).shutdown();
            return selected;
          });
      int maximum = CanonicalGameplayRunOwnedFixtureSourceEvidence.MAX_CANONICAL_BYTES + 2048;
      when(selected.withMaxInboundMessageSize(maximum)).thenReturn(selected);
      when(selected.getPreseededActorAssignmentOwnerRead(wire))
          .thenAnswer(invocation -> {
            verify(original, never()).shutdown();
            return response;
          });
      setStub(client, selected);
      codec
          .when(() -> PreseededActorAssignmentOwnerReadGrpcCodec.toFixtureRequest(request))
          .thenReturn(wire);
      codec
          .when(() ->
              PreseededActorAssignmentOwnerReadGrpcCodec.fromFixtureResponse(request, response))
          .thenReturn(evidence);

      assertThat(client.getFixtureAssignmentOwnerRead(request)).isSameAs(evidence);
      verify(selected).withMaxInboundMessageSize(maximum);
      verify(selected).getPreseededActorAssignmentOwnerRead(wire);
      verify(original, times(1)).shutdown();
      verify(replacement, never()).shutdown();
      codec.verify(
          () -> PreseededActorAssignmentOwnerReadGrpcCodec.fromFixtureResponse(request, response));
    }
    verify(replacement, times(1)).shutdown();
  }

  private static PreseededActorAssignmentOwnerReadEvidence.Request request(String namespace) {
    return new PreseededActorAssignmentOwnerReadEvidence.Request(
        ASSIGNMENT,
        ACCOUNT,
        namespace,
        TENANT,
        "earth",
        REALM,
        "main",
        PLAYABLE_NAMESPACE,
        "SHARED",
        INSTANCE,
        VERSION,
        71L,
        "a".repeat(64),
        "release:exact");
  }

  private static CommonGrpcClientProperties mtlsProperties() {
    return incompleteMtlsProperties("entity-client.crt", "entity-client.key", "gs-ca.crt");
  }

  private static CommonGrpcClientProperties mtlsProperties(Path directory) throws Exception {
    return incompleteMtlsProperties(
        Files.createFile(directory.resolve("entity-client.crt")).toString(),
        Files.createFile(directory.resolve("entity-client.key")).toString(),
        Files.createFile(directory.resolve("gs-ca.crt")).toString());
  }

  private static CommonGrpcClientProperties incompleteMtlsProperties(
      String certificate, String privateKey, String caCertificate) {
    CommonGrpcClientProperties tls = new CommonGrpcClientProperties();
    tls.setCertChain(certificate);
    tls.setPrivateKey(privateKey);
    tls.setCaCert(caCertificate);
    return tls;
  }

  private static UUID uuid(String value) {
    return UUID.fromString(value);
  }

  private static GameSessionPreseededActorAssignmentOwnerReadClient newClient(
      CanonicalGameplayRosterOwnerReadServiceGrpc
              .CanonicalGameplayRosterOwnerReadServiceBlockingStub
          stub)
      throws Exception {
    var client =
        new GameSessionPreseededActorAssignmentOwnerReadClient(
            new ServiceEndpointsProperties(),
            mtlsProperties(),
            mock(GrpcChannelFactory.class),
            NAMESPACE);
    setStub(client, stub);
    Field initializedField =
        net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient.class
            .getDeclaredField("explicitlyInitialized");
    initializedField.setAccessible(true);
    initializedField.setBoolean(client, true);
    return client;
  }

  private static CanonicalGameplayRosterOwnerReadServiceGrpc
          .CanonicalGameplayRosterOwnerReadServiceBlockingStub
      mockStub() {
    var stub =
        mock(
            CanonicalGameplayRosterOwnerReadServiceGrpc
                .CanonicalGameplayRosterOwnerReadServiceBlockingStub.class);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    when(stub.withMaxInboundMessageSize(
            PreseededActorAssignmentOwnerReadGrpcCodec.MAX_RESPONSE_BYTES))
        .thenReturn(stub);
    return stub;
  }

  private static void setStub(
      GameSessionPreseededActorAssignmentOwnerReadClient client,
      CanonicalGameplayRosterOwnerReadServiceGrpc
              .CanonicalGameplayRosterOwnerReadServiceBlockingStub
          stub)
      throws Exception {
    Field field =
        net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient.class
            .getDeclaredField("stub");
    field.setAccessible(true);
    field.set(client, stub);
  }
}
