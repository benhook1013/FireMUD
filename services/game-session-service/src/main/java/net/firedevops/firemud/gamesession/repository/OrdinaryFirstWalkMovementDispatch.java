package net.firedevops.firemud.gamesession.repository;

import io.grpc.ServerServiceDefinition;
import java.util.Objects;

/** World's movement dispatch callback, answered by the same owner that executes the moves. */
public final class OrdinaryFirstWalkMovementDispatch {
  private final ServerServiceDefinition service;

  OrdinaryFirstWalkMovementDispatch(ServerServiceDefinition service) {
    this.service = Objects.requireNonNull(service);
  }

  public ServerServiceDefinition service() {
    return service;
  }
}
