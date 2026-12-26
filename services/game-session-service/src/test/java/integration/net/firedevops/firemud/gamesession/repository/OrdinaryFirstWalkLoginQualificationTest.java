package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.grpc.Deadline;
import io.lettuce.core.RedisURI;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.common.world.FirstWalkIssuerCohortSourceCodec;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkIssuerCurrentness.Current;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** World's registration is controlled; the storage digest is the one the issuer anchor uses. */
class OrdinaryFirstWalkLoginQualificationTest {
  private static final String SCOPE = "session:initial-context:global";
  @TempDir Path directory;
  private OrdinaryFirstWalkCohortTestFixture world;
  private Identity current;
  private boolean liveFieldsMatch = true;

  @BeforeEach
  void register() throws Exception {
    world = new OrdinaryFirstWalkCohortTestFixture(directory);
    current = world.register(serverInfo("a"));
  }

  @Test
  void aLeaseLastsExactlyAsLongAsItsRegistration() {
    var lease = qualification(binding()).acquire(SCOPE, binding()).orElseThrow();
    assertThat(lease.scope()).isEqualTo(SCOPE);
    assertThat(lease.protectedBindingId()).isEqualTo(binding());
    assertThat(lease.fence()).isEqualTo(current.revision());
    lease.requireCurrent();

    liveFieldsMatch = false;
    assertThatThrownBy(lease::requireCurrent).isInstanceOf(IllegalStateException.class);
    liveFieldsMatch = true;
    current = world.register(serverInfo("b"));
    assertThatThrownBy(lease::requireCurrent).isInstanceOf(IllegalStateException.class);

    var next = qualification(binding()).acquire(SCOPE, binding()).orElseThrow();
    assertThat(next.fence()).isGreaterThan(lease.fence());
    next.close();
    assertThatThrownBy(next::requireCurrent).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void anotherBindingOrOtherStorageGetsNoLease() {
    var other = "sha256:" + "0".repeat(64);
    assertThat(qualification(binding()).acquire(SCOPE, other)).isEmpty();
    assertThat(qualification(other).acquire(SCOPE, other)).isEmpty();
  }

  @Test
  void aRedisThatNeverAnswersTheHandshakeCannotOutlastTheCaller() throws Exception {
    try (var silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      var uri =
          RedisURI.Builder.redis(silent.getInetAddress().getHostAddress(), silent.getLocalPort())
              .withTimeout(Duration.ofSeconds(30))
              .build();
      var redis = PinnedRedisClient.create(uri);
      try {
        var currentness = new OrdinaryFirstWalkIssuerCurrentness(world, redis, world.podUid);
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () ->
                assertThatThrownBy(
                        () -> currentness.read(current, Deadline.after(1, TimeUnit.SECONDS), null))
                    .isInstanceOf(IllegalStateException.class));
        silent.setSoTimeout(5_000);
        assertThat(silent.accept().isConnected()).isTrue();
      } finally {
        redis.shutdown(Duration.ZERO, Duration.ofSeconds(2));
      }
    }
  }

  private String binding() {
    return OrdinaryFirstWalkIssuerLayoutSource.storage(cohort(current)).digest();
  }

  private JsonNode cohort(Identity expected) {
    return world
        .read(
            new FirstWalkIssuerCohortSourceCodec.Request(UUID.randomUUID(), expected),
            Deadline.after(5, TimeUnit.SECONDS))
        .cohort();
  }

  private OrdinaryFirstWalkLoginQualification qualification(String bindingId) {
    return new OrdinaryFirstWalkLoginQualification(
        bindingId,
        new OrdinaryFirstWalkLoginQualification.Registrations() {
          @Override
          public Identity current(Deadline deadline) {
            return current;
          }

          @Override
          public Current read(Identity expected, Deadline deadline) {
            if (!liveFieldsMatch) throw new IllegalStateException("another Redis");
            return new Current(expected, "digest", cohort(expected));
          }
        });
  }

  private static String serverInfo(String runId) {
    return "run_id:"
        + runId.repeat(40)
        + "\nredis_build_id:0123456789abcdef\nredis_version:8.2.1\n";
  }
}
