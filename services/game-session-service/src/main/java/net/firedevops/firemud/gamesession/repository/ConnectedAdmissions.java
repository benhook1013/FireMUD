package net.firedevops.firemud.gamesession.repository;

import java.util.UUID;

/** The admissions whose players are connected to this process right now. */
@FunctionalInterface
public interface ConnectedAdmissions {
  boolean isConnected(UUID transitionId);
}
