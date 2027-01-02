package net.firedevops.firemud.gamesession.region;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RegionLookWorkerCustodyTest {
  @Test
  void anAbandonedResultDoesNotReleaseWorkerAdmission() {
    var owned = new RegionLookWorkerCustody();
    assertThat(owned.begin(true)).isTrue();
    owned.abandon();
    assertThat(owned.canContinue(true)).isFalse();
    assertThat(owned.claimResult(true)).isFalse();
    assertThat(owned.workerNotStarted()).isFalse();
    assertThat(owned.workerFinished(true)).isTrue();
    assertThat(owned.workerFinished(true)).isFalse();
    assertThat(owned.claimResult(true)).isFalse();
  }

  @Test
  void confirmedCleanupAndAnOnTimeCallerAllowOneResultAndRelease() {
    var owned = new RegionLookWorkerCustody();
    assertThat(owned.begin(true)).isTrue();
    assertThat(owned.claimResult(true)).isFalse();
    assertThat(owned.workerFinished(true)).isTrue();
    assertThat(owned.workerFinished(true)).isFalse();
    assertThat(owned.claimResult(true)).isTrue();
    assertThat(owned.claimResult(true)).isFalse();
  }

  @Test
  void anUnprovenReturnNeverReleasesAdmissionOrExposesResult() {
    var owned = new RegionLookWorkerCustody();
    assertThat(owned.begin(true)).isTrue();
    assertThat(owned.workerFinished(false)).isFalse();
    assertThat(owned.workerFinished(true)).isFalse();
    assertThat(owned.workerNotStarted()).isFalse();
    assertThat(owned.claimResult(true)).isFalse();
  }

  @Test
  void anExpiredDeadlinePreventsWorkAndResultButNotConfirmedCleanup() {
    var owned = new RegionLookWorkerCustody();
    assertThat(owned.begin(false)).isFalse();
    assertThat(owned.canContinue(true)).isFalse();
    assertThat(owned.workerFinished(true)).isTrue();
    assertThat(owned.claimResult(true)).isFalse();

    var completed = new RegionLookWorkerCustody();
    assertThat(completed.begin(true)).isTrue();
    assertThat(completed.workerFinished(true)).isTrue();
    assertThat(completed.claimResult(false)).isFalse();
    assertThat(completed.claimResult(true)).isFalse();
  }

  @Test
  void aWorkerThatNeverStartedReleasesItsAdmissionOnce() {
    var owned = new RegionLookWorkerCustody();
    assertThat(owned.workerNotStarted()).isTrue();
    assertThat(owned.workerNotStarted()).isFalse();
    assertThat(owned.claimResult(true)).isFalse();
  }
}
