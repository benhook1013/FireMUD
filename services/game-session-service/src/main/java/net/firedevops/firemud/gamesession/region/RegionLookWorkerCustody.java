package net.firedevops.firemud.gamesession.region;

/** Pure ownership bookkeeping for a separately admitted optional read worker. */
final class RegionLookWorkerCustody {
  private enum State {
    ADMITTED,
    RUNNING,
    RETURN_CONFIRMED,
    RETURN_UNPROVEN
  }

  private State state = State.ADMITTED;
  private boolean abandoned;
  private boolean claimed;

  /** A started worker owns cleanup even if the caller no longer wants its result. */
  synchronized boolean begin(boolean deadlineOpen) {
    if (state != State.ADMITTED) throw new IllegalStateException("Worker already started");
    state = State.RUNNING;
    return canContinue(deadlineOpen);
  }

  synchronized void abandon() {
    abandoned = true;
  }

  /** Check the actual deadline before starting work, including after acquiring a resource. */
  synchronized boolean canContinue(boolean deadlineOpen) {
    if (!deadlineOpen) abandon();
    return state == State.RUNNING && !abandoned;
  }

  /** Only the owner that knows no worker started may release this admission. */
  synchronized boolean workerNotStarted() {
    if (state != State.ADMITTED) return false;
    abandon();
    state = State.RETURN_CONFIRMED;
    return true;
  }

  /** True once, and only after the worker has finished with confirmed resource return. */
  synchronized boolean workerFinished(boolean returnConfirmed) {
    if (state != State.RUNNING) return false;
    state = returnConfirmed ? State.RETURN_CONFIRMED : State.RETURN_UNPROVEN;
    return returnConfirmed;
  }

  /** Claim an on-time, completed result for publication, once. */
  synchronized boolean claimResult(boolean deadlineOpen) {
    if (!deadlineOpen) abandon();
    if (state != State.RETURN_CONFIRMED || abandoned || claimed) return false;
    claimed = true;
    return true;
  }
}
