package net.firedevops.firemud.gamesession.service;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs(OS.LINUX)
class KindInitialGameplayLoginCoordinationQualificationTest {
  private static final String SCOPE = InitialGameplayLoginContextRedisKeys.FAMILY_SCOPE;
  private static final String BINDING = "protected-redis-123";
  private static final String RUN = "kind-play-uuid";
  private static final String OWNER_JSON =
      """
      {"schema":"firemud-kind-initial-login-coordination-hold/v1","runId":"kind-play-uuid",
      "protectedBindingId":"protected-redis-123","familyScope":"session:game:initial-context:v1:",
      "fence":273}
      """;

  @TempDir Path directory;

  @Test
  void holdsTheExternalScopeThroughCurrentnessAndSlowAcknowledgedClose() throws Exception {
    try (var server = owner(OWNER_JSON);
        var executor = Executors.newSingleThreadExecutor()) {
      var transcript =
          executor.submit(() -> {
            try (var peer = server.accept();
                var input =
                    new BufferedReader(
                        new InputStreamReader(Channels.newInputStream(peer), US_ASCII));
                var output = Channels.newOutputStream(peer)) {
              assertThat(input.readLine()).isEqualTo("ACQUIRE");
              publish(output, OWNER_JSON);
              answer(output, "OK " + readScopedCommand(input, "CURRENT"));
              answer(output, "OK " + readScopedCommand(input, "CURRENT"));
              String close = readScopedCommand(input, "CLOSE");
              // The two-CPU installed owner took over five seconds for this last readback.
              TimeUnit.MILLISECONDS.sleep(5_300);
              answer(output, "OK " + close);
              return true;
            }
          });
      try {
        try (var lease = client().acquire(SCOPE, BINDING).orElseThrow()) {
          assertThat(lease.scope()).isEqualTo(SCOPE);
          assertThat(lease.protectedBindingId()).isEqualTo(BINDING);
          assertThat(lease.fence()).isEqualTo(273);
          lease.requireCurrent();
        }
        assertThat(transcript.get(10, TimeUnit.SECONDS)).isTrue();
      } finally {
        transcript.cancel(true);
      }
    }
  }

  @Test
  void refusesOtherCallerScopesBeforeOpeningAnOwnerSocket() {
    assertThat(client().acquire("session:some-family:", BINDING)).isEmpty();
    assertThat(client().acquire(SCOPE, "a-different-binding")).isEmpty();
  }

  @Test
  void refusesAnAuthenticRecordThatDescribesAnotherRun() throws Exception {
    String other = OWNER_JSON.replace(RUN, "other-kind-run");
    try (var server = owner(other);
        var executor = Executors.newSingleThreadExecutor()) {
      var transcript =
          executor.submit(() -> {
            try (var peer = server.accept();
                var input =
                    new BufferedReader(
                        new InputStreamReader(Channels.newInputStream(peer), US_ASCII));
                var output = Channels.newOutputStream(peer)) {
              assertThat(input.readLine()).isEqualTo("ACQUIRE");
              publish(output, other);
              answer(output, "OK " + readScopedCommand(input, "CLOSE"));
              return true;
            }
          });
      try {
        assertThat(client().acquire(SCOPE, BINDING)).isEmpty();
        assertThat(transcript.get(10, TimeUnit.SECONDS)).isTrue();
      } finally {
        transcript.cancel(true);
      }
    }
  }

  @Test
  void losingTheIndependentOwnerInvalidatesTheAcquiredScope() throws Exception {
    try (var server = owner(OWNER_JSON);
        var executor = Executors.newSingleThreadExecutor()) {
      var transcript =
          executor.submit(() -> {
            try (var peer = server.accept();
                var input =
                    new BufferedReader(
                        new InputStreamReader(Channels.newInputStream(peer), US_ASCII));
                var output = Channels.newOutputStream(peer)) {
              assertThat(input.readLine()).isEqualTo("ACQUIRE");
              publish(output, OWNER_JSON);
              answer(output, "OK " + readScopedCommand(input, "CURRENT"));
              readScopedCommand(input, "CURRENT");
              answer(output, "UNAVAILABLE");
              assertThat(input.readLine()).isNull();
              return true;
            }
          });
      try {
        try (var lease = client().acquire(SCOPE, BINDING).orElseThrow()) {
          assertThatThrownBy(lease::requireCurrent).isInstanceOf(IllegalStateException.class);
        }
        assertThat(transcript.get(10, TimeUnit.SECONDS)).isTrue();
      } finally {
        transcript.cancel(true);
      }
    }
  }

  private KindInitialGameplayLoginCoordinationQualification client() {
    return new KindInitialGameplayLoginCoordinationQualification(
        directory.resolve("coordination.sock"), RUN, BINDING);
  }

  private ServerSocketChannel owner(String exactBytes) throws Exception {
    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
    Path marker = directory.resolve("expected-digest");
    String digest =
        HexFormat.of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(exactBytes.getBytes(US_ASCII)));
    Files.writeString(marker, "sha256:" + digest + "\n");
    Files.setPosixFilePermissions(marker, PosixFilePermissions.fromString("r--------"));
    return ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        .bind(UnixDomainSocketAddress.of(directory.resolve("coordination.sock")));
  }

  private static void publish(OutputStream output, String json) throws Exception {
    byte[] exact = json.getBytes(US_ASCII);
    answer(output, "OK " + exact.length);
    output.write(exact);
    output.flush();
  }

  private static String readScopedCommand(BufferedReader input, String command) throws Exception {
    String line = input.readLine();
    assertThat(line).matches(command + " [0-9a-f]{32}");
    return line;
  }

  private static void answer(OutputStream output, String line) throws Exception {
    output.write((line + "\n").getBytes(US_ASCII));
    output.flush();
  }
}
