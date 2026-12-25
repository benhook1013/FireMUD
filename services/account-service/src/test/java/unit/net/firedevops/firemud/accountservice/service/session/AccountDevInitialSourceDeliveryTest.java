package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.Attributes;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import javax.net.ssl.SSLSession;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.account.v1.DevHumanAuthoringOperatorServiceGrpc;
import net.firedevops.firemud.account.v1.DevHumanDeliverInitialDraftSourceRequest;
import net.firedevops.firemud.account.v1.DevHumanInitialDraftRequest;
import net.firedevops.firemud.account.v1.DevHumanInitialDraftResponse;
import net.firedevops.firemud.account.v1.DevHumanPrimary;
import net.firedevops.firemud.accountservice.client.GameDesignOriginalTenantCreationOutcomeClient;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftOutcome;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityEvidence;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;

/** Controlled phase ordering only, not real authorization or retained World proof. */
class AccountDevInitialSourceDeliveryTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);

  @Test
  void heldOrAbsentCustodyCannotTouchGdsOrStartNewSourceGrant() {
    var f = new Fixture();
    when(f.operator.readLocalCustody(
            eq("creator"), any(), eq(f.initial.request().action()), any(), any()))
        .thenReturn(
            Optional.of(new DevOperatorCustody(f.grant, DevOperatorCustody.Outcome.HELD, null)))
        .thenReturn(Optional.empty());
    for (int i = 0; i < 2; i++) {
      assertThatThrownBy(() -> f.driver.deliverInitialDraftSource("creator", f.initial))
          .isInstanceOf(IllegalStateException.class);
    }
    verifyNoInteractions(f.drafts, f.delivery);
    f.noNewOwnerWrites();
  }

  @Test
  void changedSuppliedReceiptOrLostCurrentActorRefusesBeforeDelivery() {
    var f = new Fixture();
    f.settle();
    var changed =
        new DevInitialDraftCreationReceipt(
            f.initial.request(),
            f.initial.target(),
            UUID.randomUUID(),
            DIGEST,
            f.grant.digest(),
            f.initial.source(),
            f.initial.worldIntakeRequestId());
    assertThatThrownBy(() -> f.driver.deliverInitialDraftSource("creator", changed))
        .isInstanceOf(IllegalStateException.class);
    when(f.operator.readLocalCustody(
            eq("creator"), any(), eq(f.initial.request().action()), any(), any()))
        .thenReturn(Optional.of(f.settled))
        .thenReturn(Optional.empty());
    assertThatThrownBy(() -> f.driver.deliverInitialDraftSource("creator", f.initial))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.delivery);
    f.noNewOwnerWrites();
  }

  @Test
  void exactSettledReceiptIsRecheckedOnEveryRetryWithoutCreatingOrClaiming() {
    var f = new Fixture();
    f.settle();
    var exact = mock(WorldAuthoredVersionIdentityEvidence.Result.class);
    when(f.delivery.deliver(f.initial)).thenReturn(exact);
    assertThat(f.driver.deliverInitialDraftSource("creator", f.initial)).isSameAs(exact);
    assertThat(f.driver.deliverInitialDraftSource("creator", f.initial)).isSameAs(exact);
    verify(f.operator, times(4))
        .readLocalCustody(eq("creator"), any(), eq(f.initial.request().action()), any(), any());
    verify(f.drafts, times(2)).read(f.initial.request());
    verify(f.delivery, times(2)).deliver(f.initial);
    f.noNewOwnerWrites();
  }

  /** The fixture grant expired long ago, as after a request that never reached Game Design. */
  @Test
  void anExpiredHeldRequestIsDecidedByGameDesignAndNeverSentAsANewCreation() {
    var f = new Fixture();
    var request = f.initial.request();
    var held = new DevOperatorCustody(f.grant, DevOperatorCustody.Outcome.HELD, null);
    when(f.operator.readLocalCustody(eq("creator"), any(), eq(request.action()), any(), any()))
        .thenReturn(Optional.of(held))
        .thenReturn(Optional.of(held), Optional.of(f.settled));
    when(f.drafts.resolveExpired(request))
        .thenReturn(
            new DevInitialDraftOutcome.Refused(
                request, f.grant.digest(), f.grant.validBeforeEpochMillis()))
        .thenReturn(new DevInitialDraftOutcome.Created(f.initial));
    assertThatThrownBy(() -> f.driver.resumeInitialDraft("creator", request))
        .isInstanceOf(AccountDevAuthoringPhaseDriver.InitialDraftNotApplied.class);
    assertThat(f.driver.resumeInitialDraft("creator", request)).isEqualTo(f.initial);
    f.noNewOwnerWrites();
  }

  @Test
  void authenticatedDraftAndDeliveryDistinguishCredentialDenialFromUnknownOwnerFailure()
      throws Exception {
    var initial = new Fixture().initial;
    var runner = mock(AccountDevHumanAuthoringPhaseRunner.class);
    var service = new AccountDevHumanOperatorRpcRegistration.OperatorService(runner);
    var draft = draftWire(initial);
    var delivery =
        DevHumanDeliverInitialDraftSourceRequest.newBuilder()
            .addSchemaVersion(1)
            .addPrimary(primary())
            .addInitialDraftReceipt(ByteString.copyFrom(initial.canonicalBytes()))
            .build();
    for (var failure :
        List.of(
            new AuthenticationException(
                AuthenticationErrorCodes.INVALID_CREDENTIALS, "private owner detail"),
            new AuthenticationException(
                AuthenticationErrorCodes.ACCOUNT_LOCKED, "private owner detail"),
            new AuthenticationException(
                AuthenticationErrorCodes.UNAVAILABLE, "private owner detail"),
            new IllegalStateException("private owner detail"))) {
      doThrow(failure).when(runner).resumeInitialDraft(any(), eq(initial.request()));
      doThrow(failure).when(runner).deliverInitialDraftSource(any(), eq(initial));
      boolean denied =
          failure instanceof AuthenticationException auth
              && !AuthenticationErrorCodes.UNAVAILABLE.equals(auth.getCode());
      var expected = denied ? Status.Code.UNAUTHENTICATED : Status.Code.UNAVAILABLE;
      var draftOut =
          invoke(
              DevHumanAuthoringOperatorServiceGrpc.getCreateInitialDraftMethod(),
              out -> service.createInitialDraft(draft, out));
      assertError(
          draftOut,
          expected,
          denied
              ? "Developer authoring authentication failed"
              : "Exact developer authoring phase unavailable");
      var deliveryOut =
          invoke(
              DevHumanAuthoringOperatorServiceGrpc.getDeliverInitialDraftSourceMethod(),
              out -> service.deliverInitialDraftSource(delivery, out));
      assertError(
          deliveryOut,
          expected,
          denied
              ? "Developer authoring authentication failed"
              : "Exact initial Draft source delivery unavailable; retain original receipt and World target");
    }
  }

  @Test
  void authoritativeInitialDraftRefusalIsTypedAndMutuallyExclusiveWithReceipt() throws Exception {
    var initial = new Fixture().initial;
    var runner = mock(AccountDevHumanAuthoringPhaseRunner.class);
    var service = new AccountDevHumanOperatorRpcRegistration.OperatorService(runner);
    var draft = draftWire(initial);
    doThrow(new AccountDevAuthoringPhaseDriver.InitialDraftNotApplied())
        .when(runner)
        .resumeInitialDraft(any(), eq(initial.request()));
    var refused =
        invoke(
            DevHumanAuthoringOperatorServiceGrpc.getCreateInitialDraftMethod(),
            out -> service.createInitialDraft(draft, out));
    var refusal = ArgumentCaptor.forClass(DevHumanInitialDraftResponse.class);
    verify(refused).onNext(refusal.capture());
    verify(refused).onCompleted();
    verify(refused, never()).onError(any());
    assertThat(refusal.getValue().getSchemaVersionList()).containsExactly(1);
    assertThat(refusal.getValue().getInitialDraftReceiptList()).isEmpty();
    assertThat(refusal.getValue().getRefusalList())
        .containsExactly(DevHumanInitialDraftResponse.Refusal.NOT_APPLIED);

    doReturn(initial).when(runner).resumeInitialDraft(any(), eq(initial.request()));
    var completed =
        invoke(
            DevHumanAuthoringOperatorServiceGrpc.getCreateInitialDraftMethod(),
            out -> service.createInitialDraft(draft, out));
    var receipt = ArgumentCaptor.forClass(DevHumanInitialDraftResponse.class);
    verify(completed).onNext(receipt.capture());
    verify(completed).onCompleted();
    verify(completed, never()).onError(any());
    assertThat(receipt.getValue().getSchemaVersionList()).containsExactly(1);
    assertThat(receipt.getValue().getRefusalList()).isEmpty();
    assertThat(receipt.getValue().getInitialDraftReceiptList())
        .containsExactly(ByteString.copyFrom(initial.canonicalBytes()));
  }

  private static DevHumanPrimary primary() {
    return DevHumanPrimary.newBuilder()
        .addRequestId(UUID.randomUUID().toString())
        .addCallerContextId(UUID.randomUUID().toString())
        .addEmail("fixture@example.invalid")
        .addSecret("test-primary")
        .build();
  }

  private static DevHumanInitialDraftRequest draftWire(DevInitialDraftCreationReceipt initial) {
    return DevHumanInitialDraftRequest.newBuilder()
        .addSchemaVersion(1)
        .addPrimary(primary())
        .addInitialDraftRequest(ByteString.copyFrom(initial.request().canonicalBytes()))
        .build();
  }

  @SuppressWarnings("unchecked")
  private static <Q, R> StreamObserver<R> invoke(
      MethodDescriptor<Q, R> descriptor, Consumer<StreamObserver<R>> handler) throws Exception {
    var interceptor = new AccountDevOperatorInvocation(Set.of(descriptor.getFullMethodName()));
    var certificate = mock(X509Certificate.class);
    when(certificate.getSubjectAlternativeNames())
        .thenReturn(List.<List<?>>of(List.of(6, AccountDevOperatorInvocation.URI)));
    var session = mock(SSLSession.class);
    when(session.getPeerCertificates()).thenReturn(new X509Certificate[] {certificate});
    ServerCall<Q, R> call = mock(ServerCall.class);
    when(call.getMethodDescriptor()).thenReturn(descriptor);
    when(call.getAttributes())
        .thenReturn(
            Attributes.newBuilder()
                .set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session)
                .set(Grpc.TRANSPORT_ATTR_REMOTE_ADDR, new InetSocketAddress("127.0.0.1", 12345))
                .build());
    StreamObserver<R> out = mock(StreamObserver.class);
    interceptor.interceptCall(
        call,
        new Metadata(),
        (ignored, headers) -> {
          handler.accept(out);
          return new ServerCall.Listener<>() {};
        });
    return out;
  }

  private static void assertError(StreamObserver<?> out, Status.Code expected, String description) {
    var error = ArgumentCaptor.forClass(Throwable.class);
    verify(out).onError(error.capture());
    var status = Status.fromThrowable(error.getValue());
    assertThat(status.getCode()).isEqualTo(expected);
    assertThat(status.getDescription()).isEqualTo(description);
    verify(out, never()).onNext(any());
    verify(out, never()).onCompleted();
  }

  private static final class Fixture {
    final AccountDevOperatorAuthority operator = mock(AccountDevOperatorAuthority.class);
    final AccountDevInitialDraftClient drafts = mock(AccountDevInitialDraftClient.class);
    final AccountDevInitialDraftSourceDeliveryClient delivery =
        mock(AccountDevInitialDraftSourceDeliveryClient.class);
    final DevInitialDraftCreationReceipt initial;
    final DevOperatorGrant grant;
    final DevOperatorCustody settled;
    final AccountDevAuthoringPhaseDriver driver =
        new AccountDevAuthoringPhaseDriver(
            true,
            "playable-dev",
            mock(AccountControlUiActorService.class),
            mock(AccountHostedTermsService.class),
            mock(AccountTenantCreationCoordinator.class),
            mock(AccountDevNonpaidCompletionPolicy.class),
            mock(AccountTenantCreationDispatchRepository.class),
            mock(GameDesignOriginalTenantCreationOutcomeClient.class),
            operator,
            drafts,
            delivery,
            mock(AccountDevReviewedDraftPhase.class),
            mock(DSLContext.class),
            mock(PlatformTransactionManager.class));

    Fixture() {
      UUID request = UUID.randomUUID(), accountOp = UUID.randomUUID(), actor = UUID.randomUUID();
      UUID operation = UUID.randomUUID(),
          tenant = UUID.randomUUID(),
          registration = UUID.randomUUID();
      var birth =
          new FreshTenantCreationEvidence(
              1,
              "playable-dev",
              request,
              operation,
              DIGEST,
              tenant,
              1L,
              "dev-tenant",
              "NEW_GAME_ROW",
              GameTenantCreationDigest.evidenceDigest(
                  "playable-dev",
                  request,
                  operation,
                  DIGEST,
                  tenant,
                  1L,
                  "dev-tenant",
                  "NEW_GAME_ROW"));
      var original =
          new DevInitialDraftCreationRequest(
              UUID.randomUUID(),
              UUID.randomUUID(),
              new Binding("playable-dev", request, accountOp, actor, DIGEST, DIGEST),
              birth,
              DIGEST,
              "Draft",
              registration,
              "tenant",
              "two-room",
              "Two Room");
      grant = new DevOperatorGrant(original.action(), UUID.randomUUID(), DIGEST, 12345);
      UUID sourceOp = UUID.randomUUID();
      String sourceDigest =
          AuthoredWorldSourceDigest.requestDigest(
              "playable-dev", registration, tenant, "tenant", "two-room", "Two Room");
      var source =
          new AuthoredWorldSourceEvidence(
              1,
              "playable-dev",
              registration,
              sourceOp,
              sourceDigest,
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
                  sourceDigest,
                  tenant,
                  "tenant",
                  "two-room",
                  "Two Room",
                  1L,
                  "dev-tenant",
                  "NEW_GAME_ROW"));
      initial =
          new DevInitialDraftCreationReceipt(
              original,
              new TargetProof(
                  tenant, UUID.randomUUID(), 2L, "dev-tenant", 1L, "dev-tenant", "NEW_GAME_ROW"),
              UUID.randomUUID(),
              DIGEST,
              grant.digest(),
              source,
              UUID.randomUUID());
      settled =
          new DevOperatorCustody(grant, DevOperatorCustody.Outcome.COMMITTED, initial.digest());
    }

    void settle() {
      when(operator.readLocalCustody(
              eq("creator"), any(), eq(initial.request().action()), any(), any()))
          .thenReturn(Optional.of(settled));
      when(drafts.read(initial.request())).thenReturn(initial);
    }

    void noNewOwnerWrites() {
      verify(drafts, never()).create(any());
      verify(operator, never()).claim(any(), any(), any(), any(), any());
    }
  }
}
