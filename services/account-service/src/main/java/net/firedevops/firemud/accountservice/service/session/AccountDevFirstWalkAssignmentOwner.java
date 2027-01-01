package net.firedevops.firemud.accountservice.service.session;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
  /** Words that a command could read as somebody other than one named character. */
  private static final Set<String> RESERVED =
      Set.of("all", "everyone", "here", "me", "nobody", "self", "someone", "you");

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
      Optional<PreseededAssignmentOperationCodec.Result> existing) {}

  /**
   * One word that is safe to show and that any player can type to reach this character. Letter case
   * is kept for display and never tells two characters apart.
   */
  static boolean validName(String name) {
    return name != null
        && name.matches("[A-Za-z]{2,20}")
        && !RESERVED.contains(name.toLowerCase(Locale.ROOT));
  }

  /**
   * Refuses an ineligible player or a taken name before the creator signs in, so the same operation
   * can be ordered again after that player's JOIN or with another name. An order Account already
   * holds or settled is answered from its own stored request: only a new order needs the realm to
   * be open now.
   */
  Prepared prepare(UUID operation, UUID player, String name) {
    AccountDevOperatorInvocation.requireCurrent();
    if (!validName(name)
        || operation == null
        || operation.equals(new UUID(0, 0))
        || player == null
        || player.equals(new UUID(0, 0))) throw unavailable();
    var birth = operator.firstWalkBirth();
    var original = birth.request().action();
    var tenant = birth.target().canonicalTenantId();
    var version = birth.target().canonicalVersionId();
    var retained = operator.findFirstWalkAssignment(operation);
    // The creator orders the character for somebody else, even after joining their own world.
    if (player.equals(original.actorAccountId())) {
      throw new AccountDevOperatorAuthority.PlayerNotEligible();
    }
    if (retained.isEmpty()) operator.requireAssignable(tenant, player, name);
    UUID assignment = stable(birth, player, operation, "assignment");
    if (operation.equals(original.operatorOperationId())
        || operation.equals(original.targetOperationId())
        || assignment.equals(operation)) throw unavailable();
    if (retained.isPresent()) {
      var request = retained.get().request();
      var action = action(birth, operation, assignment, player, request);
      if (!retained.get().action().equals(action)
          || !name.equals(request.getCorePayload().getDisplayName())) throw unavailable();
      return new Prepared(birth, action, request, retained);
    }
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
                        .setDisplayName(name))
                .build());
    return new Prepared(
        birth, action(birth, operation, assignment, player, request), request, Optional.empty());
  }

  private static DevOperatorAction action(
      DevInitialDraftCreationReceipt birth,
      UUID operation,
      UUID assignment,
      UUID player,
      AssignPreseededActorRequest request) {
    var original = birth.request().action();
    return new DevOperatorAction(
        DevOperatorAction.Kind.ASSIGN_PRESEEDED,
        operation,
        assignment,
        original.tenantCreationOperationId(),
        birth.target().canonicalTenantId(),
        original.actorAccountId(),
        player,
        birth.target().canonicalVersionId(),
        original.tenantCreationReceiptDigest(),
        "sha256:" + request.getMutationIntentDigest());
  }

  /**
   * Finishes an assignment whose order expired while still held, before asking for a sign-in.
   * Entity can only confirm or refuse it, never assign here.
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
        before.action().operatorOperationId(),
        before.action().targetAccountId(),
        before.request().getCorePayload().getDisplayName());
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
    // Exact operator mTLS and this install's unique actual birth and creator are rechecked by
    // prepare; never issue a human primary or extend source custody.
    // The receiving player and the name come only from the retained order.
    var order =
        operator
            .findFirstWalkAssignment(operation)
            .orElseThrow(AccountDevFirstWalkAssignmentOwner::unavailable);
    var prepared =
        prepare(
            operation,
            order.action().targetAccountId(),
            order.request().getCorePayload().getDisplayName());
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
