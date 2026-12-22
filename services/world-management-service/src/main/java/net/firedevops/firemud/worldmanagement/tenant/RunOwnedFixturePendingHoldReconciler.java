package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.HoldIdentity;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialAdmissionHoldRepository.FixturePendingPage;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Cycles bounded World fixture pages, leaving unconfirmed holds intact for the next pass. */
public final class RunOwnedFixturePendingHoldReconciler {
  private static final org.slf4j.Logger LOGGER =
      LoggerFactory.getLogger(RunOwnedFixturePendingHoldReconciler.class);

  private final Function<UUID, FixturePendingPage> readPage;
  private final Function<HoldIdentity, GameSessionCanonicalInitialAdmissionOwnerProof> settle;
  private final Consumer<String> countOverdueObservation;
  private UUID after;

  public RunOwnedFixturePendingHoldReconciler(
      Function<UUID, FixturePendingPage> readPage, Consumer<HoldIdentity> settle) {
    this(
        readPage,
        hold -> {
          settle.accept(hold);
          return null;
        },
        null);
    Objects.requireNonNull(settle);
  }

  public RunOwnedFixturePendingHoldReconciler(
      Function<UUID, FixturePendingPage> readPage,
      Function<HoldIdentity, GameSessionCanonicalInitialAdmissionOwnerProof> settle,
      MeterRegistry meters) {
    this.readPage = Objects.requireNonNull(readPage);
    this.settle = Objects.requireNonNull(settle);
    this.countOverdueObservation =
        meters == null
            ? null
            : code ->
                meters
                    .counter(
                        "world_initial_admission_bind_overdue_observations_total",
                        "error_code",
                        code)
                    .increment();
  }

  @Scheduled(fixedDelay = 5000)
  public void reconcile() {
    var page = readPage.apply(after);
    for (var hold : page.holds()) {
      String code = "other";
      try {
        var proof = settle.apply(hold);
        code =
            proof == null
                ? "GS_OWNER_PROOF_MISSING"
                : switch (proof.outcome()) {
                  case PENDING -> "GS_OWNER_PENDING";
                  case COMMITTED, ABORTED -> "none";
                };
      } catch (StatusRuntimeException ownerReadFailure) {
        if (ownerReadFailure.getStatus().getCode() == Status.Code.UNAVAILABLE) {
          code = "GS_OWNER_READ_UNAVAILABLE";
        } else if (ownerReadFailure.getStatus().getCode() == Status.Code.NOT_FOUND) {
          code = "GS_OWNER_NOT_FOUND";
        } else if (ownerReadFailure.getStatus().getCode() == Status.Code.DEADLINE_EXCEEDED) {
          code = "GS_OWNER_READ_FAILED";
        }
        logUnconfirmed(hold, ownerReadFailure);
        // Any unconfirmed owner read leaves the durable hold pending.
      } catch (RuntimeException unavailableOrUnconfirmed) {
        logUnconfirmed(hold, unavailableOrUnconfirmed);
        // Uncertain observations cannot authorize a write; revisit on the next scan.
      } finally {
        if (countOverdueObservation != null && page.overdue().contains(hold.holdId())) {
          countOverdueObservation.accept(code);
          LOGGER.warn(
              "Initial admission bind hold exceeded its diagnostic age holdId={} tenantId={} gameInstanceId={} errorCode={}",
              hold.holdId(),
              hold.request().canonicalTenantId(),
              hold.request().canonicalGameInstanceId(),
              code);
        }
      }
    }
    after = page.nextAfter();
  }

  private static void logUnconfirmed(HoldIdentity hold, RuntimeException failure) {
    String failureClass = failure.getClass().getSimpleName();
    if (failureClass.isEmpty() || failureClass.length() > 80) {
      failureClass = "RuntimeException";
    }
    LOGGER.warn(
        "Fixture initial admission bind settlement remains unconfirmed holdId={} failureClass={}",
        hold.holdId(),
        failureClass);
  }
}
