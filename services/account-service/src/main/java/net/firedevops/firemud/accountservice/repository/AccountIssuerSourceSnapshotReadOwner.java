package net.firedevops.firemud.accountservice.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import net.firedevops.firemud.account.v1.ReadCurrentIssuerAuthoritySourceRequest;
import net.firedevops.firemud.account.v1.ReadExactIssuerAuthorityEventRequest;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository.CanonicalIssuerSourceSnapshot;
import net.firedevops.firemud.accountservice.service.IssuerGenerationProjection;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotEvidence;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotGrpcCodec;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotGrpcCodec.ExactEventReadback;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotGrpcCodec.ExactEventRequest;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Authenticated owner for bounded current and retained Account issuer source reads. */
public final class AccountIssuerSourceSnapshotReadOwner {
  static final int MAX_READ_SECONDS = 5;
  static final int MAX_READS = 4;
  private static final Semaphore SOURCE_READ_SLOTS = new Semaphore(MAX_READS);
  private final AccountAuthoritySourceEvidenceRepository sourceRepository;
  private final DSLContext dsl;
  private final TransactionTemplate transaction;
  private final String workloadNamespace;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Private injected source repository collaborator; the owner never exposes it")
  public AccountIssuerSourceSnapshotReadOwner(
      AccountAuthoritySourceEvidenceRepository sourceRepository,
      DSLContext dsl,
      PlatformTransactionManager transactionManager,
      String workloadNamespace) {
    this.sourceRepository = Objects.requireNonNull(sourceRepository);
    this.dsl = Objects.requireNonNull(dsl);
    this.workloadNamespace = Objects.requireNonNull(workloadNamespace);
    transaction = new TransactionTemplate(Objects.requireNonNull(transactionManager));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
    transaction.setReadOnly(false);
    transaction.setTimeout(MAX_READ_SECONDS);
  }

  /**
   * Authenticates first, then validates the closed request before opening the owner transaction.
   */
  public ReadResult read(ReadCurrentIssuerAuthoritySourceRequest request) {
    GrpcPeerIdentity peer = requireGameSessionPeer();
    rejectAmbientTransaction();
    if (request == null) {
      throw new IllegalArgumentException("Malformed Account issuer source request");
    }
    AccountIssuerSourceSnapshotGrpcCodec.ReadRequest parsed =
        AccountIssuerSourceSnapshotGrpcCodec.fromRequest(request, workloadNamespace, peer.uri());

    var current = readInOwnerTransaction(() -> readCurrent(parsed, peer));
    return new ReadResult(parsed, peer.uri(), current);
  }

  /**
   * Reads a retained issuer event and the independently current source in one owner transaction.
   */
  public ExactEventReadResult readExactEvent(ReadExactIssuerAuthorityEventRequest request) {
    GrpcPeerIdentity peer = requireGameSessionPeer();
    rejectAmbientTransaction();
    if (request == null) {
      throw new IllegalArgumentException("Malformed Account issuer source request");
    }
    ExactEventRequest parsed =
        AccountIssuerSourceSnapshotGrpcCodec.fromExactEventRequest(
            request, workloadNamespace, peer.uri());

    ExactEventReadback readback = readInOwnerTransaction(() -> readSelected(parsed, peer));
    return new ExactEventReadResult(parsed, peer.uri(), readback);
  }

  private <T> T readInOwnerTransaction(Supplier<T> read) {
    Context call = Context.current();
    Deadline localLimit = Deadline.after(MAX_READ_SECONDS, TimeUnit.SECONDS);
    Deadline callerLimit = call.getDeadline();
    Deadline deadline = callerLimit == null ? localLimit : callerLimit.minimum(localLimit);
    requireActive(call, deadline);
    try (var work = call.withCancellation()) {
      var result = new CompletableFuture<T>();
      Context.CancellationListener onCancel =
          ignored -> result.completeExceptionally(Status.CANCELLED.asRuntimeException());
      work.addListener(onCancel, Runnable::run);
      try {
        startOwnerRead(
            work,
            result,
            () -> {
              requireActive(work, deadline);
              return transaction.execute(ignored -> {
                if (!TransactionSynchronizationManager.isActualTransactionActive()
                    || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
                  throw failedPrecondition("Owned writable Account source transaction required");
                }
                requireActive(work, deadline);
                boundReadTransaction(deadline);
                requireActive(work, deadline);
                T value = read.get();
                requireActive(work, deadline);
                return value;
              });
            });
        T value = result.get(deadline.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
        requireActive(work, deadline);
        return Objects.requireNonNull(
            value, "Account issuer source transaction returned no evidence");
      } catch (TimeoutException timeout) {
        throw Status.DEADLINE_EXCEEDED.asRuntimeException();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        requireActive(call, deadline);
        throw unavailable();
      } catch (ExecutionException failed) {
        requireActive(call, deadline);
        if (failed.getCause() instanceof StatusRuntimeException failure) throw failure;
        if (failed.getCause() instanceof Error error) throw error;
        throw unavailable();
      } finally {
        work.removeListener(onCancel);
      }
    } catch (StatusRuntimeException failure) {
      requireActive(call, deadline);
      throw failure;
    } catch (RuntimeException failure) {
      requireActive(call, deadline);
      throw unavailable();
    }
  }

  private static <T> void startOwnerRead(
      Context work, CompletableFuture<T> result, Supplier<T> transaction) {
    if (!SOURCE_READ_SLOTS.tryAcquire()) throw unavailable();
    try {
      Thread.ofPlatform()
          .daemon(true)
          .inheritInheritableThreadLocals(false)
          .name("account-issuer-source-read")
          .start(() -> {
            T value;
            try {
              try {
                Context previous = work.attach();
                try {
                  value = transaction.get();
                } finally {
                  work.detach(previous);
                }
              } finally {
                // Spring owns the loan until execute finishes, including late rollback/close.
                SOURCE_READ_SLOTS.release();
              }
            } catch (RuntimeException | Error failure) {
              result.completeExceptionally(failure);
              return;
            }
            result.complete(value);
          });
    } catch (RuntimeException | Error failure) {
      SOURCE_READ_SLOTS.release();
      throw failure;
    }
  }

  private static void requireActive(Context call, Deadline deadline) {
    if (deadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    if (call.isCancelled()) throw Status.CANCELLED.asRuntimeException();
  }

  private void boundReadTransaction(Deadline deadline) {
    // Stop even a statement waiting on a PostgreSQL lock, while preserving stricter settings.
    long millis =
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
        millis,
        millis,
        millis);
  }

  private AccountIssuerSourceSnapshotEvidence readCurrent(
      AccountIssuerSourceSnapshotGrpcCodec.ReadRequest request, GrpcPeerIdentity peer) {
    final AccountIssuerSourceSnapshotEvidence current;
    try {
      var source = sourceRepository.readCurrentCanonicalIssuerSource(request.issuerId());
      current = snapshotEvidence(source, request, peer);
    } catch (IllegalArgumentException | IllegalStateException invalidSource) {
      throw failedPrecondition("Account issuer source snapshot is unavailable or inconsistent");
    } catch (DataAccessException unavailable) {
      throw unavailable();
    }

    request
        .expectedSource()
        .ifPresent(expected -> {
          if (!expected.equals(current)) {
            throw failedPrecondition(
                "Account issuer source differs from the exact expected snapshot");
          }
        });
    return current;
  }

  private ExactEventReadback readSelected(ExactEventRequest request, GrpcPeerIdentity peer) {
    try {
      var readback =
          sourceRepository.readExactCanonicalIssuerEvent(
              request.scope().issuerId(),
              request.outboxSequence(),
              request.expectedEventId(),
              request.expectedEventDigest());
      return new ExactEventReadback(
          snapshotEvidence(readback.currentSnapshot(), request.scope(), peer),
          readback.selectedEvent());
    } catch (IllegalArgumentException | IllegalStateException invalidSource) {
      throw failedPrecondition("Exact Account issuer event is unavailable or inconsistent");
    } catch (DataAccessException unavailable) {
      throw unavailable();
    }
  }

  private static AccountIssuerSourceSnapshotEvidence snapshotEvidence(
      CanonicalIssuerSourceSnapshot source,
      AccountIssuerSourceSnapshotGrpcCodec.ReadRequest request,
      GrpcPeerIdentity peer) {
    IssuerGenerationProjection projection = IssuerGenerationProjection.fromSource(source);
    return new AccountIssuerSourceSnapshotEvidence(
        request.reconciliationOperationId(),
        request.targetNamespace(),
        peer.uri(),
        projection.issuerId(),
        projection.issuerAuthGeneration(),
        projection.sourceVersion(),
        projection.outboxStreamKey(),
        projection.lastAppliedSourceOutboxSequence(),
        projection.sourceEvent());
  }

  private GrpcPeerIdentity requireGameSessionPeer() {
    GrpcPeerIdentity peer = GrpcPeerIdentity.current();
    if (peer == null) {
      throw Status.UNAUTHENTICATED
          .withDescription("Verified Game Session workload identity required")
          .asRuntimeException();
    }
    if (!GrpcPeerIdentity.isValidNamespace(workloadNamespace)
        || !peer.isInNamespace(workloadNamespace)
        || !peer.isService("game-session-service")
        || SessionContext.hasAuthenticatedCallerContext()
        || !peer.uri()
            .equals("spiffe://firemud/ns/" + workloadNamespace + "/sa/game-session-service")) {
      throw Status.PERMISSION_DENIED
          .withDescription("Same-namespace Game Session workload required")
          .asRuntimeException();
    }
    return peer;
  }

  private static void rejectAmbientTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw failedPrecondition("Account issuer source read requires its own transaction");
    }
  }

  private static StatusRuntimeException failedPrecondition(String description) {
    return Status.FAILED_PRECONDITION.withDescription(description).asRuntimeException();
  }

  private static StatusRuntimeException unavailable() {
    return Status.UNAVAILABLE
        .withDescription("Account issuer source is temporarily unavailable")
        .asRuntimeException();
  }

  /** Context required by the unregistered gRPC adapter to encode the closed response. */
  public record ReadResult(
      AccountIssuerSourceSnapshotGrpcCodec.ReadRequest request,
      String authenticatedCallerWorkload,
      AccountIssuerSourceSnapshotEvidence evidence) {
    public ReadResult {
      Objects.requireNonNull(request);
      Objects.requireNonNull(authenticatedCallerWorkload);
      Objects.requireNonNull(evidence);
    }
  }

  /** Context required by the unregistered gRPC adapter to encode the historical readback. */
  public record ExactEventReadResult(
      ExactEventRequest request, String authenticatedCallerWorkload, ExactEventReadback readback) {
    public ExactEventReadResult {
      Objects.requireNonNull(request);
      Objects.requireNonNull(authenticatedCallerWorkload);
      Objects.requireNonNull(readback);
    }
  }
}
