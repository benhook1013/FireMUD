package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

final class ReadinessKeytoolSetup {
  private ReadinessKeytoolSetup() {}

  @FunctionalInterface
  interface Diagnostic {
    String describe() throws IOException;
  }

  static void await(Process process, Diagnostic diagnostic)
      throws IOException, InterruptedException {
    Throwable primary = null;
    try {
      assertThat(process.waitFor(20, TimeUnit.SECONDS))
          .describedAs("readiness keytool must finish within 20 seconds")
          .isTrue();
      if (process.exitValue() != 0) {
        assertThat(process.exitValue())
            .describedAs("readiness keytool setup: %s", diagnostic.describe())
            .isZero();
      }
    } catch (IOException | InterruptedException | RuntimeException | AssertionError failure) {
      primary = failure;
      if (failure instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw failure;
    } finally {
      try {
        if (process.isAlive()) {
          process.destroyForcibly();
          if (!Thread.currentThread().isInterrupted()) {
            assertThat(process.waitFor(5, TimeUnit.SECONDS))
                .describedAs("readiness keytool must stop after forced termination")
                .isTrue();
          }
        }
      } catch (InterruptedException | RuntimeException | AssertionError cleanup) {
        if (cleanup instanceof InterruptedException) {
          Thread.currentThread().interrupt();
        }
        if (primary == null) {
          throw cleanup;
        }
        if (primary != cleanup) {
          primary.addSuppressed(cleanup);
        }
      }
    }
  }
}
