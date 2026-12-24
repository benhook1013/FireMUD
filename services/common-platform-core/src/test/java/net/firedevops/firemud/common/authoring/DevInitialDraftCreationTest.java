package net.firedevops.firemud.common.authoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.ManagedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftOutcomeRpcResponse;
import net.firedevops.firemud.worldmanagement.v1.VerifyMountedAuthoringTargetResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldMountedAuthoringTargetServiceGrpc.WorldMountedAuthoringTargetServiceBlockingStub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DevInitialDraftCreationTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);

  @Test
  void exactSourceBoundRequestAndReceiptRoundTripAndNoOtherVersionDecodes() {
    var receipt = validReceipt();
    var request = receipt.request();
    var original = request.tenantOriginal();
    var birth = request.tenantReceipt();
    UUID operator = request.operatorOperationId();
    UUID target = request.targetOperationId();
    UUID registration = request.registrationRequestId();
    var version = receipt.target();
    var genesis = receipt.genesisReceiptId();
    var source = receipt.source();
    var intake = receipt.worldIntakeRequestId();
    var changed =
        new DevInitialDraftCreationRequest(
            operator,
            target,
            original,
            birth,
            DIGEST,
            "Draft",
            registration,
            "tenant",
            "two-room",
            "Different Name");
    assertThatThrownBy(() ->
            new DevInitialDraftCreationRequest(
                operator,
                target,
                original,
                birth,
                DIGEST,
                "Draft",
                registration,
                "tenant",
                "w".repeat(65),
                "Two Room"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(request.digest()).isNotEqualTo(changed.digest());
    assertThat(DevInitialDraftCreationGrpcCodec.decodeRequest(request.canonicalBytes()))
        .isEqualTo(request);
    assertThat(DevOperatorCustodyGrpcCodec.decodeAction(request.action().canonicalBytes()))
        .isEqualTo(request.action());
    assertThat(DevInitialDraftCreationGrpcCodec.decodeReceipt(receipt.canonicalBytes()))
        .isEqualTo(receipt);
    // Only one format exists, so bytes that name another version are refused.
    assertThatThrownBy(() ->
            DevInitialDraftCreationGrpcCodec.decodeRequest(
                renamed(request.canonicalBytes(), "creation-request/v2", "creation-request/v1")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            DevInitialDraftCreationGrpcCodec.decodeReceipt(
                renamed(receipt.canonicalBytes(), "creation-receipt/v2", "creation-receipt/v1")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            DevOperatorCustodyGrpcCodec.decodeAction(
                renamed(request.action().canonicalBytes(), "-action/v2", "-action/v1")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            new DevInitialDraftCreationRequest(
                operator, target, original, birth, DIGEST, "Draft", null, null, null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            new DevInitialDraftCreationReceipt(
                changed, version, genesis, DIGEST, DIGEST, source, intake))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void initialDraftSourceKeyMustFitTheDownstreamTargetProofByteBound() {
    for (String key : new String[] {"界".repeat(12), "é".repeat(18)}) {
      var request = initialDraftForSourceKey(key);
      assertThat(GameTenantCreationDigest.utf8ByteLength(key)).isEqualTo(36);
      assertThat(DevInitialDraftCreationGrpcCodec.decodeRequest(request.canonicalBytes()))
          .isEqualTo(request);
      var target =
          new TargetProof(
              request.tenantReceipt().canonicalTenantId(),
              UUID.randomUUID(),
              2L,
              key,
              request.tenantReceipt().sourceGameRowId(),
              key,
              "NEW_GAME_ROW");
      assertThat(target.sourceGameTenantKey()).isEqualTo(key);
    }
    for (String key : new String[] {"界".repeat(13), "é".repeat(19), " padded ", "key\0with-nul"}) {
      // The generic tenant owner accepts these candidates, but the initial-Draft
      // workflow must reject them before Account can claim immutable custody.
      GameTenantCreationDigest.validateCandidateInputs(key, "Dev Tenant", null);
      assertThatThrownBy(() -> initialDraftForSourceKey(key))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  private static DevInitialDraftCreationRequest initialDraftForSourceKey(String key) {
    UUID tenant = UUID.randomUUID(), request = UUID.randomUUID(), op = UUID.randomUUID();
    String digest =
        GameTenantCreationDigest.requestDigest("playable-dev", request, key, "Dev Tenant", null);
    var original =
        new Binding("playable-dev", request, UUID.randomUUID(), UUID.randomUUID(), digest, DIGEST);
    var birth =
        new FreshTenantCreationEvidence(
            1,
            "playable-dev",
            request,
            op,
            digest,
            tenant,
            1L,
            key,
            "NEW_GAME_ROW",
            GameTenantCreationDigest.evidenceDigest(
                "playable-dev", request, op, digest, tenant, 1L, key, "NEW_GAME_ROW"));
    return new DevInitialDraftCreationRequest(
        UUID.randomUUID(),
        UUID.randomUUID(),
        original,
        birth,
        DIGEST,
        "Draft",
        UUID.randomUUID(),
        "tenant",
        "two-room",
        "Two Room");
  }

  @Test
  void outcomeCarriesExactlyOneResultOfTheOriginalRequest() {
    var receipt = validReceipt();
    var original = receipt.request();
    UUID id = UUID.randomUUID();
    var rpc = new DevInitialDraftCreationGrpcCodec.RpcRequest(id, original);
    var created = new DevInitialDraftOutcome.Created(receipt);
    var refused = new DevInitialDraftOutcome.Refused(original, DIGEST, 12_345L);
    var createdWire = DevInitialDraftCreationGrpcCodec.outcomeResponse(rpc, created);
    var refusedWire = DevInitialDraftCreationGrpcCodec.outcomeResponse(rpc, refused);
    assertThat(DevInitialDraftCreationGrpcCodec.verifyOutcome(id, original, createdWire))
        .isEqualTo(created);
    assertThat(DevInitialDraftCreationGrpcCodec.verifyOutcome(id, original, refusedWire))
        .isEqualTo(refused);
    assertThat(created.outcome()).isEqualTo(DevOperatorCustody.Outcome.COMMITTED);
    assertThat(refused.outcome()).isEqualTo(DevOperatorCustody.Outcome.NOT_APPLIED);
    for (var invalid :
        new DevInitialDraftOutcomeRpcResponse[] {
          refusedWire.toBuilder().clearCanonicalRefusal().build(),
          refusedWire.toBuilder().setCanonicalReceipt(createdWire.getCanonicalReceipt()).build(),
          refusedWire.toBuilder().setRpcRequestId(UUID.randomUUID().toString()).build()
        }) {
      assertThatThrownBy(
              () -> DevInitialDraftCreationGrpcCodec.verifyOutcome(id, original, invalid))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() ->
            DevInitialDraftCreationGrpcCodec.verifyOutcome(
                id, validReceipt().request(), refusedWire))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void mountedTargetVerificationRetainsChannelUntilRpcCompletesAcrossReload(@TempDir Path directory)
      throws Exception {
    var tls = new CommonGrpcClientProperties();
    tls.setCertChain(Files.writeString(directory.resolve("client.crt"), "fixture").toString());
    tls.setPrivateKey(Files.writeString(directory.resolve("client.key"), "fixture").toString());
    tls.setCaCert(Files.writeString(directory.resolve("ca.crt"), "fixture").toString());
    var factory = mock(GrpcChannelFactory.class);
    var original = mock(ManagedChannel.class);
    var replacement = mock(ManagedChannel.class);
    when(factory.buildChannel(anyString(), anyInt(), any(), anyBoolean()))
        .thenReturn(original, replacement);
    var receipt = validReceipt();
    var request = DevInitialDraftSourceDeliveryGrpcCodec.mountedRequest(receipt);
    var stub = mock(WorldMountedAuthoringTargetServiceBlockingStub.class);
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS)).thenReturn(stub);
    when(stub.verifyMountedAuthoringTarget(request))
        .thenAnswer(invocation -> {
          entered.countDown();
          assertThat(resume.await(5L, TimeUnit.SECONDS)).isTrue();
          return VerifyMountedAuthoringTargetResponse.newBuilder().setRequest(request).build();
        });

    try (var client =
            new WorldMountedAuthoringTargetClient(new ServiceEndpointsProperties(), tls, factory);
        var executor = Executors.newSingleThreadExecutor()) {
      client.init();
      var stubField = AbstractReloadingBlockingGrpcClient.class.getDeclaredField("stub");
      stubField.setAccessible(true);
      stubField.set(client, stub);
      var reload = AbstractReloadingBlockingGrpcClient.class.getDeclaredMethod("reloadChannel");
      reload.setAccessible(true);
      var pending = executor.submit(() -> client.verify(receipt));
      try {
        assertThat(entered.await(5L, TimeUnit.SECONDS)).isTrue();
        reload.invoke(client);
        verify(original, never()).shutdown();
        verify(replacement, never()).shutdown();
      } finally {
        resume.countDown();
      }
      pending.get(5L, TimeUnit.SECONDS);
      verify(original).shutdown();
      verify(replacement, never()).shutdown();
      verify(stub).verifyMountedAuthoringTarget(request);
    }
  }

  private static byte[] renamed(byte[] canonical, String from, String to) {
    String text = new String(canonical, StandardCharsets.ISO_8859_1);
    assertThat(text).contains(from);
    return text.replaceFirst(from, to).getBytes(StandardCharsets.ISO_8859_1);
  }

  private static DevInitialDraftCreationReceipt validReceipt() {
    UUID tenant = UUID.randomUUID(), request = UUID.randomUUID(), op = UUID.randomUUID();
    var original =
        new Binding("playable-dev", request, UUID.randomUUID(), UUID.randomUUID(), DIGEST, DIGEST);
    var birth =
        new FreshTenantCreationEvidence(
            1,
            "playable-dev",
            request,
            op,
            DIGEST,
            tenant,
            1L,
            "dev-tenant",
            "NEW_GAME_ROW",
            GameTenantCreationDigest.evidenceDigest(
                "playable-dev", request, op, DIGEST, tenant, 1L, "dev-tenant", "NEW_GAME_ROW"));
    UUID operator = UUID.randomUUID(), target = UUID.randomUUID(), registration = UUID.randomUUID();
    var draft =
        new DevInitialDraftCreationRequest(
            operator,
            target,
            original,
            birth,
            DIGEST,
            "Draft",
            registration,
            "tenant",
            "two-room",
            "Two Room");
    var version =
        new TargetProof(
            tenant, UUID.randomUUID(), 2L, "dev-tenant", 1L, "dev-tenant", "NEW_GAME_ROW");
    UUID sourceOp = UUID.randomUUID(), intake = UUID.randomUUID(), genesis = UUID.randomUUID();
    String sourceRequest =
        AuthoredWorldSourceDigest.requestDigest(
            "playable-dev", registration, tenant, "tenant", "two-room", "Two Room");
    var source =
        new AuthoredWorldSourceEvidence(
            1,
            "playable-dev",
            registration,
            sourceOp,
            sourceRequest,
            tenant,
            "tenant",
            "two-room",
            "Two Room",
            1L,
            "dev-tenant",
            "NEW_GAME_ROW",
            AuthoredWorldSourceDigest.evidenceDigest(
                "playable-dev",
                registration,
                sourceOp,
                sourceRequest,
                tenant,
                "tenant",
                "two-room",
                "Two Room",
                1L,
                "dev-tenant",
                "NEW_GAME_ROW"));
    return new DevInitialDraftCreationReceipt(
        draft, version, genesis, DIGEST, DIGEST, source, intake);
  }
}
