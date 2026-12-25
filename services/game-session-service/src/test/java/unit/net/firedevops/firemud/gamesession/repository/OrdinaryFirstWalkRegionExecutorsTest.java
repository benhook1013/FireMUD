package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.UUID;
import java.util.function.BiFunction;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class OrdinaryFirstWalkRegionExecutorsTest {
  private final Identity registered =
      new Identity(1L, "sha256:" + "a".repeat(64), UUID.randomUUID(), UUID.randomUUID(), "test-1");
  private final CanonicalPlayableTarget target = mock(CanonicalPlayableTarget.class);
  private final Installation installation = mock(Installation.class);
  private final OrdinaryFirstWalkRegionExecutors.Registration registration =
      mock(OrdinaryFirstWalkRegionExecutors.Registration.class);
  private final OrdinaryFirstWalkRegionExecutors.Issuer issuer =
      mock(OrdinaryFirstWalkRegionExecutors.Issuer.class);
  private final OrdinaryFirstWalkRegionExecutor executor =
      mock(OrdinaryFirstWalkRegionExecutor.class);

  @SuppressWarnings("unchecked")
  private final BiFunction<Installation, Runnable, OrdinaryFirstWalkRegionExecutor> factory =
      mock(BiFunction.class);

  private final OrdinaryFirstWalkRegionExecutors owner =
      new OrdinaryFirstWalkRegionExecutors(registration, issuer, factory);

  @BeforeEach
  void prepare() {
    when(registration.requireServing(target)).thenReturn(registered);
    when(factory.apply(any(), any())).thenReturn(executor);
  }

  @Test
  void startsOnlyAfterTheRegistrationAndTheOpenIssuer() {
    owner.start(installation, target);

    var order = inOrder(registration, issuer, factory, executor);
    order.verify(registration).requireServing(target);
    order.verify(issuer).requireOpen(registered);
    var registrationCheck = ArgumentCaptor.forClass(Runnable.class);
    order.verify(factory).apply(eq(installation), registrationCheck.capture());
    order.verify(executor).start();

    // The running executor keeps asking the same registration.
    registrationCheck.getValue().run();
    var revoked = new IllegalStateException("revoked");
    when(registration.requireServing(target)).thenThrow(revoked);
    assertThatThrownBy(registrationCheck.getValue()::run).isSameAs(revoked);
  }

  @Test
  void anUnregisteredTargetOrClosedIssuerStartsNothing() {
    doThrow(new IllegalStateException("issuer closed")).when(issuer).requireOpen(registered);
    assertThatThrownBy(() -> owner.start(installation, target)).hasMessage("issuer closed");
    when(registration.requireServing(target))
        .thenThrow(new IllegalStateException("not registered"));
    assertThatThrownBy(() -> owner.start(installation, target)).hasMessage("not registered");
    verifyNoInteractions(factory, executor);
    assertThat(owner.running()).isFalse();
  }

  @Test
  void anExecutorThatIsStillFinishingKeepsItsPlace() {
    owner.start(installation, target);
    when(executor.running()).thenReturn(true);
    owner.stop();
    assertThatThrownBy(() -> owner.start(installation, target))
        .hasMessage("A first-walk region is already executing");

    when(executor.running()).thenReturn(false);
    owner.start(installation, target);
    verify(factory, times(2)).apply(any(), any());
  }

  @Test
  void aRefusedStartIsClosedAndLeavesRoomForTheNextInstallation() {
    doThrow(new IllegalStateException("not committed")).when(executor).start();
    assertThatThrownBy(() -> owner.start(installation, target)).hasMessage("not committed");
    verify(executor).close();

    var next = mock(OrdinaryFirstWalkRegionExecutor.class);
    when(factory.apply(any(), any())).thenReturn(next);
    when(next.running()).thenReturn(true);
    owner.start(installation, target);
    assertThat(owner.running()).isTrue();
    assertThatThrownBy(() -> owner.start(installation, target))
        .hasMessage("A first-walk region is already executing");
    owner.close();
    verify(next).close();
    assertThatThrownBy(() -> owner.start(installation, target))
        .hasMessage("First-walk region execution is shut down");
  }
}
