package net.firedevops.firemud.accountservice.service.impl;

import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.account.v1.GameplayIssuerSourceReadServiceGrpc;
import net.firedevops.firemud.account.v1.GameplayIssuerSourceResponse;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.service.IssuerGenerationProjection;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.common.security.SessionContext;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Reads the exact Account-owned issuer source without allocating or advancing authority. */
public final class GameplayIssuerSourceReadGrpcService
    extends GameplayIssuerSourceReadServiceGrpc.GameplayIssuerSourceReadServiceImplBase {
  private static final String GAME_SESSION = "game-session-service";
  private static final int READ_TIMEOUT_SECONDS = 5;
  private final String namespace;
  private final AccountAuthoritySourceEvidenceRepository sources;
  private final DSLContext dsl;
  private final TransactionTemplate transaction;

  public GameplayIssuerSourceReadGrpcService(
      String namespace,
      AccountAuthoritySourceEvidenceRepository sources,
      DSLContext dsl,
      PlatformTransactionManager transactions) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Expected a canonical workload namespace");
    }
    this.namespace = namespace;
    this.sources = Objects.requireNonNull(sources, "sources");
    this.dsl = Objects.requireNonNull(dsl, "dsl");
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions, "transactions"));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    transaction.setTimeout(READ_TIMEOUT_SECONDS);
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

    Context call = Context.current();
    Deadline localLimit = Deadline.after(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    Deadline callerLimit = call.getDeadline();
    Deadline deadline = callerLimit == null ? localLimit : callerLimit.minimum(localLimit);
    final GameplayIssuerSourceResponse response;
    try {
      requireActive(call, deadline);
      var projection =
          transaction.execute(status -> {
            requireActive(call, deadline);
            boundReadTransaction(deadline);
            return IssuerGenerationProjection.fromSource(
                sources.readCurrentCanonicalIssuerSource(
                    GameSessionAccountDelegationProfile.ISSUER));
          });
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
      requireActive(call, deadline);
    } catch (RuntimeException unavailable) {
      Status status =
          deadline.isExpired()
              ? Status.DEADLINE_EXCEEDED
              : call.isCancelled() ? Status.CANCELLED : Status.UNAVAILABLE;
      observer.onError(
          status.withDescription("Account issuer source unavailable").asRuntimeException());
      return;
    }

    observer.onNext(response);
    observer.onCompleted();
  }

  private static void requireActive(Context call, Deadline deadline) {
    if (call.isCancelled() || deadline.isExpired()) {
      throw new IllegalStateException("Account issuer source read expired or was cancelled");
    }
  }

  private void boundReadTransaction(Deadline deadline) {
    // The database owns the timeout even if a source statement is blocked on a lock.
    // Preserve stricter defaults and rearm an existing transaction timer only if needed.
    long remainingMillis =
        Math.max(
            1L,
            TimeUnit.NANOSECONDS.toMillis(deadline.timeRemaining(TimeUnit.NANOSECONDS) + 999_999));
    dsl.fetchSingle(
        """
        SELECT CASE
          WHEN setting::bigint = 0
            THEN set_config(name, ?::text, true)
          WHEN setting::bigint - EXTRACT(EPOCH FROM clock_timestamp() - transaction_timestamp()) * 1000 > ?
            THEN CASE WHEN set_config(name, '0', true) = '0'
              THEN set_config(name, ?::text, true)
            END
          ELSE setting
        END
        FROM pg_settings WHERE name = 'transaction_timeout'
        """,
        remainingMillis,
        remainingMillis,
        remainingMillis);
  }
}
