package net.firedevops.firemud.worldmanagement.tenant;

import java.io.IOException;
import java.nio.file.Path;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClient;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClient.HeldRecord;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.HeldInstallation;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.ProtectedInstallationSource;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.RegistryUnavailableException;

/** World runtime installation readback through the private external fixture owner lease. */
final class LocalKindProtectedInstallationSource implements ProtectedInstallationSource {
  private final RunOwnedFixtureOwnerHoldClient client;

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
    try {
      return new WorldHold(client.acquire());
    } catch (IOException failure) {
      throw unavailable("acquire", failure);
    }
  }

  private static RegistryUnavailableException unavailable(String action, Exception failure) {
    var exception = new RegistryUnavailableException("Local owner hold failed to " + action);
    exception.initCause(failure);
    return exception;
  }

  private record WorldHold(HeldRecord held) implements HeldInstallation {
    @Override
    public byte[] exactArtifactBytes() {
      try {
        return held.exactRecordBytes();
      } catch (IOException failure) {
        throw unavailable("read installation", failure);
      }
    }

    @Override
    public void requireCurrent() {
      try {
        held.requireCurrent();
      } catch (IOException failure) {
        throw unavailable("verify currency", failure);
      }
    }

    @Override
    public void close() {
      try {
        held.close();
      } catch (IOException failure) {
        throw unavailable("acknowledge close", failure);
      }
    }
  }
}
