package net.firedevops.firemud.gamesession.region;

import io.grpc.Status;
import java.sql.Connection;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import net.firedevops.firemud.gamesession.repository.RegionalReadReturnUnproven;
import org.jooq.ConnectionProvider;

/** One same-worker snapshot loan. A confirmed provider return is the physical cleanup receipt. */
final class RegionLookSnapshotLoan {
  private boolean started;
  private boolean returnConfirmed = true;

  <T> T read(
      ConnectionProvider provider, BooleanSupplier stillWanted, Function<Connection, T> snapshot) {
    if (started) throw new IllegalStateException("Arrival snapshot already started");
    started = true;
    if (!stillWanted.getAsBoolean()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();

    Connection connection;
    try {
      // An ordinary acquisition failure transfers no loan to this caller.
      connection = provider.acquire();
    } catch (RegionalReadReturnUnproven unproven) {
      returnConfirmed = false;
      throw unproven;
    }
    if (connection == null) throw Status.UNAVAILABLE.asRuntimeException();
    returnConfirmed = false;
    Throwable failed = null;
    try {
      if (!stillWanted.getAsBoolean()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
      return snapshot.apply(connection);
    } catch (RuntimeException | Error failure) {
      failed = failure;
      throw failure;
    } finally {
      try {
        provider.release(connection);
        returnConfirmed = true;
      } catch (RuntimeException | Error returnFailure) {
        if (failed != null && failed != returnFailure) {
          failed.addSuppressed(returnFailure);
        } else {
          throw returnFailure;
        }
      }
    }
  }

  boolean returnConfirmed() {
    return returnConfirmed;
  }
}
