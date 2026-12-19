package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.concurrent.Semaphore;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.RegistryUnavailableException;
import org.junit.jupiter.api.Test;

class LocalKindProtectedInstallationSourceBusyTest {
  @Test
  void aBusySourceRefusesBeforeSocketValidationOrConnection() throws ReflectiveOperationException {
    var unusedPath = Path.of("").toAbsolutePath().normalize().resolve("unused-owner-socket");
    var source = new LocalKindProtectedInstallationSource(unusedPath, "sha256:" + "0".repeat(64));
    var permitField = LocalKindProtectedInstallationSource.class.getDeclaredField("openScope");
    assertThat(permitField.trySetAccessible()).isTrue();
    var permit = (Semaphore) permitField.get(source);

    // Occupy only the in-process permit; there is no live hold, socket, or owner.
    assertThat(permit.tryAcquire()).isTrue();
    try {
      assertThatThrownBy(source::acquireCurrent)
          .isInstanceOf(RegistryUnavailableException.class)
          .hasMessage("Local owner hold is busy");
      assertThat(permit.availablePermits()).isZero();
    } finally {
      permit.release();
    }
  }
}
