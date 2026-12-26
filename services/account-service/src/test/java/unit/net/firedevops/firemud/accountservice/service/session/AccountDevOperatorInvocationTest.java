package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.Attributes;
import io.grpc.Context;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.security.cert.X509Certificate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.net.ssl.SSLSession;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.account.v1.DevHumanAcceptCreatorTermsRequest;
import net.firedevops.firemud.account.v1.DevHumanAcceptCreatorTermsResponse;
import net.firedevops.firemud.account.v1.DevHumanAssignPreseededRequest;
import net.firedevops.firemud.account.v1.DevHumanAssignPreseededResponse;
import net.firedevops.firemud.account.v1.DevHumanAuthoringOperatorServiceGrpc;
import net.firedevops.firemud.account.v1.DevHumanPrimary;
import net.firedevops.firemud.account.v1.DevHumanPublishCommittedDraftRequest;
import net.firedevops.firemud.account.v1.DevHumanPublishCommittedDraftResponse;
import net.firedevops.firemud.account.v1.DevHumanReadCreatorTermsRequest;
import net.firedevops.firemud.account.v1.DevHumanReadCreatorTermsResponse;
import net.firedevops.firemud.account.v1.DevHumanRegisterHumanRequest;
import net.firedevops.firemud.account.v1.DevHumanRegisterHumanResponse;
import net.firedevops.firemud.account.v1.DevHumanTenantRequest;
import net.firedevops.firemud.account.v1.DevHumanTenantResponse;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.hostedterms.IndividualHostedTermsAcceptance;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.testing.DevInitialDraftReceiptFixture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AccountDevOperatorInvocationTest {
  @Test
  void exactDedicatedCertificateNeverBecomesGenericWorkloadIdentity() throws Exception {
    var certificate = mock(X509Certificate.class);
    String uri = AccountDevOperatorInvocation.URI;
    when(certificate.getSubjectAlternativeNames()).thenReturn(List.<List<?>>of(List.of(6, uri)));
    assertThat(AccountDevOperatorInvocation.exactOperator(certificate)).isTrue();
    assertThat(GrpcPeerIdentity.parseUri(uri)).isEmpty();
    for (var unexpected :
        List.of(
            List.<List<?>>of(List.of(6, uri.replace("playable-dev/", "prod/"))),
            List.<List<?>>of(List.of(6, uri), List.of(6, uri)),
            List.<List<?>>of(
                List.of(
                    6, uri.replace("playable-dev-installation-operator", "spring-cloud-gateway"))),
            List.<List<?>>of(List.of(2, uri)))) {
      when(certificate.getSubjectAlternativeNames()).thenReturn(unexpected);
      assertThat(AccountDevOperatorInvocation.exactOperator(certificate)).isFalse();
    }
  }

  @Test
  void fabricatedGatewayContextCannotAuthorizeOperatorPhaseOrTouchIssuer() {
    var issuer = mock(AccountControlUiIssuanceService.class);
    var recent = mock(AccountRecentReauthenticationService.class);
    var creatorTerms = mock(AccountDevCreatorTermsInstallation.class);
    when(creatorTerms.hostedTerms()).thenReturn(mock(AccountHostedTermsService.class));
    var phases = mock(AccountDevAuthoringPhaseDriver.class);
    var runner =
        new AccountDevHumanAuthoringPhaseRunner(
            true, "playable-dev", issuer, recent, creatorTerms, phases);
    clearInvocations(creatorTerms);
    assertThatThrownBy(() -> runner.showCreatorTerms(null))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> runner.acceptCreatorTerms(null, null))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> runner.createTenant(null, null, null))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> runner.deliverInitialDraftSource(null, null))
        .isInstanceOf(IllegalStateException.class);
    var gateway =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/playable-dev/sa/spring-cloud-gateway")
            .orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, gateway)
        .run(() -> {
          assertThatThrownBy(AccountDevOperatorInvocation::requireCurrent)
              .isInstanceOf(IllegalStateException.class);
          assertThatThrownBy(() -> runner.createTenant(null, null, null))
              .isInstanceOf(IllegalStateException.class);
          assertThatThrownBy(() -> runner.deliverInitialDraftSource(null, null))
              .isInstanceOf(IllegalStateException.class);
        });
    verifyNoInteractions(issuer, recent, creatorTerms, phases);
  }

  @Test
  @SuppressWarnings("unchecked")
  void tenantPreflightRejectsUnframeableDraftInputsBeforeAnyTenantCreation() throws Exception {
    var runner = mock(AccountDevHumanAuthoringPhaseRunner.class);
    var service = new AccountDevHumanOperatorRpcRegistration.OperatorService(runner);
    var descriptor = DevHumanAuthoringOperatorServiceGrpc.getCreateTenantMethod();
    var interceptor = new AccountDevOperatorInvocation(Set.of(descriptor.getFullMethodName()));
    var certificate = mock(X509Certificate.class);
    when(certificate.getSubjectAlternativeNames())
        .thenReturn(List.<List<?>>of(List.of(6, AccountDevOperatorInvocation.URI)));
    var session = mock(SSLSession.class);
    when(session.getPeerCertificates()).thenReturn(new X509Certificate[] {certificate});
    ServerCall<DevHumanTenantRequest, DevHumanTenantResponse> call = mock(ServerCall.class);
    when(call.getMethodDescriptor()).thenReturn(descriptor);
    when(call.getAttributes())
        .thenReturn(
            Attributes.newBuilder()
                .set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session)
                .set(Grpc.TRANSPORT_ATTR_REMOTE_ADDR, new InetSocketAddress("127.0.0.1", 12345))
                .build());
    var valid =
        DevHumanTenantRequest.newBuilder()
            .addSchemaVersion(1)
            .addPrimary(
                DevHumanPrimary.newBuilder()
                    .addRequestId(UUID.randomUUID().toString())
                    .addCallerContextId(UUID.randomUUID().toString())
                    .addEmail("fixture@example.invalid")
                    .addSecret("test-primary")
                    .build())
            .addReauthenticationSecret("test-recent")
            .addRequestId(UUID.randomUUID().toString())
            .addCreationOperationId(UUID.randomUUID().toString())
            .addGameDesignCreationRequestId(UUID.randomUUID().toString())
            .addPolicyOperationId(UUID.randomUUID().toString())
            .addReauthenticationRequestId(UUID.randomUUID().toString())
            .addExpectedCreatorAccountId(UUID.randomUUID().toString())
            .addSourceGameTenantKey("dev-tenant")
            .addName("Dev Tenant")
            .addCreatorPartyId(UUID.randomUUID().toString())
            .addConsentOperationId(UUID.randomUUID().toString())
            .addConsentStatementVersion(1)
            .addAffirmativeConsent(true)
            .addDraftOperatorOperationId(UUID.randomUUID().toString())
            .addDraftTargetOperationId(UUID.randomUUID().toString())
            .addDraftNotes("Draft")
            .addSourceRegistrationRequestId(UUID.randomUUID().toString())
            .addTenantSlug("dev-tenant")
            .addWorldSlug("two-room")
            .addWorldDisplayName("Two Room")
            .build();
    for (var invalid :
        List.of(
            valid.toBuilder()
                .setReauthenticationRequestId(0, valid.getCreationOperationId(0))
                .build(),
            valid.toBuilder().setSourceGameTenantKey(0, "").build(),
            valid.toBuilder().setSourceGameTenantKey(0, "k".repeat(37)).build(),
            valid.toBuilder().setSourceGameTenantKey(0, "界".repeat(13)).build(),
            valid.toBuilder().setSourceGameTenantKey(0, "é".repeat(19)).build(),
            valid.toBuilder().setSourceGameTenantKey(0, " padded ").build(),
            valid.toBuilder().setSourceGameTenantKey(0, "key\0with-nul").build(),
            valid.toBuilder().setName(0, "n".repeat(101)).build(),
            valid.toBuilder().addDescription("d".repeat(256)).build(),
            valid.toBuilder().setDraftNotes(0, "  ").build(),
            valid.toBuilder().setWorldDisplayName(0, "Two\0Room").build())) {
      StreamObserver<DevHumanTenantResponse> out = mock(StreamObserver.class);
      interceptor.interceptCall(
          call,
          new Metadata(),
          (ignored, headers) -> {
            service.createTenant(invalid, out);
            return new ServerCall.Listener<>() {};
          });
      var error = ArgumentCaptor.forClass(Throwable.class);
      verify(out).onError(error.capture());
      assertThat(Status.fromThrowable(error.getValue()).getCode())
          .isEqualTo(Status.Code.INVALID_ARGUMENT);
      verifyNoInteractions(runner);
    }

    when(runner.createTenant(any(), any(), eq("test-recent")))
        .thenReturn(
            new AccountDevAuthoringPhaseDriver.TenantPhase(
                AccountTenantCreationCoordinator.State.PENDING, null));
    for (var key : List.of("dev-tenant", "界".repeat(12), "é".repeat(18))) {
      StreamObserver<DevHumanTenantResponse> validOut = mock(StreamObserver.class);
      interceptor.interceptCall(
          call,
          new Metadata(),
          (ignored, headers) -> {
            service.createTenant(
                valid.toBuilder().setSourceGameTenantKey(0, key).build(), validOut);
            return new ServerCall.Listener<>() {};
          });
      verify(runner)
          .createTenant(
              any(),
              argThat(original -> key.equals(original.sourceGameTenantKey())),
              eq("test-recent"));
      var response = ArgumentCaptor.forClass(DevHumanTenantResponse.class);
      verify(validOut).onNext(response.capture());
      assertThat(response.getValue().getStateList()).containsExactly("PENDING");
      verify(validOut).onCompleted();
    }

    for (var failure :
        List.of(
            new AuthenticationException(
                AuthenticationErrorCodes.INVALID_CREDENTIALS, "private owner detail"),
            new AuthenticationException(
                AuthenticationErrorCodes.ACCOUNT_LOCKED, "private owner detail"),
            new AuthenticationException(
                AuthenticationErrorCodes.UNAVAILABLE, "private owner detail"),
            new IllegalStateException("private owner detail"))) {
      doThrow(failure).when(runner).createTenant(any(), any(), eq("test-recent"));
      StreamObserver<DevHumanTenantResponse> deniedOut = mock(StreamObserver.class);
      interceptor.interceptCall(
          call,
          new Metadata(),
          (ignored, headers) -> {
            service.createTenant(valid, deniedOut);
            return new ServerCall.Listener<>() {};
          });
      var error = ArgumentCaptor.forClass(Throwable.class);
      verify(deniedOut).onError(error.capture());
      var status = Status.fromThrowable(error.getValue());
      boolean denied =
          failure instanceof AuthenticationException auth
              && !AuthenticationErrorCodes.UNAVAILABLE.equals(auth.getCode());
      assertThat(status.getCode())
          .isEqualTo(denied ? Status.Code.UNAUTHENTICATED : Status.Code.UNAVAILABLE);
      assertThat(status.getDescription())
          .isEqualTo(
              denied
                  ? "Developer authoring authentication failed"
                  : "Exact developer authoring phase unavailable");
      verify(deniedOut, never()).onNext(any());
      verify(deniedOut, never()).onCompleted();
    }
  }

  @Test
  void creatorTermsNeedACompleteExplicitAnswerFromTheSignedInCreator() throws Exception {
    var issuer = mock(AccountControlUiIssuanceService.class);
    var installation = mock(AccountDevCreatorTermsInstallation.class);
    when(installation.hostedTerms()).thenReturn(mock(AccountHostedTermsService.class));
    var service =
        new AccountDevHumanOperatorRpcRegistration.OperatorService(
            new AccountDevHumanAuthoringPhaseRunner(
                true,
                "playable-dev",
                issuer,
                mock(AccountRecentReauthenticationService.class),
                installation,
                mock(AccountDevAuthoringPhaseDriver.class)));
    clearInvocations(installation);
    UUID account = UUID.randomUUID(), signIn = UUID.randomUUID();
    var credential = mock(AccountControlUiIssuanceService.IssuedCredential.class);
    when(credential.accountId()).thenReturn(account);
    when(issuer.issueDevOperatorAccount(any())).thenReturn(credential);
    String digest = "sha256:" + "a".repeat(64);
    var shown =
        new AccountDevCreatorTermsInstallation.Shown(
            account,
            UUID.randomUUID(),
            UUID.randomUUID(),
            digest,
            new byte[] {1, 2},
            "Test-only Operator",
            1L,
            "Test-only adult statement",
            digest);
    when(installation.show(account)).thenReturn(shown);
    var primary =
        DevHumanPrimary.newBuilder()
            .addRequestId(signIn.toString())
            .addCallerContextId(UUID.randomUUID().toString())
            .addEmail("fixture@example.invalid")
            .addSecret("test-primary")
            .build();
    StreamObserver<DevHumanReadCreatorTermsResponse> read = observer();
    asOperator(
        DevHumanAuthoringOperatorServiceGrpc.getReadCreatorTermsMethod(),
        () ->
            service.readCreatorTerms(
                DevHumanReadCreatorTermsRequest.newBuilder()
                    .addSchemaVersion(1)
                    .addPrimary(primary)
                    .build(),
                read));
    var response = ArgumentCaptor.forClass(DevHumanReadCreatorTermsResponse.class);
    verify(read).onNext(response.capture());
    assertThat(response.getValue().getAccountIdList()).containsExactly(account.toString());
    assertThat(response.getValue().getDocument(0).toByteArray()).containsExactly(1, 2);
    assertThat(response.getValue().getAdultStatementList())
        .containsExactly("Test-only adult statement");

    var complete =
        DevHumanAcceptCreatorTermsRequest.newBuilder()
            .addSchemaVersion(1)
            .addPrimary(primary)
            .addAcceptanceRequestId(UUID.randomUUID().toString())
            .addCreatorPartyId(shown.creatorPartyId().toString())
            .addTermsVersionId(shown.termsVersionId().toString())
            .addDocumentDigest(digest)
            .addOperatorLegalIdentity("Test-only Operator")
            .addOperatorIdentityVersion(1L)
            .addAdultStatementDigest(digest)
            .addConfirmsAdultStatement(true)
            .addAcceptsTerms(true)
            .build();
    for (var refused :
        List.of(
            complete.toBuilder().clearAcceptsTerms().build(),
            complete.toBuilder().setAcceptsTerms(0, false).build(),
            complete.toBuilder().setConfirmsAdultStatement(0, false).build(),
            complete.toBuilder().addAcceptsTerms(true).build())) {
      StreamObserver<DevHumanAcceptCreatorTermsResponse> out = observer();
      asOperator(
          DevHumanAuthoringOperatorServiceGrpc.getAcceptCreatorTermsMethod(),
          () -> service.acceptCreatorTerms(refused, out));
      var error = ArgumentCaptor.forClass(Throwable.class);
      verify(out).onError(error.capture());
      assertThat(Status.fromThrowable(error.getValue()).getCode())
          .isEqualTo(Status.Code.INVALID_ARGUMENT);
    }
    verify(installation, never()).accept(any(), any(), any());
    byte[] evidence = {3};
    var accepted =
        new IndividualHostedTermsAcceptance(
            UUID.randomUUID(),
            UUID.fromString(complete.getAcceptanceRequestId(0)),
            shown.creatorPartyId(),
            account,
            UUID.randomUUID(),
            shown.termsVersionId(),
            digest,
            "Test-only Operator",
            1L,
            1L,
            1L,
            evidence,
            DevOperatorAction.sha256(evidence),
            evidence,
            DevOperatorAction.sha256(evidence),
            OffsetDateTime.now(ZoneOffset.UTC));
    when(installation.accept(eq(account), eq(signIn), any())).thenReturn(accepted);
    StreamObserver<DevHumanAcceptCreatorTermsResponse> out = observer();
    asOperator(
        DevHumanAuthoringOperatorServiceGrpc.getAcceptCreatorTermsMethod(),
        () -> service.acceptCreatorTerms(complete, out));
    // The Account comes from the sign-in, never from the request.
    verify(installation).accept(eq(account), eq(signIn), any());
    verify(out)
        .onNext(
            DevHumanAcceptCreatorTermsResponse.newBuilder()
                .addSchemaVersion(1)
                .addAcceptanceRequestId(accepted.actionRequestId().toString())
                .addAcceptanceEvidenceId(accepted.evidenceId().toString())
                .addCreatorPartyId(accepted.creatorPartyId().toString())
                .build());
    verify(out).onCompleted();
    verify(out, never()).onError(any());

    doThrow(
            new AuthenticationException(
                AuthenticationErrorCodes.INVALID_CREDENTIALS, "private owner detail"))
        .when(issuer)
        .issueDevOperatorAccount(any());
    StreamObserver<DevHumanAcceptCreatorTermsResponse> denied = observer();
    asOperator(
        DevHumanAuthoringOperatorServiceGrpc.getAcceptCreatorTermsMethod(),
        () -> service.acceptCreatorTerms(complete, denied));
    var error = ArgumentCaptor.forClass(Throwable.class);
    verify(denied).onError(error.capture());
    assertThat(Status.fromThrowable(error.getValue()).getCode())
        .isEqualTo(Status.Code.UNAUTHENTICATED);
  }

  @Test
  void aPublicationCannotReuseAnIdentityOfItsInitialDraft() throws Exception {
    var runner = mock(AccountDevHumanAuthoringPhaseRunner.class);
    var service = new AccountDevHumanOperatorRpcRegistration.OperatorService(runner);
    var initial = DevInitialDraftReceiptFixture.create();
    var commit = UUID.randomUUID();
    var fresh = UUID.randomUUID();
    var request =
        DevHumanPublishCommittedDraftRequest.newBuilder()
            .addSchemaVersion(1)
            .addPrimary(
                DevHumanPrimary.newBuilder()
                    .addRequestId(UUID.randomUUID().toString())
                    .addCallerContextId(UUID.randomUUID().toString())
                    .addEmail("fixture@example.invalid")
                    .addSecret("test-primary"))
            .addInitialDraftReceipt(ByteString.copyFrom(initial.canonicalBytes()))
            .addCommitOperationId(commit.toString())
            .addPublishOperationId(fresh.toString())
            .build();
    for (var used : List.of(commit, initial.target().canonicalVersionId())) {
      StreamObserver<DevHumanPublishCommittedDraftResponse> out = observer();
      asOperator(
          DevHumanAuthoringOperatorServiceGrpc.getPublishCommittedDraftMethod(),
          () ->
              service.publishCommittedDraft(
                  request.toBuilder().setPublishOperationId(0, used.toString()).build(), out));
      var error = ArgumentCaptor.forClass(Throwable.class);
      verify(out).onError(error.capture());
      assertThat(Status.fromThrowable(error.getValue()).getCode())
          .isEqualTo(Status.Code.INVALID_ARGUMENT);
    }
    verifyNoInteractions(runner);

    asOperator(
        DevHumanAuthoringOperatorServiceGrpc.getPublishCommittedDraftMethod(),
        () -> service.publishCommittedDraft(request, observer()));
    verify(runner).publishCommittedDraft(any(), eq(initial), eq(commit), eq(fresh));
  }

  @SuppressWarnings("unchecked")
  @Test
  void humanRegistrationKeepsAccountRulesAndNeverRepeatsTheSecret() throws Exception {
    var owner = mock(AccountDevHumanRegistrationOwner.class);
    var installation = mock(AccountDevCreatorTermsInstallation.class);
    when(installation.hostedTerms()).thenReturn(mock(AccountHostedTermsService.class));
    var service =
        new AccountDevHumanOperatorRpcRegistration.OperatorService(
            new AccountDevHumanAuthoringPhaseRunner(
                true,
                "playable-dev",
                mock(AccountControlUiIssuanceService.class),
                mock(AccountRecentReauthenticationService.class),
                installation,
                mock(AccountDevAuthoringPhaseDriver.class),
                null,
                owner));
    UUID operation = UUID.randomUUID(), account = UUID.randomUUID();
    var valid =
        DevHumanRegisterHumanRequest.newBuilder()
            .addSchemaVersion(1)
            .addOperationId(operation.toString())
            .addUsername("walker")
            .addEmail("walker@example.invalid")
            .addSecret("test-secret")
            .build();
    StreamObserver<DevHumanRegisterHumanResponse> denied = observer();
    service.registerHuman(valid, denied);
    assertThat(refusal(denied)).isEqualTo(Status.Code.PERMISSION_DENIED);
    for (var invalid :
        List.of(
            valid.toBuilder().setSecret(0, "short").build(),
            valid.toBuilder().setSecret(0, "x".repeat(101)).build(),
            valid.toBuilder().setUsername(0, "u".repeat(51)).build(),
            valid.toBuilder().setUsername(0, " ").build(),
            valid.toBuilder().setEmail(0, "not an address").build(),
            valid.toBuilder().setOperationId(0, new UUID(0, 0).toString()).build(),
            valid.toBuilder().addSecret("test-secret").build())) {
      StreamObserver<DevHumanRegisterHumanResponse> out = observer();
      asOperator(
          DevHumanAuthoringOperatorServiceGrpc.getRegisterHumanMethod(),
          () -> service.registerHuman(invalid, out));
      assertThat(refusal(out)).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }
    verifyNoInteractions(owner);

    when(owner.register(any()))
        .thenReturn(account)
        .thenThrow(new AccountDevHumanRegistrationOwner.NotRegistered())
        .thenThrow(new IllegalStateException("test-secret"));
    StreamObserver<DevHumanRegisterHumanResponse> out = observer();
    asOperator(
        DevHumanAuthoringOperatorServiceGrpc.getRegisterHumanMethod(),
        () -> service.registerHuman(valid, out));
    verify(out)
        .onNext(
            DevHumanRegisterHumanResponse.newBuilder()
                .addSchemaVersion(1)
                .addOperationId(operation.toString())
                .addAccountId(account.toString())
                .build());
    var registration = ArgumentCaptor.forClass(AccountDevHumanRegistrationOwner.Registration.class);
    verify(owner).register(registration.capture());
    assertThat(registration.getValue().toString()).doesNotContain("test-secret", "walker");
    for (var expected : List.of(Status.Code.FAILED_PRECONDITION, Status.Code.UNAVAILABLE)) {
      StreamObserver<DevHumanRegisterHumanResponse> failed = observer();
      asOperator(
          DevHumanAuthoringOperatorServiceGrpc.getRegisterHumanMethod(),
          () -> service.registerHuman(valid, failed));
      var error = ArgumentCaptor.forClass(Throwable.class);
      verify(failed).onError(error.capture());
      assertThat(Status.fromThrowable(error.getValue()).getCode()).isEqualTo(expected);
      assertThat(error.getValue().getMessage()).doesNotContain("test-secret");
    }
  }

  @Test
  void assignmentNamesOneExactPlayerAndTellsAnIneligibleOneFromAnUnknownResult() throws Exception {
    var runner = mock(AccountDevHumanAuthoringPhaseRunner.class);
    var service = new AccountDevHumanOperatorRpcRegistration.OperatorService(runner);
    UUID operation = UUID.randomUUID(), player = UUID.randomUUID();
    var valid =
        DevHumanAssignPreseededRequest.newBuilder()
            .addSchemaVersion(1)
            .addOperatorOperationId(operation.toString())
            .addCharacterName("Ash")
            .addPrimaryEmail("creator@example.invalid")
            .addPrimarySecret("test-secret")
            .addPlayerAccountId(player.toString())
            .build();
    StreamObserver<DevHumanAssignPreseededResponse> denied = observer();
    service.assignPreseeded(valid, denied);
    assertThat(refusal(denied)).isEqualTo(Status.Code.PERMISSION_DENIED);
    for (var invalid :
        List.of(
            valid.toBuilder().clearPlayerAccountId().build(),
            valid.toBuilder().clearCharacterName().build(),
            valid.toBuilder().setCharacterName(0, "First Walker").build(),
            valid.toBuilder().addPlayerAccountId(player.toString()).build(),
            valid.toBuilder().setPlayerAccountId(0, "player").build(),
            valid.toBuilder().setPlayerAccountId(0, new UUID(0, 0).toString()).build())) {
      StreamObserver<DevHumanAssignPreseededResponse> out = observer();
      asOperator(
          DevHumanAuthoringOperatorServiceGrpc.getAssignPreseededMethod(),
          () -> service.assignPreseeded(invalid, out));
      assertThat(refusal(out)).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }
    verifyNoInteractions(runner);

    when(runner.assignPreseeded(operation, player, "Ash", "creator@example.invalid", "test-secret"))
        .thenThrow(new AccountDevOperatorAuthority.PlayerNotEligible())
        .thenThrow(new AccountDevOperatorAuthority.NameTaken())
        .thenThrow(new AccountDevOperatorAuthority.AssignmentNotApplied())
        .thenThrow(new IllegalStateException("test-secret"));
    for (var refusal :
        List.of(
            DevHumanAssignPreseededResponse.Refusal.PLAYER_NOT_ELIGIBLE,
            DevHumanAssignPreseededResponse.Refusal.NAME_TAKEN)) {
      StreamObserver<DevHumanAssignPreseededResponse> refused = observer();
      asOperator(
          DevHumanAuthoringOperatorServiceGrpc.getAssignPreseededMethod(),
          () -> service.assignPreseeded(valid, refused));
      verify(refused)
          .onNext(
              DevHumanAssignPreseededResponse.newBuilder()
                  .addSchemaVersion(1)
                  .addOperatorOperationId(operation.toString())
                  .addRefusal(refusal)
                  .build());
      verify(refused).onCompleted();
    }
    for (var expected : List.of(Status.Code.FAILED_PRECONDITION, Status.Code.UNAVAILABLE)) {
      StreamObserver<DevHumanAssignPreseededResponse> out = observer();
      asOperator(
          DevHumanAuthoringOperatorServiceGrpc.getAssignPreseededMethod(),
          () -> service.assignPreseeded(valid, out));
      assertThat(refusal(out)).isEqualTo(expected);
    }
  }

  private static Status.Code refusal(StreamObserver<?> out) {
    var error = ArgumentCaptor.forClass(Throwable.class);
    verify(out).onError(error.capture());
    return Status.fromThrowable(error.getValue()).getCode();
  }

  private static <T> StreamObserver<T> observer() {
    return mock(StreamObserver.class);
  }

  @SuppressWarnings("unchecked")
  static <Q, R> void asOperator(MethodDescriptor<Q, R> descriptor, Runnable action)
      throws Exception {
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
    AccountDevHumanOperatorRpcRegistration.gate(true, true)
        .interceptCall(
            call,
            new Metadata(),
            (ignored, headers) -> {
              action.run();
              return new ServerCall.Listener<>() {};
            });
  }
}
