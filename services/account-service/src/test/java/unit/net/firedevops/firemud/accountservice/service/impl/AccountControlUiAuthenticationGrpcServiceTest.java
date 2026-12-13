package net.firedevops.firemud.accountservice.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.account.v1.AccountControlUiAuthLoginStatus;
import net.firedevops.firemud.account.v1.AuthLoginRequest;
import net.firedevops.firemud.account.v1.AuthLoginResponse;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseRefusal;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiIssuanceService;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec.SourceContext;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.junit.jupiter.api.Test;

class AccountControlUiAuthenticationGrpcServiceTest {
  @Test
  void sharedPolicyRefusalsRemainClosedWireOutcomesRatherThanCredentialDenials() {
    var issuer = mock(AccountControlUiIssuanceService.class);
    var receiver = new AccountControlUiAuthenticationGrpcService(issuer, "test");
    var request = request("test");
    for (var outcome :
        Map.of(
                AccountCredentialAbuseService.Outcome.RETRY_LATER,
                AccountControlUiAuthenticationGrpcCodec.Outcome.RETRY_LATER,
                AccountCredentialAbuseService.Outcome.UNAVAILABLE,
                AccountControlUiAuthenticationGrpcCodec.Outcome.ABUSE_UNAVAILABLE)
            .entrySet()) {
      var refusal =
          AccountCredentialAbuseRefusal.from(
              new AccountCredentialAbuseService.Decision(
                  outcome.getKey(), java.time.Duration.ofMillis(1501), null));
      org.mockito.Mockito.doThrow(refusal).when(issuer).issueAccount(any());
      var response = new Result();
      gateway()
          .run(() ->
              receiver.authLogin(
                  AccountControlUiAuthenticationGrpcCodec.toRequest(request), response));
      assertThat(response.completed).isTrue();
      assertThat(response.failureCode).isNull();
      assertThat(response.emissions).isEqualTo(1);
      assertThat(response.value.getStatusList())
          .containsExactly(
              outcome.getKey() == AccountCredentialAbuseService.Outcome.RETRY_LATER
                  ? AccountControlUiAuthLoginStatus.ACCOUNT_CONTROL_UI_AUTH_LOGIN_STATUS_RETRY_LATER
                  : AccountControlUiAuthLoginStatus
                      .ACCOUNT_CONTROL_UI_AUTH_LOGIN_STATUS_ABUSE_UNAVAILABLE);
      var parsed = AccountControlUiAuthenticationGrpcCodec.requireResponse(request, response.value);
      assertThat(parsed.outcome()).isEqualTo(outcome.getValue());
      assertThat(parsed.retryAfterMillis()).isEqualTo(1501L);
      assertThat(parsed.authenticated()).isNull();
    }
    verify(issuer, times(2)).issueAccount(any());
  }

  @Test
  void missingAndWrongPeerAreDeniedBeforeDecodeOrPrimaryAuthentication() {
    var issuer = mock(AccountControlUiIssuanceService.class);
    var receiver = new AccountControlUiAuthenticationGrpcService(issuer, "test");
    var result = new Result();
    receiver.authLogin(AuthLoginRequest.getDefaultInstance(), result);
    assertThat(result.failureCode).isEqualTo(Status.Code.PERMISSION_DENIED);
    var wrongPeer = new Result();
    Context.current()
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            GrpcPeerIdentity.parseUri("spiffe://firemud/ns/test/sa/game-session-service")
                .orElseThrow())
        .run(() -> receiver.authLogin(AuthLoginRequest.getDefaultInstance(), wrongPeer));
    assertThat(wrongPeer.failureCode).isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(issuer);
  }

  @Test
  void exactGatewayUsesIssuerVerifiedAccountAndDoesNotEchoCredentials() {
    var issuer = mock(AccountControlUiIssuanceService.class);
    var credential = mock(AccountControlUiIssuanceService.IssuedCredential.class);
    byte[] returned = "controlled.compact.jwt".getBytes(StandardCharsets.US_ASCII);
    when(credential.compactBytes()).thenReturn(returned);
    when(credential.expiresAt()).thenReturn(Instant.ofEpochSecond(2_000_000_300L));
    when(issuer.issueAccount(any())).thenReturn(credential);
    UUID accountId = UUID.randomUUID();
    when(credential.accountId()).thenReturn(accountId);
    var receiver = new AccountControlUiAuthenticationGrpcService(issuer, "test");
    var request = request("test");
    var result = new Result();
    gateway()
        .run(() ->
            receiver.authLogin(AccountControlUiAuthenticationGrpcCodec.toRequest(request), result));
    assertThat(result.failureCode).isNull();
    assertThat(result.completed).isTrue();
    assertThat(result.value.toString()).doesNotContain(request.secret(), request.email());
    assertThat(result.emissions).isEqualTo(1);
    assertThat(AccountControlUiAuthenticationGrpcCodec.requireResponse(request, result.value))
        .isEqualTo(
            new AccountControlUiAuthenticationGrpcCodec.Result(
                AccountControlUiAuthenticationGrpcCodec.Outcome.SUCCESS,
                new AccountControlUiAuthenticationGrpcCodec.Authenticated(
                    accountId, "controlled.compact.jwt", 2_000_000_300L)));
    assertThat(returned).containsOnly((byte) 0);
    var signIn =
        org.mockito.ArgumentCaptor.forClass(
            AccountControlUiIssuanceService.AccountSignInRequest.class);
    verify(issuer).issueAccount(signIn.capture());
    var forwarded = signIn.getValue();
    assertThat(forwarded.requestId()).isEqualTo(request.requestId());
    assertThat(forwarded.callerContextId()).isEqualTo(request.callerContextId());
    assertThat(forwarded.email()).isEqualTo(request.email());
    assertThat(forwarded.secret().equals(request.secret())).as("forwarded secret").isTrue();
    assertThat(forwarded.sourceContext()).isEqualTo(request.sourceContext());
    verify(credential).close();
  }

  @Test
  void missingMalformedOrNonHttpSourceRefusesBeforeIssuance() {
    var issuer = mock(AccountControlUiIssuanceService.class);
    var receiver = new AccountControlUiAuthenticationGrpcService(issuer, "test");
    var wire = AccountControlUiAuthenticationGrpcCodec.toRequest(request("test"));
    for (var invalid :
        java.util.List.of(
            wire.toBuilder().clearCanonicalClientAddress().build(),
            wire.toBuilder().setCanonicalClientAddress(0, "untrusted-host.test").build(),
            wire.toBuilder().addCanonicalClientAddress("192.0.2.11").build(),
            wire.toBuilder().clearTransportClass().build(),
            wire.toBuilder().setTransportClassValue(0, 99).build())) {
      var result = new Result();
      gateway().run(() -> receiver.authLogin(invalid, result));
      assertThat(result.failureCode).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }
    verifyNoInteractions(issuer);
  }

  @Test
  void primaryDenialIsAClosedResultAndNamespaceConflictNeverAuthenticates() {
    var issuer = mock(AccountControlUiIssuanceService.class);
    var receiver = new AccountControlUiAuthenticationGrpcService(issuer, "test");
    var result = new Result();
    gateway()
        .run(() ->
            receiver.authLogin(
                AccountControlUiAuthenticationGrpcCodec.toRequest(request("other")), result));
    assertThat(result.failureCode).isEqualTo(Status.Code.INVALID_ARGUMENT);
    verifyNoInteractions(issuer);
    when(issuer.issueAccount(any()))
        .thenThrow(new AuthenticationException("AUTH_INVALID_CREDENTIALS", "not disclosed"));
    var request = request("test");
    var denied = new Result();
    gateway()
        .run(() ->
            receiver.authLogin(AccountControlUiAuthenticationGrpcCodec.toRequest(request), denied));
    assertThat(denied.failureCode).isNull();
    assertThat(denied.completed).isTrue();
    assertThat(denied.emissions).isEqualTo(1);
    assertThat(AccountControlUiAuthenticationGrpcCodec.requireResponse(request, denied.value))
        .isEqualTo(
            new AccountControlUiAuthenticationGrpcCodec.Result(
                AccountControlUiAuthenticationGrpcCodec.Outcome.DENIED, null));
    assertThat(denied.value.getStatusList())
        .containsExactly(
            AccountControlUiAuthLoginStatus.ACCOUNT_CONTROL_UI_AUTH_LOGIN_STATUS_DENIED);
    assertThat(denied.value.toString()).doesNotContain("not disclosed", "controlled-secret");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void permanentRecoveryAndSignerReceiptDenialsAreClosedLoginResults(boolean signerRefusal) {
    var issuer = mock(AccountControlUiIssuanceService.class);
    RuntimeException refusal =
        signerRefusal
            ? new net.firedevops.firemud.accountservice.service.session.AccountControlUiSignerOwner
                .SignerReceiptRefusedException()
            : new AccountControlUiIssuanceService.PermanentRecoveryDenialException();
    when(issuer.issueAccount(any())).thenThrow(refusal);
    var receiver = new AccountControlUiAuthenticationGrpcService(issuer, "test");
    var request = request("test");
    var denied = new Result();

    gateway()
        .run(() ->
            receiver.authLogin(AccountControlUiAuthenticationGrpcCodec.toRequest(request), denied));

    assertThat(denied.failureCode).isNull();
    assertThat(denied.completed).isTrue();
    assertThat(denied.emissions).isEqualTo(1);
    assertThat(AccountControlUiAuthenticationGrpcCodec.requireResponse(request, denied.value))
        .isEqualTo(
            new AccountControlUiAuthenticationGrpcCodec.Result(
                AccountControlUiAuthenticationGrpcCodec.Outcome.DENIED, null));
    assertThat(denied.value.getStatusList())
        .containsExactly(
            AccountControlUiAuthLoginStatus.ACCOUNT_CONTROL_UI_AUTH_LOGIN_STATUS_DENIED);
  }

  @Test
  void overlongSecretIsInvalidArgumentBeforeIssuance() {
    var issuer = mock(AccountControlUiIssuanceService.class);
    var receiver = new AccountControlUiAuthenticationGrpcService(issuer, "test");
    var wire =
        AuthLoginRequest.newBuilder()
            .addSchemaVersion(1)
            .addTargetNamespace("test")
            .addRequestId(UUID.randomUUID().toString())
            .addCallerContextId(UUID.randomUUID().toString())
            .addEmail("owner@example.test")
            .addSecret("s".repeat(1025))
            .addCanonicalClientAddress("192.0.2.10")
            .addTransportClassValue(1)
            .build();
    var result = new Result();

    gateway().run(() -> receiver.authLogin(wire, result));

    assertThat(result.failureCode).isEqualTo(Status.Code.INVALID_ARGUMENT);
    verifyNoInteractions(issuer);
  }

  @Test
  void issuanceConflictRemainsAlreadyExists() {
    var issuer = mock(AccountControlUiIssuanceService.class);
    when(issuer.issueAccount(any()))
        .thenThrow(new AccountControlUiIssuanceService.IdempotencyConflictException());
    var receiver = new AccountControlUiAuthenticationGrpcService(issuer, "test");
    var result = new Result();

    gateway()
        .run(() ->
            receiver.authLogin(
                AccountControlUiAuthenticationGrpcCodec.toRequest(request("test")), result));

    assertThat(result.failureCode).isEqualTo(Status.Code.ALREADY_EXISTS);
    assertThat(result.failureDescription).isEqualTo("Account login request conflicts");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void internalSignerOrTokenVerificationFailureIsUnavailableAndSanitized(boolean verifyFailure) {
    var issuer = mock(AccountControlUiIssuanceService.class);
    RuntimeException fault =
        verifyFailure
            ? new net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier
                .VerificationException()
            : new IllegalArgumentException("mounted signer rejected configured key material");
    when(issuer.issueAccount(any())).thenThrow(fault);
    var receiver = new AccountControlUiAuthenticationGrpcService(issuer, "test");
    var request = request("test");
    var result = new Result();

    gateway()
        .run(() ->
            receiver.authLogin(AccountControlUiAuthenticationGrpcCodec.toRequest(request), result));

    assertThat(result.failureCode).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(result.failureDescription).isEqualTo("Account login authority unavailable");
    assertThat(result.failureDescription)
        .doesNotContain("mounted signer rejected", request.email(), request.secret());
  }

  private static AccountControlUiAuthenticationGrpcCodec.Request request(String namespace) {
    return new AccountControlUiAuthenticationGrpcCodec.Request(
        UUID.randomUUID(),
        UUID.randomUUID(),
        namespace,
        "owner@example.test",
        "controlled-secret",
        new SourceContext("192.0.2.10"));
  }

  private static Context gateway() {
    return Context.current()
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            GrpcPeerIdentity.parseUri("spiffe://firemud/ns/test/sa/spring-cloud-gateway")
                .orElseThrow());
  }

  private static final class Result implements StreamObserver<AuthLoginResponse> {
    AuthLoginResponse value;
    int emissions;
    Status.Code failureCode;
    String failureDescription;
    boolean completed;

    @Override
    public void onNext(AuthLoginResponse value) {
      this.value = value;
      emissions++;
    }

    @Override
    public void onError(Throwable failure) {
      Status status = Status.fromThrowable(failure);
      failureCode = status.getCode();
      failureDescription = status.getDescription();
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }
}
