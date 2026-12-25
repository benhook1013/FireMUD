package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkIssuerCurrentness.Current;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCoordinationQualification;

/**
 * Lets LOGIN use Coordination while World's current registration still describes it. The fence is
 * World's registration revision and every check reads World, this Pod and the live Redis again.
 *
 * <p>These checks detect a reset, restore or promotion but cannot hold one off. The exclusion that
 * a {@link Lease} promises comes from the maintenance order in Game Session's runtime-and-data.md:
 * revoke World's registration, which grants no new lease, then stop Game Session and let its last
 * Account call end, and only then change Coordination.
 */
final class OrdinaryFirstWalkLoginQualification
    implements InitialGameplayLoginCoordinationQualification {
  private static final long READ_SECONDS = 5L;

  /** World's current registration, and its cohort once the live fields matched. */
  interface Registrations {
    Identity current(Deadline deadline);

    Current read(Identity expected, Deadline deadline);
  }

  private final String bindingId;
  private final Registrations registrations;

  /**
   * @param bindingId the installed storage digest that LOGIN's Redis binding also names
   */
  OrdinaryFirstWalkLoginQualification(String bindingId, Registrations registrations) {
    this.bindingId = Objects.requireNonNull(bindingId);
    this.registrations = Objects.requireNonNull(registrations);
  }

  @Override
  public Optional<Lease> acquire(String globalFamilyScope, String protectedBindingId) {
    Objects.requireNonNull(globalFamilyScope, "scope");
    if (!bindingId.equals(protectedBindingId)) return Optional.empty();
    var registration = registrations.current(deadline());
    if (!describesBinding(registration)) return Optional.empty();
    return Optional.of(
        new Lease() {
          private volatile boolean closed;

          @Override
          public String scope() {
            return globalFamilyScope;
          }

          @Override
          public String protectedBindingId() {
            return bindingId;
          }

          @Override
          public long fence() {
            return registration.revision();
          }

          @Override
          public void requireCurrent() {
            if (closed || !describesBinding(registration)) {
              throw new IllegalStateException("First-walk Coordination registration was replaced");
            }
          }

          @Override
          public void close() {
            closed = true;
          }
        });
  }

  private boolean describesBinding(Identity registration) {
    var current = registrations.read(registration, deadline());
    return bindingId.equals(OrdinaryFirstWalkIssuerLayoutSource.storage(current.cohort()).digest());
  }

  private static Deadline deadline() {
    return Deadline.after(READ_SECONDS, TimeUnit.SECONDS);
  }
}
