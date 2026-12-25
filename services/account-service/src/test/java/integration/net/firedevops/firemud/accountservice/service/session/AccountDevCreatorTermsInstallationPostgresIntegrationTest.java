package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartyRepository;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsEnvironmentBinding.CurrentEnvironmentBoundary;
import net.firedevops.firemud.accountservice.hostedterms.IndividualHostedTermsAcceptance;
import net.firedevops.firemud.accountservice.repository.AccountTenantCreationBootstrapOperationRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.service.session.AccountDevCreatorTermsInstallation.Answer;
import net.firedevops.firemud.accountservice.service.session.AccountDevCreatorTermsInstallation.Shown;
import net.firedevops.firemud.accountservice.service.session.AccountDevCreatorTermsInstallation.Terms;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real Account schema, terms owner and party owner. The wording, operator and policy are test
 * values. Sign-in is not exercised here; the Account id stands for its authenticated result.
 */
@Testcontainers(disabledWithoutDocker = true)
class AccountDevCreatorTermsInstallationPostgresIntegrationTest {
  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @TempDir Path temporary;

  private AccountControlUiOwnerSourcesFixture fixture;
  private CurrentEnvironmentBoundary boundary;
  private UUID creator;

  @BeforeEach
  void newCreatorWithoutPartyOrTerms() throws Exception {
    fixture =
        new AccountControlUiOwnerSourcesFixture(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), temporary, true);
    boundary = AccountControlUiOwnerSourcesFixture.testBoundary("test-terms-installation");
    creator = newAccount();
  }

  @Test
  void anExplicitAnswerToTheShownTermsMakesTheCreatorCurrentAndRepeatsReturnTheOriginal() {
    var terms = terms("Test terms");
    var installation = installation(terms);
    var shown = installation.show(creator);
    assertThat(shown.accountId()).isEqualTo(creator);
    assertThat(shown.document()).isEqualTo(terms.document());
    assertThat(shown.operatorLegalIdentity()).isEqualTo(terms.operatorLegalIdentity());
    assertThat(shown.adultStatement()).isEqualTo(terms.adultStatement());
    // Showing the terms records nothing about the creator.
    assertThat(count("account_individual_creator_party_sources", creator)).isZero();
    assertThatThrownBy(() ->
            installation
                .hostedTerms()
                .requireCurrentnessForCurrentEnvironment(shown.creatorPartyId()))
        .isInstanceOf(RuntimeException.class);

    var answer = answer(shown, true, true);
    var accepted = installation.accept(creator, UUID.randomUUID(), answer);
    var current =
        installation
            .hostedTerms()
            .requireCurrentnessForCurrentEnvironment(shown.creatorPartyId())
            .terms();
    assertThat(current.accountId()).isEqualTo(creator);
    assertThat(current.acceptanceEvidenceId()).isEqualTo(accepted.evidenceId());
    assertThat(current.currentVersionId()).isEqualTo(shown.termsVersionId());

    // A retry, also after a restart and a new sign-in, keeps the original version and acceptance.
    var restarted = installation(terms);
    assertThat(restarted.show(creator).termsVersionId()).isEqualTo(shown.termsVersionId());
    assertThat(restarted.accept(creator, UUID.randomUUID(), answer)).isEqualTo(accepted);
    assertThat(count("account_individual_creator_party_sources", creator)).isEqualTo(1);
    assertThat(count("account_individual_hosted_terms_acceptances", creator)).isEqualTo(1);
  }

  @Test
  void overlappingRepeatsOfOneAnswerAllReturnTheSameAcceptance() throws Exception {
    var installation = installation(terms("Test terms"));
    var answer = answer(installation.show(creator), true, true);
    var start = new CountDownLatch(1);
    try (var callers = Executors.newFixedThreadPool(4)) {
      var results = new ArrayList<Future<IndividualHostedTermsAcceptance>>();
      for (int caller = 0; caller < 4; caller++) {
        results.add(
            callers.submit(() -> {
              start.await();
              return installation.accept(creator, UUID.randomUUID(), answer);
            }));
      }
      start.countDown();
      var first = results.getFirst().get();
      for (var result : results) assertThat(result.get()).isEqualTo(first);
    }
    assertThat(count("account_individual_hosted_terms_acceptances", creator)).isEqualTo(1);
  }

  @Test
  void aMissingAnswerAStaleScreenOrAnotherAccountRecordsNothing() {
    var installation = installation(terms("Test terms"));
    var shown = installation.show(creator);
    UUID signIn = UUID.randomUUID();
    var stale =
        new Shown(
            shown.accountId(),
            shown.creatorPartyId(),
            shown.termsVersionId(),
            "sha256:" + "0".repeat(64),
            shown.document(),
            shown.operatorLegalIdentity(),
            shown.operatorIdentityVersion(),
            shown.adultStatement(),
            shown.adultStatementDigest());
    for (var refused :
        new Answer[] {
          answer(shown, false, true), answer(shown, true, false), answer(stale, true, true)
        }) {
      assertThatThrownBy(() -> installation.accept(creator, signIn, refused))
          .isInstanceOf(IllegalStateException.class);
    }
    UUID other = newAccount();
    var own = answer(shown, true, true);
    assertThatThrownBy(() -> installation.accept(other, signIn, own))
        .isInstanceOf(IllegalStateException.class);
    assertThat(count("account_individual_creator_party_sources", creator)).isZero();
    assertThat(count("account_individual_creator_party_sources", other)).isZero();

    var accepted = installation.accept(creator, signIn, own);
    // Another creator cannot reuse the first creator's acceptance request.
    var otherShown = installation.show(other);
    var reused =
        new Answer(
            own.acceptanceRequestId(),
            otherShown.creatorPartyId(),
            otherShown.termsVersionId(),
            otherShown.documentDigest(),
            otherShown.operatorLegalIdentity(),
            otherShown.operatorIdentityVersion(),
            otherShown.adultStatementDigest(),
            true,
            true);
    assertThatThrownBy(() -> installation.accept(other, signIn, reused))
        .isInstanceOf(IllegalStateException.class);
    assertThat(accepted.accountId()).isEqualTo(creator);
    assertThat(count("account_individual_creator_party_sources", other)).isZero();
  }

  @Test
  void changedWordingIsRefusedForTheSameInstallAndNothingRunsOutsidePlayableDev() {
    var original = terms("Test terms");
    var installed = installation(original).install();
    var changed =
        new Terms(
            original.publicationRequestId(),
            original.bindingRequestId(),
            original.hostedScopeId(),
            original.operatorLegalIdentity(),
            original.operatorIdentityVersion(),
            "Changed test terms".getBytes(StandardCharsets.UTF_8),
            original.publicationEvidenceReference(),
            original.noticeEvidenceReference(),
            original.effectiveAt(),
            original.adultStatement(),
            original.adultStatementPolicyReference(),
            original.adultStatementPolicyVersion());
    assertThatThrownBy(() -> installation(changed).install()).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> installation(adult(original, "Changed statement", 1L)).install())
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> installation(adult(original, original.adultStatement(), 2L)).install())
        .isInstanceOf(RuntimeException.class);
    assertThat(installation(original).install()).isEqualTo(installed);
    assertThatThrownBy(() -> installation(false, "playable-dev", original))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> installation(true, "production", original))
        .isInstanceOf(IllegalStateException.class);
  }

  private static Terms adult(Terms terms, String statement, long policyVersion) {
    return new Terms(
        terms.publicationRequestId(),
        terms.bindingRequestId(),
        terms.hostedScopeId(),
        terms.operatorLegalIdentity(),
        terms.operatorIdentityVersion(),
        terms.document(),
        terms.publicationEvidenceReference(),
        terms.noticeEvidenceReference(),
        terms.effectiveAt(),
        statement,
        terms.adultStatementPolicyReference(),
        policyVersion);
  }

  private static Answer answer(Shown shown, boolean adult, boolean accepts) {
    return new Answer(
        UUID.randomUUID(),
        shown.creatorPartyId(),
        shown.termsVersionId(),
        shown.documentDigest(),
        shown.operatorLegalIdentity(),
        shown.operatorIdentityVersion(),
        shown.adultStatementDigest(),
        adult,
        accepts);
  }

  private static Terms terms(String document) {
    return new Terms(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        "Test-only Operator",
        1L,
        document.getBytes(StandardCharsets.UTF_8),
        "test-only-publication",
        "test-only-notice",
        Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.MICROS),
        "Test-only adult statement",
        "test-only-adult-policy",
        1L);
  }

  private AccountDevCreatorTermsInstallation installation(Terms terms) {
    return installation(true, "playable-dev", terms);
  }

  private AccountDevCreatorTermsInstallation installation(
      boolean enabled, String namespace, Terms terms) {
    return new AccountDevCreatorTermsInstallation(
        enabled,
        namespace,
        terms,
        fixture.dsl,
        new IndividualCreatorPartyRepository(
            fixture.dsl,
            new FreshTenantIdentityAssociationRepository(fixture.dsl, "playable-dev"),
            new AccountTenantCreationBootstrapOperationRepository(fixture.dsl)),
        () -> boundary,
        fixture.manager);
  }

  private UUID newAccount() {
    return fixture.tx(() -> {
      var account = new Account();
      String suffix = UUID.randomUUID().toString();
      account.setUsername("creator-" + suffix);
      account.setEmail(suffix + "@example.test");
      account.setPasswordHash("test-only-disabled-password");
      account.setLoginAuthModes("EMAIL_OTP");
      return fixture.accounts.save(account).getAccountUuid();
    });
  }

  private int count(String table, UUID account) {
    return fixture
        .dsl
        .fetchSingle("SELECT count(*) FROM " + table + " WHERE account_uuid = ?", account)
        .get(0, Integer.class);
  }
}
