package net.firedevops.firemud.gamesession.region;

import java.util.Optional;
import net.firedevops.firemud.gamesession.v1.CommandRegion;

public interface RegionLeases {
  Optional<Lease> acquire(CommandRegion region, long epoch, long ttlMs);

  interface Lease {
    String correlation();

    /** Read back the exact token and metadata epoch. No cached proof for a dispatch. */
    boolean current();

    /** Renew on reserved transport, preserving the same token and fence. */
    boolean renew();
  }
}
