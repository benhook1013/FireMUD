package net.firedevops.firemud.accountservice.service.session;

/** Starts the ordinary Account signer from mounted material; the login owner implements it. */
@FunctionalInterface
public interface AccountOrdinarySignerStarter {
  Handle start(LoadedSignerMaterial material);

  /** A started signer. It may sign only while {@link #active()}. */
  interface Handle extends AutoCloseable {
    boolean active();

    @Override
    void close();
  }
}
