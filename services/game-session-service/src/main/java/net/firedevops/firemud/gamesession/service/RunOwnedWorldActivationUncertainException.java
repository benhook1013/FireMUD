package net.firedevops.firemud.gamesession.service;

/** The exact World activation invocation did not return an authoritative response. */
public final class RunOwnedWorldActivationUncertainException extends IllegalStateException {
  public RunOwnedWorldActivationUncertainException(Throwable cause) {
    super("world activation authority unavailable", cause);
  }
}
