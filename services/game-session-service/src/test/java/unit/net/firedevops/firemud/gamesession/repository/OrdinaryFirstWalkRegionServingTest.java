package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayRegionCustody.Region;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class OrdinaryFirstWalkRegionServingTest {
  private final UUID tenant = UUID.randomUUID();
  private final UUID instance = UUID.randomUUID();
  private final UUID region = UUID.randomUUID();
  private final CanonicalPlayableTarget target = mock(CanonicalPlayableTarget.class);
  private final OrdinaryFirstWalkRegionExecutors executors =
      mock(OrdinaryFirstWalkRegionExecutors.class);
  private final AtomicReference<Installation> held = new AtomicReference<>();
  private final AtomicBoolean running = new AtomicBoolean();
  private final OrdinaryFirstWalkRegionServing serving =
      new OrdinaryFirstWalkRegionServing(
          asked ->
              asked.equals(new Region(tenant, instance, region))
                  ? Optional.ofNullable(held.get())
                  : Optional.empty(),
          executors);

  @BeforeEach
  void executorFollowsStartAndStop() {
    when(executors.running()).thenAnswer(call -> running.get());
    doAnswer(
            call -> {
              running.set(true);
              return null;
            })
        .when(executors)
        .start(any(), any());
    doAnswer(
            call -> {
              running.set(false);
              return null;
            })
        .when(executors)
        .stop();
  }

  @Test
  void nothingIsServedBeforeAnAdmissionAndOneExecutorServesEveryPlayerOfOneGrant() {
    var grant = mock(LeaseGrant.class);
    var first = installation(region, grant);
    held.set(first);
    assertThat(serving.serves(region)).isFalse();
    verify(executors, never()).start(any(), any());

    serving.admitted(first, target);
    assertThat(serving.serves(region)).isTrue();
    assertThat(serving.serves(UUID.randomUUID())).isFalse();

    var second = installation(region, grant);
    held.set(second);
    serving.admitted(second, target);
    assertThat(serving.serves(region)).isTrue();
    verify(executors, times(1)).start(any(), any());
  }

  @Test
  void aLostGrantStopsExecutionUntilTheReplacementIsAdmitted() {
    var first = installation(region, mock(LeaseGrant.class));
    held.set(first);
    serving.admitted(first, target);

    held.set(null);
    assertThat(serving.serves(region)).isFalse();
    assertThat(running).isFalse();

    var replacement = installation(region, mock(LeaseGrant.class));
    held.set(replacement);
    assertThat(serving.serves(region)).as("replacement not admitted yet").isFalse();
    serving.admitted(replacement, target);
    assertThat(serving.serves(region)).isTrue();
    verify(executors).start(replacement, target);
  }

  @Test
  void aLateReportOfAReplacedGrantLeavesTheNewExecutorRunning() {
    var earlier = installation(region, mock(LeaseGrant.class));
    var replacement = installation(region, mock(LeaseGrant.class));
    held.set(replacement);
    serving.admitted(replacement, target);

    serving.admitted(earlier, target);
    assertThat(running).isTrue();
    assertThat(serving.serves(region)).isTrue();
    verify(executors, times(1)).start(any(), any());
    verify(executors, never()).start(earlier, target);
  }

  @Test
  void anExecutorThatCannotStartRefusesMovesAndIsTriedAgain() {
    var first = installation(region, mock(LeaseGrant.class));
    held.set(first);
    doThrow(new IllegalStateException("World unavailable"))
        .doAnswer(call -> {
          running.set(true);
          return null;
        })
        .when(executors)
        .start(first, target);
    serving.admitted(first, target);
    assertThat(running).isFalse();
    assertThat(serving.serves(region)).isTrue();
    assertThat(running).isTrue();
    verify(executors, times(2)).start(first, target);
  }

  @Test
  void anotherRegionNeverReplacesTheExecutingOneAndCloseEndsServing() {
    var first = installation(region, mock(LeaseGrant.class));
    held.set(first);
    serving.admitted(first, target);
    var elsewhere = installation(UUID.randomUUID(), mock(LeaseGrant.class));
    serving.admitted(elsewhere, target);
    assertThat(serving.serves(region)).isTrue();
    verify(executors, never()).start(elsewhere, target);

    serving.close();
    assertThat(running).isFalse();
    assertThat(serving.serves(region)).isFalse();
    serving.admitted(first, target);
    assertThat(running).isFalse();
  }

  private Installation installation(UUID regionId, LeaseGrant grant) {
    var source = mock(CanonicalGameplayRegionRuntimeStatusRepository.Source.class);
    when(source.tenantId()).thenReturn(tenant);
    when(source.gameInstanceId()).thenReturn(instance);
    when(source.regionId()).thenReturn(regionId);
    var installation = mock(Installation.class);
    ReflectionTestUtils.setField(installation, "source", source);
    ReflectionTestUtils.setField(installation, "grant", grant);
    return installation;
  }
}
