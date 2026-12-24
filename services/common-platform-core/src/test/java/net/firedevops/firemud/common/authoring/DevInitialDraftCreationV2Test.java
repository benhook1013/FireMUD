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
import net.firedevops.firemud.worldmanagement.v1.VerifyMountedAuthoringTargetResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldMountedAuthoringTargetServiceGrpc.WorldMountedAuthoringTargetServiceBlockingStub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DevInitialDraftCreationV2Test {
  private static final String DIGEST = "sha256:" + "a".repeat(64);

  @Test
  void exactV2SourceAndHistoricalV1RoundTripWithoutAdoption() {
    var receipt = validV2Receipt();
    var v2 = receipt.request();
    var original = v2.tenantOriginal();
    var birth = v2.tenantReceipt();
    UUID operator = v2.operatorOperationId();
    UUID target = v2.targetOperationId();
    UUID registration = v2.registrationRequestId();
    var version = receipt.target();
    var genesis = receipt.genesisReceiptId();
    var source = receipt.source();
    var intake = receipt.worldIntakeRequestId();
    var v1 = new DevInitialDraftCreationRequest(operator, target, original, birth, DIGEST, "Draft");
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
    assertThat(v1.schemaVersion()).isEqualTo(1);
    assertThat(v2.schemaVersion()).isEqualTo(2);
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
    assertThat(v2.digest()).isNotEqualTo(v1.digest()).isNotEqualTo(changed.digest());
    assertThat(DevInitialDraftCreationGrpcCodec.decodeRequest(v1.canonicalBytes())).isEqualTo(v1);
    assertThat(DevInitialDraftCreationGrpcCodec.decodeRequest(v2.canonicalBytes())).isEqualTo(v2);
    assertThat(DevOperatorCustodyGrpcCodec.decodeAction(v1.action().canonicalBytes()))
        .isEqualTo(v1.action());
    assertThat(DevOperatorCustodyGrpcCodec.decodeAction(v2.action().canonicalBytes()))
        .isEqualTo(v2.action());
    assertThat(DevInitialDraftCreationGrpcCodec.decodeReceipt(receipt.canonicalBytes()))
        .isEqualTo(receipt);
    var old = new DevInitialDraftCreationReceipt(v1, version, genesis, DIGEST, DIGEST);
    assertThat(DevInitialDraftCreationGrpcCodec.decodeReceipt(old.canonicalBytes())).isEqualTo(old);
    assertThatThrownBy(() ->
            new DevInitialDraftCreationReceipt(
                v1, version, genesis, DIGEST, DIGEST, source, intake))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            new DevInitialDraftCreationReceipt(
                changed, version, genesis, DIGEST, DIGEST, source, intake))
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
    var receipt = validV2Receipt();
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

  private static DevInitialDraftCreationReceipt validV2Receipt() {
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
    var v2 =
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
    return new DevInitialDraftCreationReceipt(v2, version, genesis, DIGEST, DIGEST, source, intake);
  }
}
