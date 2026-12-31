package net.firedevops.firemud.accountservice.service.impl;

import com.google.protobuf.Any;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import java.net.InetAddress;
import java.util.Objects;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.account.v1.AccountBrowserSignInServiceGrpc;
import net.firedevops.firemud.account.v1.BrowserBootstrap;
import net.firedevops.firemud.account.v1.BrowserSignInRefusal;
import net.firedevops.firemud.account.v1.IssuePlayerBootstrapRequest;
import net.firedevops.firemud.account.v1.IssuePlayerBootstrapResponse;
import net.firedevops.firemud.accountservice.service.AccountService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Transport;
import net.firedevops.firemud.accountservice.service.auth.AccountPlayerSignInLimits;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec.SourceContext;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.shared.v1.ErrorDetail;

/** Only Gateway can attest the HTTP source of a player bootstrap. */
public final class AccountBrowserSignInGrpcService
    extends AccountBrowserSignInServiceGrpc.AccountBrowserSignInServiceImplBase {
  private static final String GATEWAY =
      "spiffe://firemud/ns/" + FirstWalkWorkload.NAMESPACE + "/sa/spring-cloud-gateway";
  private final AccountService accounts;
  private final AccountPlayerSignInLimits limits;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "Spring injects the shared Account service and sign-in limits for private use.")
  public AccountBrowserSignInGrpcService(
      AccountService accounts, AccountPlayerSignInLimits limits) {
    this.accounts = Objects.requireNonNull(accounts);
    this.limits = Objects.requireNonNull(limits);
  }

  @Override
  public void issuePlayerBootstrap(
      IssuePlayerBootstrapRequest request, StreamObserver<IssuePlayerBootstrapResponse> observer) {
    var peer = GrpcPeerIdentity.current();
    if (peer == null || !GATEWAY.equals(peer.uri())) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    if (!valid(request)) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    }
    IssuePlayerBootstrapResponse response;
    try {
      String name = request.getAccountIdentifier(0);
      var issued =
          limits.signIn(
              request.getCanonicalClientAddress(0),
              Transport.HTTP,
              name,
              () -> accounts.issuePlayerBootstrap(name, request.getSecret(0)));
      response =
          IssuePlayerBootstrapResponse.newBuilder()
              .setBootstrap(
                  BrowserBootstrap.newBuilder()
                      .setAccountId(issued.accountId())
                      .setBootstrapToken(issued.bootstrapToken())
                      .setIssuedAt(issued.issuedAt())
                      .setExpiresAt(issued.expiresAt()))
              .build();
    } catch (AuthenticationException denial) {
      if (AuthenticationErrorCodes.ABUSE_CONTROL_UNAVAILABLE.equals(denial.getCode())) {
        String message = "Authentication is unavailable";
        observer.onError(
            StatusProto.toStatusRuntimeException(
                com.google.rpc.Status.newBuilder()
                    .setCode(Status.Code.UNAVAILABLE.value())
                    .setMessage(message)
                    .addDetails(
                        Any.pack(
                            ErrorDetail.newBuilder()
                                .setCode(AuthenticationErrorCodes.ABUSE_CONTROL_UNAVAILABLE)
                                .setMessage(message)
                                .build()))
                    .build()));
        return;
      }
      var refusal =
          switch (denial.getCode()) {
            case AuthenticationErrorCodes.INVALID_CREDENTIALS ->
                BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_INVALID_CREDENTIALS;
            case AuthenticationErrorCodes.ACCOUNT_LOCKED ->
                BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_ACCOUNT_LOCKED;
            case AuthenticationErrorCodes.RETRY_LATER ->
                BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_RETRY_LATER;
            default -> BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_UNSPECIFIED;
          };
      if (refusal == BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_UNSPECIFIED) {
        observer.onError(Status.UNAVAILABLE.asRuntimeException());
        return;
      }
      var reply = IssuePlayerBootstrapResponse.newBuilder().setRefusal(refusal);
      if (refusal == BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_RETRY_LATER) {
        Long millis = denial.getRetryAfterMillis();
        // Same bounded one-second hint as the direct HTTP path for older contention producers.
        reply.addRetryAfterMillis(millis == null ? 1_000L : millis);
      }
      response = reply.build();
    } catch (RuntimeException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }
    if (response.getSerializedSize() > 20 * 1024) {
      observer.onError(Status.INTERNAL.asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }

  private static boolean valid(IssuePlayerBootstrapRequest request) {
    if (request.getSerializedSize() > 8 * 1024
        || !request.getUnknownFields().asMap().isEmpty()
        || request.getAccountIdentifierCount() != 1
        || request.getSecretCount() != 1
        || request.getCanonicalClientAddressCount() != 1) return false;
    String name = request.getAccountIdentifier(0);
    String secret = request.getSecret(0);
    if (name.isBlank()
        || name.length() > 254
        || secret.isBlank()
        || secret.length() < 6
        || secret.length() > 100) return false;
    try {
      var source = new SourceContext(request.getCanonicalClientAddress(0));
      var address = InetAddress.ofLiteral(source.canonicalClientAddress());
      // A real private peer is allowed. The sign-in gate assigns it the shared budget.
      return !address.isAnyLocalAddress() && !address.isMulticastAddress();
    } catch (IllegalArgumentException malformed) {
      return false;
    }
  }
}
