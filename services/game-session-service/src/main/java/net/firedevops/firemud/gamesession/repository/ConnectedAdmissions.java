package net.firedevops.firemud.gamesession.repository;

import java.util.Set;
import java.util.UUID;

/** The admissions whose players are connected to this process right now. */
@FunctionalInterface
public interface ConnectedAdmissions {
  Set<UUID> transitionIds();
}
