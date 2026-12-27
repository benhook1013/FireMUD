package net.firedevops.firemud.gamesession.region;

import io.grpc.Status;
import io.micrometer.core.instrument.Metrics;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One failure episode. Admission reads only whether to refuse steps. No sleeping worker. */
final class RegionBackoff {
  private static final Logger LOG = LoggerFactory.getLogger(RegionBackoff.class);
  private static final long REPORT_NANOS = TimeUnit.SECONDS.toNanos(60);
  private final String regionId;
  private final int alertAfter;
  private int attempts;
  private String operation;
  private long since;
  private long reported;
  private boolean behind;

  RegionBackoff(CommandRegion region, int alertAfter) {
    regionId = region.getRegionId();
    this.alertAfter = alertAfter;
  }

  synchronized boolean waiting() {
    return attempts > 0;
  }

  /** Enough failures in a row to be an outage rather than one unlucky call, or ticks run late. */
  synchronized boolean refusing() {
    return behind || attempts >= alertAfter;
  }

  synchronized void behind(boolean late) {
    behind = late;
  }

  static long delayMs(int attempts) {
    return Math.min(5000L, 250L << Math.min(5, attempts - 1));
  }

  long failed(long now, String phase, Throwable failure) {
    return failed(now, phase, failure, 0);
  }

  synchronized long failed(long now, String phase, Throwable failure, int durableAttempts) {
    if (attempts == 0) {
      operation = phase;
      since = reported = now;
    }
    var code = Status.fromThrowable(failure).getCode();
    var sqlState = CommandSql.sqlState(failure);
    boolean alerted = attempts >= alertAfter;
    if (attempts < Integer.MAX_VALUE) attempts++;
    attempts = Math.max(attempts, durableAttempts);
    if (!alerted && attempts >= alertAfter) {
      LOG.warn(
          "Region {} waiting for {} after {} attempts ({}, SQLSTATE {})",
          regionId,
          operation,
          attempts,
          code,
          sqlState,
          failure);
      count("waiting");
    } else if (attempts == 1) {
      LOG.warn(
          "Region {} will retry {} ({}, SQLSTATE {})", regionId, phase, code, sqlState, failure);
    }
    // An alert can watch this count. It rises once a minute for as long as the failures last.
    if (now - reported >= REPORT_NANOS) {
      reported = now;
      LOG.error(
          "Region {} still cannot complete {} after {} attempts in {} s ({}, SQLSTATE {})",
          regionId,
          operation,
          attempts,
          TimeUnit.NANOSECONDS.toSeconds(now - since),
          code,
          sqlState,
          failure);
      count("stuck");
    }
    return now + TimeUnit.MILLISECONDS.toNanos(delayMs(attempts));
  }

  synchronized void recovered(long now) {
    if (attempts >= alertAfter) {
      LOG.info(
          "Region {} resumed {} after {} ms",
          regionId,
          operation,
          TimeUnit.NANOSECONDS.toMillis(now - since));
      count("recovered");
    }
    attempts = 0;
  }

  private void count(String event) {
    Metrics.counter("firemud.regions.retry", "phase", operation, "event", event).increment();
  }
}
