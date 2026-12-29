package net.firedevops.firemud.gamesession.service;

/** Deduplicates disconnect hints so late or repeated bridge notices can be ignored safely. */
public interface DisconnectDeduplicationService {
  /** Returns false only for a confirmed duplicate or older sequence. */
  boolean shouldProcess(String proxyConnectionId, long disconnectSequence);

  final class Unavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public Unavailable(Throwable cause) {
      super("Disconnect deduplication unavailable", cause);
    }
  }
}
