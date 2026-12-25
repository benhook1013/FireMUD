package net.firedevops.firemud.accountservice.service.session;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.client.CanonicalGameplayAdmissionDecisionReadClient;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire;
import net.firedevops.firemud.common.authoring.PreseededAssignmentOperationCodec;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.OriginKind;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.OwnerProofOutcome;
import net.firedevops.firemud.common.world.CanonicalGameplayRosterOwnerReadEvidence;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;

/**
 * Single authored ordinary first-walk preset, derived solely from actual Account and published
 * GS/World owners. The world's creator orders it; a separate player who has already joined the
 * world receives it.
 */
final class AccountDevFirstWalkAssignmentOwner {
  static final String CHOICE = "FIRST_WALK_ACTOR";
  static final String DISPLAY = "First Walker";
  private final AccountDevOperatorAuthority operator;
  private final AccountHostedTermsService terms;
  private final CanonicalGameplayAdmissionDecisionReadClient published;

  AccountDevFirstWalkAssignmentOwner(
      boolean enabled,
      String namespace,
      AccountDevOperatorAuthority operator,
      AccountHostedTermsService terms,
      CanonicalGameplayAdmissionDecisionReadClient published) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) throw unavailable();
    this.operator = Objects.requireNonNull(operator);
    this.terms = Objects.requireNonNull(terms);
    this.published = Objects.requireNonNull(published);
  }

  record Prepared(
      DevInitialDraftCreationReceipt birth,
      DevOperatorAction action,
      AssignPreseededActorRequest request,
      Optional<PreseededAssignmentOperationCodec.Result> existing) {
    UUID primaryRequestId() {
      return stable("primary-request");
    }

    UUID primaryContextId() {
      return stable("primary-context");
    }

    private UUID stable(String purpose) {
      return AccountDevFirstWalkAssignmentOwner.stable(
          birth, action.targetAccountId(), action.operatorOperationId(), purpose);
    }

    boolean committed() {
      return existing.filter(r -> r.outcome() == DevOperatorCustody.Outcome.COMMITTED).isPresent();
    }
  }

  /**
   * Refuses an ineligible player before the creator signs in, so the same operation can be ordered
   * again after that player's JOIN.
   */
  Prepared prepare(UUID operation, UUID player, String choice) {
    AccountDevOperatorInvocation.requireCurrent();
    if (!CHOICE.equals(choice)
        || operation == null
        || operation.equals(new UUID(0, 0))
        || player == null
        || player.equals(new UUID(0, 0))) throw unavailable();
    var birth = operator.firstWalkBirth();
    var original = birth.request().action();
    var tenant = birth.target().canonicalTenantId();
    var version = birth.target().canonicalVersionId();
    var retained = operator.findFirstWalkAssignment(operation);
    if (retained.isEmpty()) operator.requireEligiblePlayer(tenant, player);
    UUID assignment = stable(birth, player, operation, "assignment");
    if (operation.equals(original.operatorOperationId())
        || operation.equals(original.targetOperationId())
        || assignment.equals(operation)) throw unavailable();
    var targets =
        published.listVisiblePublicProductionAdmissionTargets(UUID.randomUUID()).targets();
    if (targets.size() != 1) throw unavailable();
    var target = targets.getFirst();
    if (!DevOperatorAction.NAMESPACE.equals(target.targetNamespace())
        || !tenant.equals(target.canonicalTenantId())
        || !version.equals(target.canonicalVersionId())
        || !birth.source().tenantSlug().equals(target.tenantSlug())
        || !birth.source().worldSlug().equals(target.worldSlug())
        || !"SHARED".equals(target.playableStateScope())
        || !"PRESEEDED_ONLY".equals(target.characterCreationPolicy())
        || target.ownerProofOutcome() != OwnerProofOutcome.COMMITTED
        || target.initialAdmissionOriginKind() != OriginKind.NO_PRIOR_POINTER
        || target.pointerVersion() != 1) throw unavailable();
    var selector =
        new CanonicalGameplayRosterOwnerReadEvidence.Request(
            assignment,
            player,
            target.targetNamespace(),
            target.canonicalTenantId(),
            target.worldSlug(),
            target.realmId(),
            target.realmSlug(),
            target.playableStateNamespaceId(),
            target.playableStateScope(),
            target.canonicalGameInstanceId(),
            target.canonicalVersionId(),
            target.catalogRevision(),
            target.pointerVersion(),
            target.activeWorldEpoch());
    var evidence = published.readPublishedRealmAdmissionOwner(selector);
    if (evidence.isRunOwnedFixture()
        || !selector.equals(evidence.selector())
        || !target.equals(evidence.currentTarget())
        || !"ACTIVE".equals(evidence.worldLifecycleEvidence().lifecycleStatus()))
      throw unavailable();
    var source = evidence.sourceEvidence();
    var digest = source.selectedPolicyEvidence().policyDigest();
    if (!digest.matches("sha256:[0-9a-f]{64}")) throw unavailable();
    var expected =
        PreseededActorAssignmentExpectedTarget.newBuilder()
            .setCanonicalTenantUuid(tenant.toString())
            .setRealmUuid(target.realmId().toString())
            .setWorldSlug(target.worldSlug())
            .setRealmSlug(target.realmSlug())
            .setGameInstanceId(target.canonicalGameInstanceId().toString())
            .setCatalogRevision(target.catalogRevision())
            .setCanonicalVersionUuid(version.toString())
            .setFrozenPolicyDigest(digest.substring(7))
            .setPlayableStateNamespaceUuid(target.playableStateNamespaceId().toString())
            .setPublishedReleaseBundleRef(
                source.publishedPolicySetEvidence().publishedReleaseBundleRef())
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .build();
    var request =
        OrdinaryDevPreseededAssignmentWire.bindIntent(
            AssignPreseededActorRequest.newBuilder()
                .setSchemaVersion(1)
                .setAssignmentUuid(assignment.toString())
                .setCanonicalAccountUuid(player.toString())
                .setExpectedTarget(expected)
                .setCorePayload(
                    PreseededActorAssignmentCorePayload.newBuilder()
                        .setActorKind(
                            CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                        .setDisplayName(DISPLAY))
                .build());
    var action =
        new DevOperatorAction(
            DevOperatorAction.Kind.ASSIGN_PRESEEDED,
            operation,
            assignment,
            original.tenantCreationOperationId(),
            tenant,
            original.actorAccountId(),
            player,
            version,
            original.tenantCreationReceiptDigest(),
            "sha256:" + request.getMutationIntentDigest());
    if (retained.isPresent()
        && (!retained.get().action().equals(action) || !retained.get().request().equals(request)))
      throw unavailable();
    return new Prepared(birth, action, request, retained);
  }

  /**
   * Finishes an assignment whose order expired while still held, before asking for a sign-in: the
   * original one may have expired too, and Entity can only confirm or refuse, never assign here.
   */
  Prepared settleExpired(Prepared held) {
    boolean expired =
        held.existing()
            .filter(r -> r.outcome() == DevOperatorCustody.Outcome.HELD)
            .filter(r -> System.currentTimeMillis() >= r.validBeforeEpochMillis())
            .isPresent();
    if (!expired) return held;
    operator.settleExpiredAssignment(held.action());
    return again(held);
  }

  private Prepared again(Prepared before) {
    return prepare(
        before.action().operatorOperationId(), before.action().targetAccountId(), CHOICE);
  }

  PreseededAssignmentOperationCodec.Result claimOrRead(String jwt, Prepared before) {
    AccountDevOperatorInvocation.requireCurrent();
    var after = again(before);
    if (!Arrays.equals(before.birth().canonicalBytes(), after.birth().canonicalBytes())
        || !before.action().equals(after.action())
        || !before.request().equals(after.request())) throw unavailable();
    byte[] canonical = OrdinaryDevPreseededAssignmentWire.canonicalIntent(after.request());
    byte[] wire = after.request().toByteArray();
    var environment = terms.captureCurrentEnvironmentBoundary();
    if (after.existing().isEmpty()) {
      operator.claimFirstWalkAssignment(
          jwt, environment, after.action(), canonical, wire, after.birth());
    }
    // Existing HELD is never renewed, and settled bytes are independently retained by Account.
    return operator.readCreatorAssignment(jwt, environment, after.action(), canonical, wire);
  }

  PreseededAssignmentOperationCodec.Result readCommitted(UUID operation) {
    // Exact operator mTLS and this install's unique actual birth/creator/publication
    // are rechecked by prepare; never issue a human primary or extend source custody.
    // The receiving player comes only from the retained order.
    var player =
        operator
            .findFirstWalkAssignment(operation)
            .orElseThrow(AccountDevFirstWalkAssignmentOwner::unavailable)
            .action()
            .targetAccountId();
    var prepared = prepare(operation, player, CHOICE);
    return prepared
        .existing()
        .filter(result -> result.outcome() == DevOperatorCustody.Outcome.COMMITTED)
        .orElseThrow(AccountDevFirstWalkAssignmentOwner::unavailable);
  }

  static UUID stable(
      DevInitialDraftCreationReceipt birth, UUID player, UUID operation, String purpose) {
    String input =
        "firemud/playable-dev/human-authoring/v1/assign/"
            + purpose
            + "/"
            + birth.target().canonicalTenantId()
            + "/"
            + birth.target().canonicalVersionId()
            + "/"
            + player
            + "/"
            + operation;
    String digest = DevOperatorAction.sha256(input.getBytes(StandardCharsets.US_ASCII));
    byte[] bytes = HexFormat.of().parseHex(digest.substring(7, 39));
    bytes[6] = (byte) ((bytes[6] & 0x0f) | 0x80);
    bytes[8] = (byte) ((bytes[8] & 0x3f) | 0x80);
    var buffer = ByteBuffer.wrap(bytes);
    return new UUID(buffer.getLong(), buffer.getLong());
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact ordinary first-walk assignment owner unavailable");
  }
}
