package net.firedevops.firemud.gamesession.repository;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.grpc.Deadline;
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
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClient.HeldRecord;
import net.firedevops.firemud.gamesession.repository.RunOwnedIssuerBootstrap.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@EnabledOnOs(OS.LINUX)
class InstalledIssuerCoordinationPublisherTest {
  private static final String RUN = "issuer-kind-run";
  private static final String ISSUER = "firemud-account-service";
  private static final String CAPABILITY = "a".repeat(64);
  private static final String LAYOUT = "b".repeat(64);
  private static final String ACL_DIGEST = "sha256:" + "c".repeat(64);
  private static final String CONFIG_DIGEST = "sha256:" + "d".repeat(64);
  private static final String ATTESTATION_DIGEST = "sha256:" + "e".repeat(64);
  private static final String LUA_DIGEST = "sha256:" + "f".repeat(64);
  private static final Scope SCOPE =
      new Scope(RUN, RUN, "dev", ISSUER, CAPABILITY, UUID.randomUUID());
  private static final String RECORD =
      """
      {
        "schema":"firemud-kind-issuer-coordination-hold/v1",
        "runId":"%s","namespace":"dev","issuerId":"%s",
        "capabilitySha256":"%s","authorizedLayoutSha256":"%s",
        "attestorBinding":"kind-owner/issuer",
        "acceptedAttestationDigest":"%s",
        "coordOpsRoAclDigest":"%s","coordRedisConfigObservedDigest":"%s",
        "targetDeploymentEvidence":{
          "deploymentIdentity":"kind-coordination","deploymentGeneration":"generation-1",
          "canonicalNodeSet":["pod-id-1","pod-id-2"],"redisBuildIdentity":"redis-build-id",
          "luaScriptRegistryVersion":"registry-1","luaScriptRegistryDigest":"%s",
          "startupState":"running","bootGeneration":"boot-1","startupGeneration":"startup-1",
          "storageGeneration":"storage-1","aofGeneration":"aof-1"
        }
      }
      """
          .replace("\n", "%n")
          .formatted(
              RUN,
              ISSUER,
              CAPABILITY,
              LAYOUT,
              ATTESTATION_DIGEST,
              ACL_DIGEST,
              CONFIG_DIGEST,
              LUA_DIGEST);

  @TempDir Path directory;

  @Test
  void currentExchangeReceivesOnlyTheRemainingCallerBudget() throws Exception {
    var hold = mock(HeldRecord.class);
    var elapsed = new AtomicLong();
    var deadline = Deadline.after(5, TimeUnit.SECONDS, ticker(elapsed));
    elapsed.set(TimeUnit.SECONDS.toNanos(2));

    InstalledIssuerCoordinationPublisher.requireCurrentWithin(hold, deadline);

    verify(hold).requireCurrent(Duration.ofSeconds(3));
  }

  @Test
  void refusesExpiredEvidenceEvenWhenTheOwnerAcknowledgesCurrent() throws Exception {
    var hold = mock(HeldRecord.class);
    var elapsed = new AtomicLong();
    var deadline = Deadline.after(5, TimeUnit.SECONDS, ticker(elapsed));
    elapsed.set(TimeUnit.SECONDS.toNanos(2));
    doAnswer(
            invocation -> {
              elapsed.set(TimeUnit.SECONDS.toNanos(6));
              return null;
            })
        .when(hold)
        .requireCurrent(Duration.ofSeconds(3));

    assertThatThrownBy(
            () -> InstalledIssuerCoordinationPublisher.requireCurrentWithin(hold, deadline))
        .isInstanceOf(IllegalStateException.class);
    verify(hold).requireCurrent(Duration.ofSeconds(3));

    var expired = mock(HeldRecord.class);
    assertThatThrownBy(
            () -> InstalledIssuerCoordinationPublisher.requireCurrentWithin(expired, deadline))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(expired);
  }

  private static Deadline.Ticker ticker(AtomicLong elapsed) {
    return new Deadline.Ticker() {
      @Override
      public long nanoTime() {
        return elapsed.get();
      }
    };
  }

  @Test
  void returnsOnlyPinnedTypedEvidenceWithOnlineCurrentAndCloseAcknowledgements() throws Exception {
    var redis = mock(PinnedRedisClient.class);
    byte[] canonical = Rfc8785CanonicalJson.canonicalizeStrictUtf8(RECORD);
    withOwner(
        canonical,
        (input, output) -> {
          acknowledge(input, output, "CURRENT");
          acknowledge(input, output, "CURRENT");
          acknowledge(input, output, "CURRENT");
          acknowledge(input, output, "CURRENT");
          acknowledge(input, output, "CLOSE");
        },
        () -> {
          var publisher = new InstalledIssuerCoordinationPublisher(socket(), redis);
          try (var hold = publisher.holdCoordination(SCOPE, "sha256:" + LAYOUT)) {
            assertThat(hold.writer()).isSameAs(redis);
            assertThatThrownBy(() -> hold.readCurrent("other-issuer", deadline()))
                .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> hold.readCurrent(ISSUER, Deadline.after(-1, TimeUnit.SECONDS)))
                .isInstanceOf(IllegalStateException.class);
            var incarnation = hold.readCurrent(ISSUER, deadline());
            assertThat(incarnation.attestorBinding()).isEqualTo("kind-owner/issuer");
            assertThat(incarnation.acceptedAttestationDigest()).isEqualTo(ATTESTATION_DIGEST);
            assertThat(incarnation.coordOpsRoAclDigest()).isEqualTo(ACL_DIGEST);
            assertThat(incarnation.coordRedisConfigObservedDigest()).isEqualTo(CONFIG_DIGEST);
            assertThat(incarnation.targetDeploymentEvidence().canonicalNodeSet())
                .containsExactly("pod-id-1", "pod-id-2");
            assertThat(incarnation.targetDeploymentEvidence().luaScriptRegistryDigest())
                .isEqualTo(LUA_DIGEST);
          }
        });
  }

  @ParameterizedTest
  @MethodSource("invalidRecords")
  void refusesPinnedBytesWithoutAnExactIssuerAndLayoutContract(byte[] invalid) throws Exception {
    withOwner(
        invalid,
        (input, output) -> acknowledge(input, output, "CLOSE"),
        () ->
            assertThatThrownBy(() -> publisher().holdCoordination(SCOPE, "sha256:" + LAYOUT))
                .isInstanceOf(IllegalStateException.class));
  }

  static Stream<byte[]> invalidRecords() throws Exception {
    return Stream.of(
        RECORD.getBytes(US_ASCII),
        RECORD.replace(RUN, "another-run").getBytes(US_ASCII),
        Rfc8785CanonicalJson.canonicalizeStrictUtf8(RECORD.replace(RUN, "another-run")),
        Rfc8785CanonicalJson.canonicalizeStrictUtf8(RECORD.replace("\"dev\"", "\"test\"")),
        Rfc8785CanonicalJson.canonicalizeStrictUtf8(RECORD.replace(ISSUER, "another-issuer")),
        Rfc8785CanonicalJson.canonicalizeStrictUtf8(RECORD.replace(CAPABILITY, "1".repeat(64))),
        Rfc8785CanonicalJson.canonicalizeStrictUtf8(RECORD.replace(LAYOUT, "2".repeat(64))),
        Rfc8785CanonicalJson.canonicalizeStrictUtf8(RECORD.replace(ATTESTATION_DIGEST, "a-run-id")),
        Rfc8785CanonicalJson.canonicalizeStrictUtf8(
            RECORD.replace("\"aofGeneration\":\"aof-1\"", "\"unrecognized\":\"aof-1\"")),
        Rfc8785CanonicalJson.canonicalizeStrictUtf8(
            RECORD.replace("\"pod-id-1\",\"pod-id-2\"", "\"pod-id-2\",\"pod-id-1\"")),
        Rfc8785CanonicalJson.canonicalizeStrictUtf8(
            RECORD.replace("\"pod-id-1\",\"pod-id-2\"", "\"pod-id-1\",\"pod-id-1\"")),
        RECORD.replace("\"runId\":", "\"runId\":\"duplicate\",\"runId\":").getBytes(US_ASCII));
  }

  @Test
  void ownerRefusalBeforeCloseInvalidatesTheLease() throws Exception {
    withOwner(
        Rfc8785CanonicalJson.canonicalizeStrictUtf8(RECORD),
        (input, output) -> {
          acknowledge(input, output, "CURRENT");
          assertThat(input.readLine()).matches("CURRENT [0-9a-f]{32}");
          answer(output, "UNAVAILABLE");
          assertThat(input.readLine()).isNull();
        },
        () -> {
          var hold = publisher().holdCoordination(SCOPE, "sha256:" + LAYOUT);
          assertThatThrownBy(hold::close).isInstanceOf(IllegalStateException.class);
          assertThatThrownBy(() -> hold.readCurrent(ISSUER, deadline()))
              .isInstanceOf(IllegalStateException.class);
        });
  }

  @Test
  void missingOwnerRefusesWithoutExposingRedisWriter() {
    assertThatThrownBy(() -> publisher().holdCoordination(SCOPE, "sha256:" + LAYOUT))
        .isInstanceOf(IllegalStateException.class);
  }

  private InstalledIssuerCoordinationPublisher publisher() {
    return new InstalledIssuerCoordinationPublisher(socket(), mock(PinnedRedisClient.class));
  }

  private Path socket() {
    return directory.resolve("issuer.sock");
  }

  private static Deadline deadline() {
    return Deadline.after(10, TimeUnit.SECONDS);
  }

  private void withOwner(byte[] bytes, Transcript transcript, ClientAction action)
      throws Exception {
    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
    Path marker = directory.resolve("expected-digest");
    Files.writeString(marker, CanonicalGameplayIssuerMemberV2Codec.sha256(bytes) + "\n");
    Files.setPosixFilePermissions(marker, PosixFilePermissions.fromString("r--------"));
    try (var server =
            ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                .bind(UnixDomainSocketAddress.of(socket()));
        var executor = Executors.newSingleThreadExecutor()) {
      var finished =
          executor.submit(() -> {
            try (var peer = server.accept();
                var input =
                    new BufferedReader(
                        new InputStreamReader(Channels.newInputStream(peer), US_ASCII));
                var output = Channels.newOutputStream(peer)) {
              assertThat(input.readLine()).isEqualTo("ACQUIRE");
              answer(output, "OK " + bytes.length);
              output.write(bytes);
              output.flush();
              transcript.read(input, output);
              return true;
            }
          });
      try {
        action.run();
        assertThat(finished.get(10, TimeUnit.SECONDS)).isTrue();
      } finally {
        finished.cancel(true);
      }
    }
  }

  private static void acknowledge(BufferedReader input, OutputStream output, String verb)
      throws Exception {
    String challenge = input.readLine();
    assertThat(challenge).matches(verb + " [0-9a-f]{32}");
    answer(output, "OK " + challenge);
  }

  private static void answer(OutputStream output, String line) throws Exception {
    output.write((line + "\n").getBytes(US_ASCII));
    output.flush();
  }

  @FunctionalInterface
  private interface Transcript {
    void read(BufferedReader input, OutputStream output) throws Exception;
  }

  @FunctionalInterface
  private interface ClientAction {
    void run();
  }
}
