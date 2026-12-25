package net.firedevops.firemud.entitymanagement.service;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.GrpcDevOperatorCustodyClient;
import net.firedevops.firemud.common.security.AdminAuthorizationException;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository.OrdinaryDevAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository.OrdinaryDevAssignmentRefusal;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Applies one ordinary {@code playable-dev} assignment under the original Account order. Account
 * holds the order; Entity checks it is current immediately before its own write, stores its digest
 * with the character, then asks Account to settle from Entity's committed receipt.
 */
public final class OrdinaryDevPreseededActorAssignmentOwner {
  /** Account's custody of the original order. No method runs inside an Entity transaction. */
  public interface Custody {
    DevOperatorCustody read(UUID assignmentUuid, String requestDigest);

    DevOperatorGrant requireCurrent(DevOperatorAction action);

    DevOperatorCustody settle(DevOperatorAction action);

    static Custody account(GrpcDevOperatorCustodyClient client) {
      Objects.requireNonNull(client, "client");
      return new Custody() {
        @Override
        public DevOperatorCustody read(UUID assignmentUuid, String requestDigest) {
          return client.readCustody(
              DevOperatorAction.Kind.ASSIGN_PRESEEDED, assignmentUuid, requestDigest);
        }

        @Override
        public DevOperatorGrant requireCurrent(DevOperatorAction action) {
          return client.requireCurrent(action);
        }

        @Override
        public DevOperatorCustody settle(DevOperatorAction action) {
          return client.settle(action);
        }
      };
    }
  }

  private final Custody custody;
  private final PreseededActorAccountIdentityPort accountIdentity;
  private final PreseededActorStagingEligibilityPort stagingEligibility;
  private final PreseededActorAssignmentOwnerEvidencePort ownerEvidence;
  private final CharacterRepository characters;
  private final TransactionOperations ownerTransaction;

  /** A null transaction means the repository is already behind Spring's transactional proxy. */
  public OrdinaryDevPreseededActorAssignmentOwner(
      boolean enabled,
      String namespace,
      Custody custody,
      PreseededActorAccountIdentityPort accountIdentity,
      PreseededActorStagingEligibilityPort stagingEligibility,
      PreseededActorAssignmentOwnerEvidencePort ownerEvidence,
      CharacterRepository characters,
      TransactionOperations ownerTransaction) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) {
      throw new IllegalArgumentException("Explicit playable-dev assignment owner required");
    }
    this.custody = Objects.requireNonNull(custody, "custody");
    this.accountIdentity = Objects.requireNonNull(accountIdentity, "accountIdentity");
    this.stagingEligibility = Objects.requireNonNull(stagingEligibility, "stagingEligibility");
    this.ownerEvidence = Objects.requireNonNull(ownerEvidence, "ownerEvidence");
    this.characters = Objects.requireNonNull(characters, "characters");
    this.ownerTransaction = ownerTransaction;
  }

  /** Assigns once. A retry returns the stored character and finishes an interrupted settlement. */
  public PreseededActorAssignmentResult assign(PreseededActorAssignmentRequest request) {
    outsideSql();
    requireOrdinary(request);
    String digest = "sha256:" + request.mutationIntentDigest();
    var held = custody.read(request.assignmentUuid(), digest);
    var action = held.grant().action();
    requireExact(action, request, digest);
    var retained = characters.readOrdinaryDevAssignmentByIntent(request);
    if (retained.isPresent()) {
      return settled(request, held, retained.get());
    }
    if (held.outcome() != DevOperatorCustody.Outcome.HELD
        || characters.readOrdinaryDevRefusalByIntent(request).isPresent()) {
      // Either Account already settled this order or Entity refused it for good.
      throw denied();
    }
    var result =
        new PreseededActorAssignmentService(
                new HeldOrder(request, held.grant()),
                accountIdentity,
                stagingEligibility,
                ownerEvidence,
                PreseededActorAssignmentService.inTransaction(
                    (intent, target, identity, intentDigest) ->
                        characters.assignOrdinaryDevPreseededActor(
                            intent, target, identity, intentDigest, held.grant()),
                    ownerTransaction))
            .assign(request);
    if (result.outcome() != PreseededActorAssignmentResult.Outcome.ASSIGNED) {
      return result;
    }
    return settled(request, held, committedReceipt(request));
  }

  /** The assignment has committed, so failing to read it back is retryable, not a refusal. */
  private OrdinaryDevAssignmentReceipt committedReceipt(PreseededActorAssignmentRequest request) {
    try {
      return characters.readOrdinaryDevAssignmentByIntent(request).orElseThrow(Unsettled::new);
    } catch (Unsettled missing) {
      throw missing;
    } catch (RuntimeException unread) {
      var unsettled = new Unsettled();
      unsettled.initCause(unread);
      throw unsettled;
    }
  }

  /** What Entity has permanently recorded for one original order. */
  public sealed interface Outcome {
    record Committed(OrdinaryDevAssignmentReceipt receipt) implements Outcome {}

    record Refused(OrdinaryDevAssignmentRefusal refusal) implements Outcome {}
  }

  /**
   * Decides an order that expired while its result was unknown. If no assignment committed, a
   * permanent refusal is written that also blocks one still on its way. Entity's database decides
   * expiry; Account releases its hold only after reading the recorded outcome back.
   */
  public Outcome resolveExpired(PreseededActorAssignmentRequest request) {
    var retained = readOutcome(request);
    if (retained.isPresent()) return retained.orElseThrow();
    String digest = "sha256:" + request.mutationIntentDigest();
    var held = custody.read(request.assignmentUuid(), digest);
    requireExact(held.grant().action(), request, digest);
    if (held.outcome() != DevOperatorCustody.Outcome.HELD) throw denied();
    try {
      if (ownerTransaction == null) {
        characters.refuseOrdinaryDevAssignment(request, held.grant());
      } else {
        ownerTransaction.executeWithoutResult(
            ignored -> characters.refuseOrdinaryDevAssignment(request, held.grant()));
      }
    } catch (RuntimeException refused) {
      // An assignment that committed first is the answer; anything else stays unresolved.
      return readOutcome(request).orElseThrow(() -> refused);
    }
    return readOutcome(request).orElseThrow(Unsettled::new);
  }

  /** The recorded assignment or refusal. Absence is unresolved and never means refused. */
  public Optional<Outcome> readOutcome(PreseededActorAssignmentRequest request) {
    Optional<Outcome> committed = readReceipt(request).map(Outcome.Committed::new);
    return committed.isPresent()
        ? committed
        : characters.readOrdinaryDevRefusalByIntent(request).map(Outcome.Refused::new);
  }

  /** Entity's own committed receipt for Account's settlement; it never changes anything. */
  public Optional<OrdinaryDevAssignmentReceipt> readReceipt(
      PreseededActorAssignmentRequest request) {
    outsideSql();
    requireOrdinary(request);
    return characters.readOrdinaryDevAssignmentByIntent(request);
  }

  private PreseededActorAssignmentResult settled(
      PreseededActorAssignmentRequest request,
      DevOperatorCustody original,
      OrdinaryDevAssignmentReceipt retained) {
    if (!original.grant().digest().equals(retained.originalGrantDigest())
        || original.grant().validBeforeEpochMillis()
            != retained.originalGrantValidBeforeEpochMillis()) {
      throw denied();
    }
    if (original.outcome() == DevOperatorCustody.Outcome.HELD) {
      var settled = custody.settle(original.grant().action());
      if (settled.outcome() != DevOperatorCustody.Outcome.COMMITTED
          || !original.grant().equals(settled.grant())) {
        throw new Unsettled();
      }
    } else if (original.outcome() != DevOperatorCustody.Outcome.COMMITTED) {
      throw denied();
    }
    return new PreseededActorAssignmentResult(
        request.assignmentUuid(),
        PreseededActorAssignmentResult.Outcome.ASSIGNED,
        retained.receipt().characterUuid(),
        request.mutationIntentDigest());
  }

  private static void requireOrdinary(PreseededActorAssignmentRequest request) {
    Objects.requireNonNull(request, "request");
    if (request.expectedTarget().fixturePolicySeal() != null) throw denied();
  }

  private static void requireExact(
      DevOperatorAction action, PreseededActorAssignmentRequest request, String digest) {
    if (action.kind() != DevOperatorAction.Kind.ASSIGN_PRESEEDED
        || !action.targetOperationId().equals(request.assignmentUuid())
        || !action.targetAccountId().equals(request.canonicalAccountUuid())
        || !action.tenantId().equals(request.expectedTarget().canonicalTenantUuid())
        || !action.targetVersionId().equals(request.expectedTarget().canonicalVersionUuid())
        || !action.requestDigest().equals(digest)) {
      throw denied();
    }
  }

  /** Asks Account again after every other owner read, directly before the write. */
  private final class HeldOrder implements RunOwnedPreseededAssignmentAuthority {
    private final PreseededActorAssignmentRequest original;
    private final DevOperatorGrant grant;

    private HeldOrder(PreseededActorAssignmentRequest original, DevOperatorGrant grant) {
      this.original = original;
      this.grant = grant;
    }

    @Override
    public void requireAuthorized(PreseededActorAssignmentRequest request, Action dedicated) {
      if (dedicated != Action.PRESEEDED_ACTOR_ASSIGNMENT
          || !original.equals(request)
          || !grant.equals(custody.requireCurrent(grant.action()))) {
        throw denied();
      }
    }

    @Override
    public void requireTargetBoundAuthorized(
        PreseededActorAssignmentRequest request,
        PreseededActorAssignmentOwnerEvidence exactTarget,
        Action dedicated) {
      if (!request.expectedTarget().exactlyMatches(exactTarget)) throw denied();
      requireAuthorized(request, dedicated);
    }
  }

  /** The character is assigned but Account has not confirmed it; the same request finishes it. */
  public static final class Unsettled extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    Unsettled() {
      super("ORDINARY_DEV_ASSIGNMENT_SETTLEMENT_UNAVAILABLE");
    }
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Ordinary assignment requires no ambient transaction");
    }
  }

  private static AdminAuthorizationException denied() {
    return new AdminAuthorizationException("ORDINARY_DEV_ASSIGNMENT_ORDER_UNAVAILABLE");
  }
}
