package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.account.v1.DevHumanAuthoringOperatorServiceGrpc;
import net.firedevops.firemud.accountservice.client.CanonicalGameplayAdmissionDecisionReadClient;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody.Outcome;
import net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire;
import net.firedevops.firemud.common.authoring.PreseededAssignmentOperationCodec.Result;
import net.firedevops.firemud.common.testing.DevInitialDraftReceiptFixture;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * An order Account already has is answered from its stored request, whatever the realm does now.
 */
class AccountDevFirstWalkAssignmentOwnerTest {
  private static final String GRANT = "sha256:" + "e".repeat(64);
  private final AccountDevOperatorAuthority operator = mock(AccountDevOperatorAuthority.class);
  private final AccountHostedTermsService terms = mock(AccountHostedTermsService.class);
  private final CanonicalGameplayAdmissionDecisionReadClient published =
      mock(CanonicalGameplayAdmissionDecisionReadClient.class);
  private final AccountDevFirstWalkAssignmentOwner owner =
      new AccountDevFirstWalkAssignmentOwner(true, "playable-dev", operator, terms, published);
  private final DevInitialDraftCreationReceipt birth = DevInitialDraftReceiptFixture.create();
  private final UUID operation = UUID.randomUUID();
  private final UUID player = UUID.randomUUID();

  AccountDevFirstWalkAssignmentOwnerTest() {
    when(operator.firstWalkBirth()).thenReturn(birth);
  }

  @Test
  void aCommittedReceiptIsReadWithoutTheRealm() throws Exception {
    var committed = order(Outcome.COMMITTED, Long.MAX_VALUE);
    retain(committed);
    asOperator(() -> assertThat(owner.readCommitted(operation)).isEqualTo(committed));
    verifyNoInteractions(published);
  }

  @Test
  void anExpiredOrderIsSettledWithoutTheRealm() throws Exception {
    var held = order(Outcome.HELD, 1L);
    var committed = order(Outcome.COMMITTED, 1L);
    retain(held);
    doAnswer(
            call -> {
              retain(committed);
              return null;
            })
        .when(operator)
        .settleExpiredAssignment(held.action());
    asOperator(
        () -> assertThat(owner.settleExpired(prepare(player)).existing()).contains(committed));
    verify(operator).settleExpiredAssignment(held.action());
    verifyNoInteractions(published);
  }

  @Test
  void aStoredOrderBelongsOnlyToItsOwnPlayer() throws Exception {
    retain(order(Outcome.HELD, Long.MAX_VALUE));
    asOperator(() ->
        assertThatThrownBy(() -> prepare(UUID.randomUUID()))
            .isInstanceOf(IllegalStateException.class));
  }

  @Test
  void aStoredOrderKeepsItsName() throws Exception {
    retain(order(Outcome.HELD, Long.MAX_VALUE));
    asOperator(() -> {
      for (String other : List.of("Bryn", "ash")) {
        assertThatThrownBy(() -> owner.prepare(operation, player, other))
            .isInstanceOf(IllegalStateException.class);
      }
    });
  }

  @Test
  void aNameIsOneWordThatOthersCanTypeAndSee() {
    assertThat(List.of("Ash", "bo", "McBryn", "A".repeat(20)))
        .allMatch(AccountDevFirstWalkAssignmentOwner::validName);
    assertThat(
            Arrays.asList(
                null,
                "",
                "A",
                "A".repeat(21),
                "First Walker",
                "Ash\n",
                "Ash2",
                "O'Neil",
                "\u0410sh",
                "Me",
                "ALL",
                "you"))
        .noneMatch(AccountDevFirstWalkAssignmentOwner::validName);
  }

  @Test
  void theCreatorCannotReceiveTheCharacter() throws Exception {
    when(operator.findFirstWalkAssignment(operation)).thenReturn(Optional.empty());
    asOperator(() ->
        assertThatThrownBy(() -> prepare(birth.request().action().actorAccountId()))
            .isInstanceOf(AccountDevOperatorAuthority.PlayerNotEligible.class));
    verifyNoInteractions(published);
  }

  @Test
  void aNewOrderStillNeedsTheOpenRealm() throws Exception {
    when(operator.findFirstWalkAssignment(operation)).thenReturn(Optional.empty());
    when(published.listVisiblePublicProductionAdmissionTargets(any()))
        .thenThrow(new IllegalStateException("realm unavailable"));
    asOperator(
        () -> assertThatThrownBy(() -> prepare(player)).hasMessageContaining("realm unavailable"));
  }

  @Test
  void repeatingAnOperationSignsInAfresh() throws Exception {
    var held = order(Outcome.HELD, Long.MAX_VALUE);
    retain(held);
    when(operator.readCreatorAssignment(any(), any(), any(), any(), any())).thenReturn(held);
    var issuer = mock(AccountControlUiIssuanceService.class);
    var credential = mock(AccountControlUiIssuanceService.IssuedCredential.class);
    when(credential.accountId()).thenReturn(held.action().actorAccountId());
    when(credential.compactBytes()).thenAnswer(call -> "token".getBytes(StandardCharsets.US_ASCII));
    when(issuer.issueDevOperatorTenant(any(), any())).thenReturn(credential);
    var creatorTerms = mock(AccountDevCreatorTermsInstallation.class);
    when(creatorTerms.hostedTerms()).thenReturn(terms);
    var runner =
        new AccountDevHumanAuthoringPhaseRunner(
            true,
            "playable-dev",
            issuer,
            mock(AccountRecentReauthenticationService.class),
            creatorTerms,
            mock(AccountDevAuthoringPhaseDriver.class),
            owner,
            null);
    asOperator(() -> {
      for (int attempt = 0; attempt < 2; attempt++) {
        assertThat(
                runner.assignPreseeded(
                    operation, player, "Ash", "creator@example.invalid", "test-secret"))
            .isEqualTo(held);
      }
    });
    var signIns = ArgumentCaptor.forClass(AccountControlUiIssuanceService.Request.class);
    verify(issuer, times(2)).issueDevOperatorTenant(signIns.capture(), any());
    assertThat(signIns.getAllValues())
        .extracting(AccountControlUiIssuanceService.Request::requestId)
        .doesNotHaveDuplicates();
  }

  private AccountDevFirstWalkAssignmentOwner.Prepared prepare(UUID receiver) {
    return owner.prepare(operation, receiver, "Ash");
  }

  private void retain(Result order) {
    when(operator.findFirstWalkAssignment(operation)).thenReturn(Optional.of(order));
  }

  private Result order(Outcome outcome, long validBefore) {
    var assignment =
        AccountDevFirstWalkAssignmentOwner.stable(birth, player, operation, "assignment");
    var target = birth.target();
    var request =
        OrdinaryDevPreseededAssignmentWire.bindIntent(
            AssignPreseededActorRequest.newBuilder()
                .setSchemaVersion(1)
                .setAssignmentUuid(assignment.toString())
                .setCanonicalAccountUuid(player.toString())
                .setExpectedTarget(
                    PreseededActorAssignmentExpectedTarget.newBuilder()
                        .setCanonicalTenantUuid(target.canonicalTenantId().toString())
                        .setRealmUuid(new UUID(0x4000, Long.MIN_VALUE + 1).toString())
                        .setWorldSlug("two-room")
                        .setRealmSlug("realm")
                        .setGameInstanceId(new UUID(0x4000, Long.MIN_VALUE + 2).toString())
                        .setCatalogRevision(1)
                        .setCanonicalVersionUuid(target.canonicalVersionId().toString())
                        .setFrozenPolicyDigest("a".repeat(64))
                        .setPlayableStateNamespaceUuid(
                            new UUID(0x4000, Long.MIN_VALUE + 3).toString())
                        .setPublishedReleaseBundleRef("release:test")
                        .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED))
                .setCorePayload(
                    PreseededActorAssignmentCorePayload.newBuilder()
                        .setActorKind(
                            CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                        .setDisplayName("Ash"))
                .build());
    var original = birth.request().action();
    var action =
        new DevOperatorAction(
            DevOperatorAction.Kind.ASSIGN_PRESEEDED,
            operation,
            assignment,
            original.tenantCreationOperationId(),
            target.canonicalTenantId(),
            original.actorAccountId(),
            player,
            target.canonicalVersionId(),
            original.tenantCreationReceiptDigest(),
            "sha256:" + request.getMutationIntentDigest());
    var receipt =
        outcome == Outcome.HELD
            ? null
            : OrdinaryDevPreseededActorAssignmentReceipt.newBuilder()
                .setSchemaVersion(1)
                .setIntent(request)
                .setCharacterUuid(new UUID(0x4000, Long.MIN_VALUE + 4).toString())
                .setPublishedOwnerProofDigest("c".repeat(64))
                .setAccountStagingEvidenceDigest("d".repeat(64))
                .setAccountAuthoritySnapshotDigest("f".repeat(64))
                .setMembershipAuthorityGeneration(1)
                .setOriginalGrantDigest(GRANT)
                .build();
    return new Result(
        action,
        request,
        GRANT,
        validBefore,
        outcome,
        receipt,
        receipt == null ? null : DevOperatorAction.sha256(receipt.toByteArray()));
  }

  private static void asOperator(Runnable action) throws Exception {
    AccountDevOperatorInvocationTest.asOperator(
        DevHumanAuthoringOperatorServiceGrpc.getAssignPreseededMethod(), action);
  }
}
