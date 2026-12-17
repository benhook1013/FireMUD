package net.firedevops.firemud.worldmanagement.tenant;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClient;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClient.HeldRecord;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.HeldInstallation;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.ProtectedInstallationSource;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.RegistryUnavailableException;

/** World runtime installation readback through the private external fixture owner lease. */
final class LocalKindProtectedInstallationSource implements ProtectedInstallationSource {
  private final RunOwnedFixtureOwnerHoldClient client;
  private final Semaphore openScope = new Semaphore(1);

  LocalKindProtectedInstallationSource(Path socket, String expectedDigest) {
    this(
        new RunOwnedFixtureOwnerHoldClient(
            socket, expectedDigest, WorldRuntimeInstallationArtifact.MAX_BYTES));
  }

  static LocalKindProtectedInstallationSource withLatePin(Path socket) {
    return new LocalKindProtectedInstallationSource(
        RunOwnedFixtureOwnerHoldClient.withLatePin(
            socket, WorldRuntimeInstallationArtifact.MAX_BYTES));
  }

  private LocalKindProtectedInstallationSource(RunOwnedFixtureOwnerHoldClient client) {
    this.client = client;
  }

  @Override
  public HeldInstallation acquireCurrent() {
    // The owner services one scope at a time; a busy read must not enter its socket queue.
    if (!openScope.tryAcquire()) {
      throw new RegistryUnavailableException("Local owner hold is busy");
    }
    boolean transferred = false;
    try {
      var hold = new WorldHold(client.acquire(), openScope);
      transferred = true;
      return hold;
    } catch (IOException failure) {
      throw unavailable("acquire", failure);
    } finally {
      if (!transferred) {
        openScope.release();
      }
    }
  }

  private static RegistryUnavailableException unavailable(String action, Exception failure) {
    var exception = new RegistryUnavailableException("Local owner hold failed to " + action);
    exception.initCause(failure);
    return exception;
  }

  private static final class WorldHold implements HeldInstallation {
    private final HeldRecord held;
    private final Semaphore openScope;
    private boolean released;

    private WorldHold(HeldRecord held, Semaphore openScope) {
      this.held = held;
      this.openScope = openScope;
    }

    private void releaseScope() {
      if (!released) {
        released = true;
        openScope.release();
      }
    }

    @Override
    public byte[] exactArtifactBytes() {
      try {
        return held.exactRecordBytes();
      } catch (IOException failure) {
        throw unavailable("read installation", failure);
      }
    }

    @Override
    public synchronized void requireCurrent() {
      try {
        held.requireCurrent();
      } catch (IOException failure) {
        releaseScope();
        throw unavailable("verify currency", failure);
      }
    }

    @Override
    public synchronized void close() {
      try {
        held.close();
      } catch (IOException failure) {
        throw unavailable("acknowledge close", failure);
      } finally {
        releaseScope();
      }
    }
  }
}
