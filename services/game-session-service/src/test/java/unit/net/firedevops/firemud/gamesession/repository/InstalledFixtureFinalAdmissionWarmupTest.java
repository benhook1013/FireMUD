package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class InstalledFixtureFinalAdmissionWarmupTest {
  @Test
  void readOnlyInitialWarmupRunsBeforeCandidateOrFinal() {
    var steps = new ArrayList<String>();
    Object admitted = new Object();
    assertThat(
            InstalledFixtureFinalAdmission.afterInitialAccountWarmup(
                () -> {
                  steps.add("current");
                  return true;
                },
                () -> steps.add("initial"),
                () -> {
                  steps.add("candidate and final");
                  return admitted;
                }))
        .isSameAs(admitted);
    assertThat(steps).containsExactly("current", "initial", "current", "candidate and final");
  }

  @Test
  void failedWarmupCannotDispatchCandidateOrAcquireLease() {
    var steps = new ArrayList<String>();
    var unavailable = new IllegalStateException("INITIAL owner unavailable");
    assertThatThrownBy(() ->
            InstalledFixtureFinalAdmission.afterInitialAccountWarmup(
                () -> true,
                () -> {
                  steps.add("initial");
                  throw unavailable;
                },
                () -> steps.add("candidate and final")))
        .isSameAs(unavailable);
    assertThat(steps).containsExactly("initial");
  }

  @Test
  void connectionMustRemainCurrentBeforeAndAfterWarmup() {
    for (boolean initiallyCurrent : List.of(true, false)) {
      var current = new AtomicBoolean(initiallyCurrent);
      var steps = new ArrayList<String>();
      assertThatThrownBy(() ->
              InstalledFixtureFinalAdmission.afterInitialAccountWarmup(
                  current::get,
                  () -> {
                    steps.add("initial");
                    current.set(false);
                  },
                  () -> steps.add("candidate and final")))
          .isInstanceOf(IllegalStateException.class);
      assertThat(steps).isEqualTo(initiallyCurrent ? List.of("initial") : List.of());
    }
  }
}
