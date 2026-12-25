package net.firedevops.firemud.gamedesign.service.impl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.Attributes;
import io.grpc.Context;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationGrpcCodec;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftOutcome;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.authoring.GrpcDevOperatorCustodyClient;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationRpcRequest;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationRpcResponse;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftOutcomeRpcResponse;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;

/** Adapter and bounded canonical codec checks with stipulated peer context, not socket proof. */
final class DevInitialDraftCreationGrpcServiceTest {
  private static final String ACCOUNT_PEER = "spiffe://firemud/ns/playable-dev/sa/account-service";
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private final DevInitialDraftCreationService owner = mock(DevInitialDraftCreationService.class);
  private final GrpcDevOperatorCustodyClient account = mock(GrpcDevOperatorCustodyClient.class);
  private final DevInitialDraftCreationGrpcService receiver =
      new DevInitialDraftCreationGrpcService(true, "playable-dev", owner, account::settle);

  @Test
  void initialDraftListenerRejectsNonPrivateBindingsBeforeOwnerConstruction() {
    for (String address :
        List.of("0.0.0.0:1234", "8.8.8.8:1234", "127.0.0.1:0", "localhost:1234")) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              DevInitialDraftCreationManualFactory.createUnregisteredServer(
                  true, "playable-dev", address, null, null, null, null, null, null, null, null));
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            DevInitialDraftCreationManualFactory.createUnregisteredServer(
                false,
                "playable-dev",
                "127.0.0.1:1234",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            DevInitialDraftCreationManualFactory.createUnregisteredServer(
                true, "dev", "127.0.0.1:1234", null, null, null, null, null, null, null, null));
  }

  @Test
  @SuppressWarnings("unchecked")
  void privateListenerRegistersSharedObservabilityWithoutRelaxingWorkloadGuard() throws Exception {
    var logging = mock(LoggingInterceptor.class);
    var metrics = mock(MetricsInterceptor.class);
    var tracing = mock(TracingInterceptor.class);
    List<ServerInterceptor> observers = List.of(tracing, logging, metrics);
    for (var observer : observers) {
      when(observer
              .<DevInitialDraftCreationRpcRequest, DevInitialDraftCreationRpcResponse>interceptCall(
                  any(), any(), any()))
          .thenAnswer(invocation ->
              invocation
                  .<ServerCallHandler<
                          DevInitialDraftCreationRpcRequest, DevInitialDraftCreationRpcResponse>>
                      getArgument(2)
                  .startCall(invocation.getArgument(0), invocation.getArgument(1)));
    }
    var unstarted = mock(Server.class);
    try (var factories =
        mockConstruction(
            BoundedGrpcServerFactory.class,
            (factory, context) -> when(factory.createServer()).thenReturn(unstarted))) {
      assertEquals(
          unstarted,
          DevInitialDraftCreationManualFactory.createUnregisteredServer(
              true,
              "playable-dev",
              "127.0.0.1:1234",
              mock(KeyManagerFactory.class),
              mock(TrustManagerFactory.class),
              logging,
              metrics,
              tracing,
              mock(DSLContext.class),
              mock(PlatformTransactionManager.class),
              mock(ManagedChannel.class)));
      assertEquals(1, factories.constructed().size());
      var registered = ArgumentCaptor.forClass(ServerServiceDefinition.class);
      verify(factories.constructed().getFirst()).addService(registered.capture());
      var descriptor = DevInitialDraftCreationServiceGrpc.getCreateInitialDraftMethod();
      var method =
          (io.grpc.ServerMethodDefinition<
                  DevInitialDraftCreationRpcRequest, DevInitialDraftCreationRpcResponse>)
              registered.getValue().getMethod(descriptor.getFullMethodName());
      ServerCall<DevInitialDraftCreationRpcRequest, DevInitialDraftCreationRpcResponse> call =
          mock(ServerCall.class);
      when(call.getMethodDescriptor()).thenReturn(descriptor);
      // Stipulated transport state only: this test never binds a socket or performs TLS.
      var ssl = mock(SSLSession.class);
      var leaf = mock(X509Certificate.class);
      when(leaf.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6, ACCOUNT_PEER)));
      when(ssl.getPeerCertificates()).thenReturn(new Certificate[] {leaf});
      when(call.getAttributes())
          .thenReturn(Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_SSL_SESSION, ssl).build());

      var denied = new Metadata();
      denied.put(
          Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "not-a-credential");
      method.getServerCallHandler().startCall(call, denied);
      verify(call)
          .close(org.mockito.ArgumentMatchers.eq(Status.PERMISSION_DENIED), any(Metadata.class));
      verifyNoInteractions(logging, metrics, tracing);

      var admitted = new Metadata();
      var listener = method.getServerCallHandler().startCall(call, admitted);
      for (var observer : observers) {
        verify(observer)
            .interceptCall(
                org.mockito.ArgumentMatchers.eq(call),
                org.mockito.ArgumentMatchers.eq(admitted),
                any());
      }
      listener.onMessage(DevInitialDraftCreationRpcRequest.getDefaultInstance());
      listener.onHalfClose();
      verify(call)
          .close(
              org.mockito.ArgumentMatchers.argThat(
                  status -> status.getCode() == Status.Code.INVALID_ARGUMENT),
              any(Metadata.class));
      verifyNoInteractions(unstarted);
    }
  }

  @Test
  void refusesDisabledWrongNamespaceAndWrongPeerBeforeOwnerOrParse() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new DevInitialDraftCreationGrpcService(false, "playable-dev", owner, account::settle));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DevInitialDraftCreationGrpcService(true, "dev", owner, account::settle));
    var malformed = DevInitialDraftCreationRpcRequest.getDefaultInstance();
    var absent = new Collector();
    receiver.createInitialDraft(malformed, absent);
    assertEquals(Status.Code.PERMISSION_DENIED, absent.status);
    for (var peer :
        List.of(
            "spiffe://firemud/ns/playable-dev/sa/entity-management-service",
            "spiffe://firemud/ns/other/sa/account-service")) {
      var refused = new Collector();
      asPeer(peer, () -> receiver.readInitialDraftReceipt(malformed, refused));
      assertEquals(Status.Code.PERMISSION_DENIED, refused.status);
    }
    var mixed = new Collector();
    SessionContext.setContext("authenticated-user", List.of(), Map.of());
    try {
      asPeer(ACCOUNT_PEER, () -> receiver.createInitialDraft(malformed, mixed));
      assertEquals(Status.Code.PERMISSION_DENIED, mixed.status);
    } finally {
      SessionContext.clear();
    }
    var internal = new Collector();
    SessionContext.setContext(null, List.of(), Map.of(), true, "account-service", "instance");
    try {
      asPeer(ACCOUNT_PEER, () -> receiver.readInitialDraftReceipt(malformed, internal));
      assertEquals(Status.Code.PERMISSION_DENIED, internal.status);
    } finally {
      SessionContext.clear();
    }
    var invalid = new Collector();
    asPeer(ACCOUNT_PEER, () -> receiver.createInitialDraft(malformed, invalid));
    assertEquals(Status.Code.INVALID_ARGUMENT, invalid.status);
    verifyNoInteractions(owner, account);
  }

  @Test
  void exactSourceBoundReceiptRoundTripReadAndMutationRemainSeparate() {
    var original = original();
    var grant =
        new DevOperatorGrant(
            original.action(), UUID.randomUUID(), DIGEST, System.currentTimeMillis() + 60_000L);
    var expected = receipt(original, grant.digest());
    var callId = UUID.randomUUID();
    var request = DevInitialDraftCreationGrpcCodec.request(callId, original);
    var absent = new Collector();
    when(owner.readCommitted(original)).thenReturn(Optional.empty());
    asPeer(ACCOUNT_PEER, () -> receiver.readInitialDraftReceipt(request, absent));
    assertEquals(Status.Code.NOT_FOUND, absent.status);
    verify(owner).readCommitted(original);
    verifyNoInteractions(account);
    when(owner.create(original)).thenReturn(expected);
    when(account.settle(original.action()))
        .thenReturn(
            new DevOperatorCustody(grant, DevOperatorCustody.Outcome.COMMITTED, expected.digest()));
    var committed = new Collector();
    asPeer(ACCOUNT_PEER, () -> receiver.createInitialDraft(request, committed));
    committed.assertCompletedSuccessfully();
    verify(owner).create(original);
    var created =
        DevInitialDraftCreationGrpcCodec.verifyResponse(callId, original, committed.value);
    assertEquals(expected, created);
    assertEquals(expected.source(), created.source());
    assertEquals(original.registrationRequestId(), created.source().registrationRequestId());
    assertEquals(expected.worldIntakeRequestId(), created.worldIntakeRequestId());
    assertEquals(expected.digest(), created.digest());
    assertArrayEquals(
        expected.canonicalBytes(), committed.value.getCanonicalReceipt().toByteArray());
    when(owner.readCommitted(original)).thenReturn(Optional.of(expected));
    var history = new Collector();
    asPeer(ACCOUNT_PEER, () -> receiver.readInitialDraftReceipt(request, history));
    history.assertCompletedSuccessfully();
    var historical =
        DevInitialDraftCreationGrpcCodec.verifyResponse(callId, original, history.value);
    assertEquals(expected, historical);
    assertEquals(created.source(), historical.source());
    assertEquals(created.worldIntakeRequestId(), historical.worldIntakeRequestId());
    assertArrayEquals(
        committed.value.getCanonicalReceipt().toByteArray(),
        history.value.getCanonicalReceipt().toByteArray());
    verify(owner, times(2)).readCommitted(original);
    verify(account).settle(original.action());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            DevInitialDraftCreationGrpcCodec.verifyResponse(
                UUID.randomUUID(), original, history.value));
    assertThrows(
        IllegalArgumentException.class,
        () -> DevInitialDraftCreationGrpcCodec.verifyResponse(callId, original(), history.value));
  }

  @Test
  void committedCreationResponseRequiresExactAccountSettlementEvenOnRetry() {
    var original = original();
    var grant =
        new DevOperatorGrant(
            original.action(), UUID.randomUUID(), DIGEST, System.currentTimeMillis() + 60_000L);
    var changedGrant =
        new DevOperatorGrant(
            original.action(), UUID.randomUUID(), DIGEST, grant.validBeforeEpochMillis());
    var actual = receipt(original, grant.digest());
    var callId = UUID.randomUUID();
    var request = DevInitialDraftCreationGrpcCodec.request(callId, original);
    when(owner.create(original)).thenReturn(actual);
    when(account.settle(original.action()))
        .thenReturn(
            new DevOperatorCustody(grant, DevOperatorCustody.Outcome.HELD, null),
            new DevOperatorCustody(
                changedGrant, DevOperatorCustody.Outcome.COMMITTED, actual.digest()),
            new DevOperatorCustody(grant, DevOperatorCustody.Outcome.COMMITTED, DIGEST),
            new DevOperatorCustody(grant, DevOperatorCustody.Outcome.COMMITTED, actual.digest()));
    for (int attempt = 0; attempt < 3; attempt++) {
      var refused = new Collector();
      asPeer(ACCOUNT_PEER, () -> receiver.createInitialDraft(request, refused));
      assertEquals(Status.Code.FAILED_PRECONDITION, refused.status);
      assertEquals(null, refused.value);
    }
    var recovered = new Collector();
    asPeer(ACCOUNT_PEER, () -> receiver.createInitialDraft(request, recovered));
    recovered.assertCompletedSuccessfully();
    var committed =
        DevInitialDraftCreationGrpcCodec.verifyResponse(callId, original, recovered.value);
    assertEquals(actual, committed);
    assertEquals(actual.source(), committed.source());
    assertEquals(actual.worldIntakeRequestId(), committed.worldIntakeRequestId());
    assertEquals(actual.digest(), committed.digest());
    verify(owner, times(4)).create(original);
    verify(account, times(4)).settle(original.action());
  }

  @Test
  @SuppressWarnings("unchecked")
  void refusalIsReturnedOnlyAfterAccountSettledTheSameRefusal() {
    var original = original();
    var grant = new DevOperatorGrant(original.action(), UUID.randomUUID(), DIGEST, 12_345L);
    var refusal = new DevInitialDraftOutcome.Refused(original, grant.digest(), 12_345L);
    var request = DevInitialDraftCreationGrpcCodec.request(UUID.randomUUID(), original);
    when(owner.resolveExpired(original)).thenReturn(refusal);
    when(account.settle(original.action()))
        .thenReturn(
            new DevOperatorCustody(grant, DevOperatorCustody.Outcome.COMMITTED, refusal.digest()),
            new DevOperatorCustody(grant, DevOperatorCustody.Outcome.NOT_APPLIED, DIGEST),
            new DevOperatorCustody(
                grant, DevOperatorCustody.Outcome.NOT_APPLIED, refusal.digest()));
    for (int attempt = 0; attempt < 2; attempt++) {
      StreamObserver<DevInitialDraftOutcomeRpcResponse> refused = mock(StreamObserver.class);
      asPeer(ACCOUNT_PEER, () -> receiver.resolveExpiredInitialDraft(request, refused));
      verify(refused).onError(org.mockito.ArgumentMatchers.any());
      org.mockito.Mockito.verifyNoMoreInteractions(refused);
    }
    StreamObserver<DevInitialDraftOutcomeRpcResponse> settled = mock(StreamObserver.class);
    asPeer(ACCOUNT_PEER, () -> receiver.resolveExpiredInitialDraft(request, settled));
    verify(settled)
        .onNext(
            DevInitialDraftCreationGrpcCodec.outcomeResponse(
                DevInitialDraftCreationGrpcCodec.fromRequest(request), refusal));
    verify(settled).onCompleted();
  }

  @Test
  @SuppressWarnings("unchecked")
  void preparseGuardRejectsAuthorizationHeaderEvenForExactAccountPeer() {
    ServerCall<DevInitialDraftCreationRpcRequest, DevInitialDraftCreationRpcResponse> call =
        mock(ServerCall.class);
    ServerCallHandler<DevInitialDraftCreationRpcRequest, DevInitialDraftCreationRpcResponse> next =
        mock(ServerCallHandler.class);
    when(call.getMethodDescriptor())
        .thenReturn(DevInitialDraftCreationServiceGrpc.getCreateInitialDraftMethod());
    var headers = new Metadata();
    headers.put(
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "not-a-credential");
    asPeer(
        ACCOUNT_PEER,
        () ->
            new DevInitialDraftCreationGrpcService.WorkloadGuard()
                .interceptCall(call, headers, next));
    verify(call)
        .close(
            org.mockito.ArgumentMatchers.eq(Status.PERMISSION_DENIED),
            org.mockito.ArgumentMatchers.any(Metadata.class));
    verifyNoInteractions(next, owner, account);
  }

  @Test
  void canonicalCodecRejectsTrailingOversizedAndDifferentOriginalPayloads() {
    var original = original();
    var callId = UUID.randomUUID();
    byte[] bytes = original.canonicalBytes();
    assertEquals(original, DevInitialDraftCreationGrpcCodec.decodeRequest(bytes));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            DevInitialDraftCreationGrpcCodec.decodeRequest(Arrays.copyOf(bytes, bytes.length + 1)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            DevInitialDraftCreationGrpcCodec.decodeReceipt(
                new byte[DevInitialDraftCreationGrpcCodec.MAX_RECEIPT_BYTES + 1]));
    var invalid =
        DevInitialDraftCreationGrpcCodec.request(callId, original).toBuilder()
            .setCanonicalRequest(
                ByteString.copyFrom(
                    new byte[DevInitialDraftCreationGrpcCodec.MAX_REQUEST_BYTES + 1]))
            .build();
    assertThrows(
        IllegalArgumentException.class,
        () -> DevInitialDraftCreationGrpcCodec.fromRequest(invalid));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new DevInitialDraftCreationRequest(
                original.operatorOperationId(),
                original.targetOperationId(),
                original.tenantOriginal(),
                original.tenantReceipt(),
                original.accountTenantCreationReceiptDigest(),
                "  ",
                original.registrationRequestId(),
                original.tenantSlug(),
                original.worldSlug(),
                original.worldDisplayName()));
  }

  private static DevInitialDraftCreationRequest original() {
    UUID id = UUID.randomUUID(), accountOperation = UUID.randomUUID(), actor = UUID.randomUUID();
    UUID operation = UUID.randomUUID(), tenantId = UUID.randomUUID();
    var tenant =
        new FreshTenantCreationEvidence(
            1,
            "playable-dev",
            id,
            operation,
            DIGEST,
            tenantId,
            1L,
            "dev-tenant",
            "NEW_GAME_ROW",
            GameTenantCreationDigest.evidenceDigest(
                "playable-dev", id, operation, DIGEST, tenantId, 1L, "dev-tenant", "NEW_GAME_ROW"));
    return new DevInitialDraftCreationRequest(
        UUID.randomUUID(),
        UUID.randomUUID(),
        new Binding("playable-dev", id, accountOperation, actor, DIGEST, DIGEST),
        tenant,
        DIGEST,
        "Initial Draft",
        UUID.randomUUID(),
        "dev-tenant",
        "two-room",
        "Two Room");
  }

  private static DevInitialDraftCreationReceipt receipt(
      DevInitialDraftCreationRequest original, String grantDigest) {
    var tenant = original.tenantReceipt();
    var target =
        new TargetProof(
            tenant.canonicalTenantId(),
            UUID.randomUUID(),
            2L,
            tenant.sourceGameTenantKey(),
            tenant.sourceGameRowId(),
            tenant.sourceGameTenantKey(),
            tenant.provenanceKind());
    UUID genesis = UUID.randomUUID();
    // Controlled owner evidence uses the same canonical tuple/digests as the real source
    // registration and retained delivery claim. The adapter is not a database or socket proof.
    UUID sourceOperation = UUID.randomUUID();
    String requestDigest =
        AuthoredWorldSourceDigest.requestDigest(
            tenant.targetNamespace(),
            original.registrationRequestId(),
            tenant.canonicalTenantId(),
            original.tenantSlug(),
            original.worldSlug(),
            original.worldDisplayName());
    var source =
        new AuthoredWorldSourceEvidence(
            1,
            tenant.targetNamespace(),
            original.registrationRequestId(),
            sourceOperation,
            requestDigest,
            tenant.canonicalTenantId(),
            original.tenantSlug(),
            original.worldSlug(),
            original.worldDisplayName(),
            tenant.sourceGameRowId(),
            tenant.sourceGameTenantKey(),
            tenant.provenanceKind(),
            AuthoredWorldSourceDigest.evidenceDigest(
                tenant.targetNamespace(),
                original.registrationRequestId(),
                sourceOperation,
                requestDigest,
                tenant.canonicalTenantId(),
                original.tenantSlug(),
                original.worldSlug(),
                original.worldDisplayName(),
                tenant.sourceGameRowId(),
                tenant.sourceGameTenantKey(),
                tenant.provenanceKind()));
    return new DevInitialDraftCreationReceipt(
        original, target, genesis, DIGEST, grantDigest, source, UUID.randomUUID());
  }

  private static void asPeer(String uri, Runnable call) {
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, GrpcPeerIdentity.parseUri(uri).orElseThrow())
        .run(call);
  }

  private static final class Collector
      implements StreamObserver<DevInitialDraftCreationRpcResponse> {
    private DevInitialDraftCreationRpcResponse value;
    private Status.Code status;
    private int completions;

    @Override
    public void onNext(DevInitialDraftCreationRpcResponse response) {
      value = response;
    }

    @Override
    public void onError(Throwable error) {
      status = Status.fromThrowable(error).getCode();
    }

    @Override
    public void onCompleted() {
      completions++;
    }

    private void assertCompletedSuccessfully() {
      assertEquals(1, completions);
      assertNull(status);
    }
  }
}
