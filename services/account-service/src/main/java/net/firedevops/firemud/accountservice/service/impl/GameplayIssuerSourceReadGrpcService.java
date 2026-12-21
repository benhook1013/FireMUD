package net.firedevops.firemud.accountservice.service.impl;

import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import net.firedevops.firemud.account.v1.GameplayIssuerSourceReadServiceGrpc;
import net.firedevops.firemud.account.v1.GameplayIssuerSourceResponse;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.service.IssuerGenerationProjection;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.common.security.SessionContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Reads the exact Account-owned issuer source without allocating or advancing authority. */
public final class GameplayIssuerSourceReadGrpcService
    extends GameplayIssuerSourceReadServiceGrpc.GameplayIssuerSourceReadServiceImplBase {
  private static final String GAME_SESSION = "game-session-service";
  private final String namespace;
  private final AccountAuthoritySourceEvidenceRepository sources;
  private final TransactionTemplate transaction;

  public GameplayIssuerSourceReadGrpcService(
      String namespace,
      AccountAuthoritySourceEvidenceRepository sources,
      PlatformTransactionManager transactions) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Expected a canonical workload namespace");
    }
    this.namespace = namespace;
    this.sources = Objects.requireNonNull(sources, "sources");
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions, "transactions"));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  @Override
  public void readGameplayIssuerSource(
      Empty request, StreamObserver<GameplayIssuerSourceResponse> observer) {
    var peer = GrpcPeerIdentity.current();
    if (peer == null
        || !GAME_SESSION.equals(peer.service())
        || !namespace.equals(peer.namespace())
        || !("spiffe://firemud/ns/" + namespace + "/sa/" + GAME_SESSION).equals(peer.uri())
        || SessionContext.hasAuthenticatedCallerContext()) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    if (!request.getUnknownFields().asMap().isEmpty()) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    }

    final GameplayIssuerSourceResponse response;
    try {
      var projection =
          transaction.execute(status ->
              IssuerGenerationProjection.fromSource(
                  sources.readCurrentCanonicalIssuerSource(
                      GameSessionAccountDelegationProfile.ISSUER)));
      var builder =
          GameplayIssuerSourceResponse.newBuilder()
              .setSchemaVersion(1)
              .setIssuerId(projection.issuerId())
              .setIssuerAuthGeneration(projection.issuerAuthGeneration())
              .setCanonicalProjectionUtf8(ByteString.copyFromUtf8(projection.toJson()));
      projection
          .sourceEvent()
          .map(ByteString::copyFromUtf8)
          .ifPresent(builder::setLatestIssuerEventUtf8);
      response = builder.build();
    } catch (RuntimeException unavailable) {
      observer.onError(
          Status.UNAVAILABLE
              .withDescription("Account issuer source unavailable")
              .asRuntimeException());
      return;
    }

    observer.onNext(response);
    observer.onCompleted();
  }
}
