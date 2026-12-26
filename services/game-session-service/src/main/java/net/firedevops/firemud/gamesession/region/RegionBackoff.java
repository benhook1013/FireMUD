package net.firedevops.firemud.gamesession.region;

import io.grpc.Status;
import io.micrometer.core.instrument.Metrics;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One failure episode, shared with admission only for its waiting flag. No sleeping worker. */
final class RegionBackoff {
  private static final Logger LOG = LoggerFactory.getLogger(RegionBackoff.class);
  private final String regionId;
  private final int alertAfter;
  private int attempts;
  private String operation;
  private long since;

  RegionBackoff(CommandRegion region, int alertAfter) {
    regionId = region.getRegionId();
    this.alertAfter = alertAfter;
  }

  synchronized boolean waiting() {
    return attempts > 0;
  }

  static long delayMs(int attempts) {
    return Math.min(5000L, 250L << Math.min(5, attempts - 1));
  }

  long failed(long now, String phase, Status.Code code) {
    return failed(now, phase, code, 0);
  }

  synchronized long failed(long now, String phase, Status.Code code, int durableAttempts) {
    if (attempts == 0) {
      operation = phase;
      since = now;
    }
    boolean alerted = attempts >= alertAfter;
    if (attempts < Integer.MAX_VALUE) attempts++;
    attempts = Math.max(attempts, durableAttempts);
    if (!alerted && attempts >= alertAfter) {
      LOG.warn(
          "Region {} waiting for {} after {} attempts ({})", regionId, operation, attempts, code);
      count("waiting");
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
