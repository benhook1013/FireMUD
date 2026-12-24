package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.client.GameDesignOriginalTenantCreationOutcomeClient;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftOutcome;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityEvidence;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

/** Controlled phase ordering only, not real authorization or retained World proof. */
class AccountDevInitialSourceDeliveryTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);

  @Test
  void heldOrAbsentCustodyCannotTouchGdsOrStartNewSourceGrant() {
    var f = new Fixture();
    when(f.operator.readLocalCustody(
            eq("creator"), any(), eq(f.initial.request().action()), any(), any()))
        .thenReturn(
            Optional.of(new DevOperatorCustody(f.grant, DevOperatorCustody.Outcome.HELD, null)))
        .thenReturn(Optional.empty());
    for (int i = 0; i < 2; i++) {
      assertThatThrownBy(() -> f.driver.deliverInitialDraftSource("creator", f.initial))
          .isInstanceOf(IllegalStateException.class);
    }
    verifyNoInteractions(f.drafts, f.delivery);
    f.noNewOwnerWrites();
  }

  @Test
  void changedSuppliedReceiptOrLostCurrentActorRefusesBeforeDelivery() {
    var f = new Fixture();
    f.settle();
    var changed =
        new DevInitialDraftCreationReceipt(
            f.initial.request(),
            f.initial.target(),
            UUID.randomUUID(),
            DIGEST,
            f.grant.digest(),
            f.initial.source(),
            f.initial.worldIntakeRequestId());
    assertThatThrownBy(() -> f.driver.deliverInitialDraftSource("creator", changed))
        .isInstanceOf(IllegalStateException.class);
    when(f.operator.readLocalCustody(
            eq("creator"), any(), eq(f.initial.request().action()), any(), any()))
        .thenReturn(Optional.of(f.settled))
        .thenReturn(Optional.empty());
    assertThatThrownBy(() -> f.driver.deliverInitialDraftSource("creator", f.initial))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.delivery);
    f.noNewOwnerWrites();
  }

  @Test
  void exactSettledReceiptIsRecheckedOnEveryRetryWithoutCreatingOrClaiming() {
    var f = new Fixture();
    f.settle();
    var exact = mock(WorldAuthoredVersionIdentityEvidence.Result.class);
    when(f.delivery.deliver(f.initial)).thenReturn(exact);
    assertThat(f.driver.deliverInitialDraftSource("creator", f.initial)).isSameAs(exact);
    assertThat(f.driver.deliverInitialDraftSource("creator", f.initial)).isSameAs(exact);
    verify(f.operator, times(4))
        .readLocalCustody(eq("creator"), any(), eq(f.initial.request().action()), any(), any());
    verify(f.drafts, times(2)).read(f.initial.request());
    verify(f.delivery, times(2)).deliver(f.initial);
    f.noNewOwnerWrites();
  }

  /** The fixture grant expired long ago, as after a request that never reached Game Design. */
  @Test
  void anExpiredHeldRequestIsDecidedByGameDesignAndNeverSentAsANewCreation() {
    var f = new Fixture();
    var request = f.initial.request();
    var held = new DevOperatorCustody(f.grant, DevOperatorCustody.Outcome.HELD, null);
    when(f.operator.readLocalCustody(eq("creator"), any(), eq(request.action()), any(), any()))
        .thenReturn(Optional.of(held))
        .thenReturn(Optional.of(held), Optional.of(f.settled));
    when(f.drafts.resolveExpired(request))
        .thenReturn(
            new DevInitialDraftOutcome.Refused(
                request, f.grant.digest(), f.grant.validBeforeEpochMillis()))
        .thenReturn(new DevInitialDraftOutcome.Created(f.initial));
    assertThatThrownBy(() -> f.driver.resumeInitialDraft("creator", request))
        .isInstanceOf(AccountDevAuthoringPhaseDriver.InitialDraftNotApplied.class);
    assertThat(f.driver.resumeInitialDraft("creator", request)).isEqualTo(f.initial);
    f.noNewOwnerWrites();
  }

  private static final class Fixture {
    final AccountDevOperatorAuthority operator = mock(AccountDevOperatorAuthority.class);
    final AccountDevInitialDraftClient drafts = mock(AccountDevInitialDraftClient.class);
    final AccountDevInitialDraftSourceDeliveryClient delivery =
        mock(AccountDevInitialDraftSourceDeliveryClient.class);
    final DevInitialDraftCreationReceipt initial;
    final DevOperatorGrant grant;
    final DevOperatorCustody settled;
    final AccountDevAuthoringPhaseDriver driver =
        new AccountDevAuthoringPhaseDriver(
            true,
            "playable-dev",
            mock(AccountControlUiActorService.class),
            mock(AccountHostedTermsService.class),
            mock(AccountTenantCreationCoordinator.class),
            mock(AccountDevNonpaidCompletionPolicy.class),
            mock(AccountTenantCreationDispatchRepository.class),
            mock(GameDesignOriginalTenantCreationOutcomeClient.class),
            operator,
            drafts,
            delivery,
            mock(AccountDevReviewedDraftPhase.class),
            mock(DSLContext.class),
            mock(PlatformTransactionManager.class));

    Fixture() {
      UUID request = UUID.randomUUID(), accountOp = UUID.randomUUID(), actor = UUID.randomUUID();
      UUID operation = UUID.randomUUID(),
          tenant = UUID.randomUUID(),
          registration = UUID.randomUUID();
      var birth =
          new FreshTenantCreationEvidence(
              1,
              "playable-dev",
              request,
              operation,
              DIGEST,
              tenant,
              1L,
              "dev-tenant",
              "NEW_GAME_ROW",
              GameTenantCreationDigest.evidenceDigest(
                  "playable-dev",
                  request,
                  operation,
                  DIGEST,
                  tenant,
                  1L,
                  "dev-tenant",
                  "NEW_GAME_ROW"));
      var original =
          new DevInitialDraftCreationRequest(
              UUID.randomUUID(),
              UUID.randomUUID(),
              new Binding("playable-dev", request, accountOp, actor, DIGEST, DIGEST),
              birth,
              DIGEST,
              "Draft",
              registration,
              "tenant",
              "two-room",
              "Two Room");
      grant = new DevOperatorGrant(original.action(), UUID.randomUUID(), DIGEST, 12345);
      UUID sourceOp = UUID.randomUUID();
      String sourceDigest =
          AuthoredWorldSourceDigest.requestDigest(
              "playable-dev", registration, tenant, "tenant", "two-room", "Two Room");
      var source =
          new AuthoredWorldSourceEvidence(
              1,
              "playable-dev",
              registration,
              sourceOp,
              sourceDigest,
              tenant,
              "tenant",
              "two-room",
              "Two Room",
              1L,
              "dev-tenant",
              "NEW_GAME_ROW",
              AuthoredWorldSourceDigest.evidenceDigest(
                  "playable-dev",
                  registration,
                  sourceOp,
                  sourceDigest,
                  tenant,
                  "tenant",
                  "two-room",
                  "Two Room",
                  1L,
                  "dev-tenant",
                  "NEW_GAME_ROW"));
      initial =
          new DevInitialDraftCreationReceipt(
              original,
              new TargetProof(
                  tenant, UUID.randomUUID(), 2L, "dev-tenant", 1L, "dev-tenant", "NEW_GAME_ROW"),
              UUID.randomUUID(),
              DIGEST,
              grant.digest(),
              source,
              UUID.randomUUID());
      settled =
          new DevOperatorCustody(grant, DevOperatorCustody.Outcome.COMMITTED, initial.digest());
    }

    void settle() {
      when(operator.readLocalCustody(
              eq("creator"), any(), eq(initial.request().action()), any(), any()))
          .thenReturn(Optional.of(settled));
      when(drafts.read(initial.request())).thenReturn(initial);
    }

    void noNewOwnerWrites() {
      verify(drafts, never()).create(any());
      verify(operator, never()).claim(any(), any(), any(), any(), any());
    }
  }
}
