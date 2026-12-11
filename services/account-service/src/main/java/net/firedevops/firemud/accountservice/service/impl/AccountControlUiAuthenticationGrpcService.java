package net.firedevops.firemud.accountservice.service.impl;

import com.google.protobuf.Any;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import net.firedevops.firemud.account.v1.AccountControlUiAuthenticationServiceGrpc;
import net.firedevops.firemud.account.v1.AuthLoginRequest;
import net.firedevops.firemud.account.v1.AuthLoginResponse;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountRestrictionRefused;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService.AccountBearerCurrentnessRefused;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService.OriginalAccountBearerTimeRefused;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiIssuanceService;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiRegistryReader.RegistryRefusedException;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiSignerOwner.SignerReceiptRefusedException;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier.VerificationException;
import net.firedevops.firemud.shared.v1.ErrorDetail;

/** Exact Gateway workload receiving. Primary authentication and issuance remain Account-owned. */
public final class AccountControlUiAuthenticationGrpcService
    extends AccountControlUiAuthenticationServiceGrpc
        .AccountControlUiAuthenticationServiceImplBase {
  private final AccountControlUiIssuanceService issuance;
  private final String namespace;
  private final String gatewayPeer;

  public AccountControlUiAuthenticationGrpcService(
      AccountControlUiIssuanceService issuance, String namespace) {
    this.issuance = Objects.requireNonNull(issuance);
    if (!GrpcPeerIdentity.isValidNamespace(namespace))
      throw new IllegalArgumentException("Exact Account namespace required");
    this.namespace = namespace;
    this.gatewayPeer = "spiffe://firemud/ns/" + namespace + "/sa/spring-cloud-gateway";
  }

  @Override
  public void authLogin(AuthLoginRequest wire, StreamObserver<AuthLoginResponse> response) {
    var peer = GrpcPeerIdentity.current();
    if (peer == null || !gatewayPeer.equals(peer.uri())) {
      fail(
          response,
          Status.PERMISSION_DENIED,
          "AUTH_WORKLOAD_REFUSED",
          "Authenticated Gateway workload required");
      return;
    }
    AccountControlUiAuthenticationGrpcCodec.Request request;
    AccountControlUiIssuanceService.AccountSignInRequest signInRequest;
    try {
      request = AccountControlUiAuthenticationGrpcCodec.parseRequest(wire);
      if (!namespace.equals(request.callerNamespace())) throw new IllegalArgumentException();
      signInRequest =
          new AccountControlUiIssuanceService.AccountSignInRequest(
              request.requestId(),
              request.email(),
              request.secret(),
              request.callerContextId(),
              request.sourceContext());
    } catch (IllegalArgumentException invalid) {
      fail(
          response,
          Status.INVALID_ARGUMENT,
          "AUTH_INVALID_REQUEST",
          "Invalid Account login request");
      return;
    }
    try (var credential = issuance.issueAccount(signInRequest)) {
      byte[] compact = credential.compactBytes();
      try {
        String token = new String(compact, StandardCharsets.US_ASCII);
        response.onNext(
            AccountControlUiAuthenticationGrpcCodec.toResponse(
                request,
                new AccountControlUiAuthenticationGrpcCodec.Authenticated(
                    credential.accountId(), token, credential.expiresAt().getEpochSecond())));
        response.onCompleted();
      } finally {
        Arrays.fill(compact, (byte) 0);
      }
    } catch (
        net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseRefusal refusal) {
      response.onNext(
          AccountControlUiAuthenticationGrpcCodec.toRefusalResponse(
              request,
              refusal.retryLater()
                  ? AccountControlUiAuthenticationGrpcCodec.Outcome.RETRY_LATER
                  : AccountControlUiAuthenticationGrpcCodec.Outcome.ABUSE_UNAVAILABLE,
              refusal.retryAfterMillis()));
      response.onCompleted();
    } catch (AuthenticationException
        | AccountControlUiIssuanceService.PermanentRecoveryDenialException
        | AccountBearerCurrentnessRefused
        | RegistryRefusedException
        | SignerReceiptRefusedException
        | AccountRestrictionRefused
        | OriginalAccountBearerTimeRefused
        | VerificationException denied) {
      response.onNext(AccountControlUiAuthenticationGrpcCodec.toResponse(request, null));
      response.onCompleted();
    } catch (AccountControlUiIssuanceService.IdempotencyConflictException conflict) {
      fail(
          response,
          Status.ALREADY_EXISTS,
          "AUTH_REQUEST_CONFLICT",
          "Account login request conflicts");
    } catch (RuntimeException unavailable) {
      fail(response, Status.UNAVAILABLE, "AUTH_UNAVAILABLE", "Account login authority unavailable");
    }
  }

  private static void fail(
      StreamObserver<AuthLoginResponse> response, Status status, String code, String message) {
    response.onError(
        StatusProto.toStatusRuntimeException(
            com.google.rpc.Status.newBuilder()
                .setCode(status.getCode().value())
                .setMessage(message)
                .addDetails(
                    Any.pack(ErrorDetail.newBuilder().setCode(code).setMessage(message).build()))
                .build()));
  }
}
