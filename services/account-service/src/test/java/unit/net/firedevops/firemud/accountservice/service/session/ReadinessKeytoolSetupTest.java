package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ReadinessKeytoolSetupTest {
  @Test
  void preservesTheOriginalTimeoutWhenMockCleanupAlsoTimesOut() throws InterruptedException {
    var process = mock(Process.class);
    when(process.waitFor(20, TimeUnit.SECONDS)).thenReturn(false);
    when(process.isAlive()).thenReturn(true);
    when(process.waitFor(5, TimeUnit.SECONDS)).thenReturn(false);

    var failure =
        assertThrows(
            AssertionError.class, () -> ReadinessKeytoolSetup.await(process, () -> "unused"));

    assertThat(failure).hasMessageContaining("readiness keytool must finish within 20 seconds");
    assertThat(failure.getSuppressed()).hasSize(1);
    assertThat(failure.getSuppressed()[0])
        .hasMessageContaining("readiness keytool must stop after forced termination");
    verify(process).destroyForcibly();
  }

  @Test
  void reportsTheMockCleanupFailureAloneWhenSetupSucceeds() throws InterruptedException {
    var process = mock(Process.class);
    when(process.waitFor(20, TimeUnit.SECONDS)).thenReturn(true);
    when(process.isAlive()).thenReturn(true);
    when(process.waitFor(5, TimeUnit.SECONDS)).thenReturn(false);

    var failure =
        assertThrows(
            AssertionError.class, () -> ReadinessKeytoolSetup.await(process, () -> "unused"));

    assertThat(failure)
        .hasMessageContaining("readiness keytool must stop after forced termination");
    assertThat(failure.getSuppressed()).isEmpty();
  }

  @Test
  void restoresTheInterruptWithoutReplacingTheOriginalFailure() throws InterruptedException {
    var process = mock(Process.class);
    var interrupted = new InterruptedException("mock cleanup interrupted");
    when(process.waitFor(20, TimeUnit.SECONDS)).thenReturn(false);
    when(process.isAlive()).thenReturn(true);
    when(process.waitFor(5, TimeUnit.SECONDS)).thenThrow(interrupted);

    try {
      var failure =
          assertThrows(
              AssertionError.class, () -> ReadinessKeytoolSetup.await(process, () -> "unused"));

      assertThat(failure).hasMessageContaining("readiness keytool must finish within 20 seconds");
      assertThat(failure.getSuppressed()).containsExactly(interrupted);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }
}
