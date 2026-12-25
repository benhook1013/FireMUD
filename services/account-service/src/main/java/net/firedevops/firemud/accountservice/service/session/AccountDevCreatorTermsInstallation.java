package net.firedevops.firemud.accountservice.service.session;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartyRepository;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartySource;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartySource.VerificationStatus;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService.AcceptanceAction;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService.CurrentEnvironmentBoundaryAuthority;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService.PublicationEvidence;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsCatalogVersion;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsEncoding;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsEnvironmentBinding;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsEnvironmentBindingRepository;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsRepository;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsRepository.PublicationStatus;
import net.firedevops.firemud.accountservice.hostedterms.IndividualHostedTermsAcceptance;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Playable-dev creator terms. The installer supplies every word the creator sees and names the
 * operator and the adult-statement policy; this class invents none of them. A creator's own
 * statement counts as verification only here. Hosted deployments still need their approved
 * verification.
 *
 * <p>One installation publishes one initial terms text. Changing the text needs a new playable-dev
 * install.
 */
final class AccountDevCreatorTermsInstallation {
  /** Installer-supplied inputs, fixed for the life of the install. */
  record Terms(
      UUID publicationRequestId,
      UUID bindingRequestId,
      UUID hostedScopeId,
      String operatorLegalIdentity,
      long operatorIdentityVersion,
      byte[] document,
      String publicationEvidenceReference,
      String noticeEvidenceReference,
      Instant effectiveAt,
      String adultStatement,
      String adultStatementPolicyReference,
      long adultStatementPolicyVersion) {
    static final int MAX_DOCUMENT_BYTES = 256 * 1024;
    static final int MAX_STATEMENT_BYTES = 4096;

    Terms {
      HostedTermsEncoding.requireUuid(bindingRequestId, "environment binding request");
      HostedTermsEncoding.requireUuid(publicationRequestId, "publication request");
      if (publicationRequestId.equals(bindingRequestId)) throw unavailable();
      document = HostedTermsEncoding.requireDocument(document);
      if (document.length > MAX_DOCUMENT_BYTES) throw unavailable();
      adultStatement = HostedTermsEncoding.requireText(adultStatement, MAX_STATEMENT_BYTES);
      adultStatementPolicyReference =
          HostedTermsEncoding.requireText(adultStatementPolicyReference, 512);
      if (adultStatementPolicyVersion <= 0) throw unavailable();
      // The existing owner evidence record checks the remaining publication inputs.
      evidence(
          hostedScopeId,
          operatorLegalIdentity,
          operatorIdentityVersion,
          document,
          publicationEvidenceReference,
          noticeEvidenceReference,
          effectiveAt);
    }

    @Override
    public byte[] document() {
      return document.clone();
    }

    String adultStatementDigest() {
      return HostedTermsEncoding.digest(adultStatement.getBytes(StandardCharsets.UTF_8));
    }

    /** Every adult-statement input, so the retained environment binding refuses a change. */
    private String adultPolicyDigest() {
      var policy =
          adultStatementDigest()
              + "/"
              + adultStatementPolicyVersion
              + "/"
              + adultStatementPolicyReference;
      return HostedTermsEncoding.digest(policy.getBytes(StandardCharsets.UTF_8));
    }

    private PublicationEvidence evidence() {
      return evidence(
          hostedScopeId,
          operatorLegalIdentity,
          operatorIdentityVersion,
          document,
          publicationEvidenceReference,
          noticeEvidenceReference,
          effectiveAt);
    }

    private static PublicationEvidence evidence(
        UUID scope,
        String operator,
        long operatorVersion,
        byte[] document,
        String publication,
        String notice,
        Instant effectiveAt) {
      return new PublicationEvidence(
          scope,
          operator,
          operatorVersion,
          document,
          HostedTermsCatalogVersion.Materiality.INITIAL,
          null,
          null,
          publication,
          1L,
          notice,
          1L,
          effectiveAt);
    }
  }

  /** Exactly what the signed-in creator must be shown before accepting. */
  record Shown(
      UUID accountId,
      UUID creatorPartyId,
      UUID termsVersionId,
      String documentDigest,
      byte[] document,
      String operatorLegalIdentity,
      long operatorIdentityVersion,
      String adultStatement,
      String adultStatementDigest) {
    Shown {
      document = document.clone();
    }

    @Override
    public byte[] document() {
      return document.clone();
    }
  }

  /** The creator's own answer. Each shown value is repeated so a stale screen cannot accept. */
  record Answer(
      UUID acceptanceRequestId,
      UUID creatorPartyId,
      UUID termsVersionId,
      String documentDigest,
      String operatorLegalIdentity,
      long operatorIdentityVersion,
      String adultStatementDigest,
      boolean confirmsAdultStatement,
      boolean acceptsTerms) {
    Answer {
      HostedTermsEncoding.requireUuid(acceptanceRequestId, "acceptance request");
      HostedTermsEncoding.requireUuid(creatorPartyId, "creator party");
      HostedTermsEncoding.requireUuid(termsVersionId, "terms version");
      HostedTermsEncoding.requireDigest(documentDigest);
      HostedTermsEncoding.requireText(operatorLegalIdentity, 2048);
      HostedTermsEncoding.requireDigest(adultStatementDigest);
      if (operatorIdentityVersion <= 0) throw unavailable();
    }
  }

  private final Terms installed;
  private final DSLContext dsl;
  private final HostedTermsRepository repository;
  private final IndividualCreatorPartyRepository parties;
  private final CurrentEnvironmentBoundaryAuthority environment;
  private final AccountHostedTermsService terms;
  private final TransactionTemplate transaction;
  private final ConcurrentHashMap<UUID, AcceptanceAction> answers = new ConcurrentHashMap<>();

  AccountDevCreatorTermsInstallation(
      boolean enabled,
      String namespace,
      Terms installed,
      DSLContext dsl,
      IndividualCreatorPartyRepository parties,
      CurrentEnvironmentBoundaryAuthority environment,
      PlatformTransactionManager transactions) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) throw unavailable();
    this.installed = Objects.requireNonNull(installed);
    this.dsl = Objects.requireNonNull(dsl);
    this.parties = Objects.requireNonNull(parties);
    this.environment = Objects.requireNonNull(environment);
    repository = new HostedTermsRepository(dsl);
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    terms =
        new AccountHostedTermsService(
            transactions,
            repository,
            parties,
            new DraftAuthorizationFenceRepository(dsl),
            this::publicationEvidence,
            this::acceptanceAction,
            new HostedTermsEnvironmentBindingRepository(dsl),
            this::bindingEvidence,
            environment);
  }

  /** The one terms owner that every other playable-dev Account owner must share. */
  AccountHostedTermsService hostedTerms() {
    return terms;
  }

  /**
   * Publishes the installer's terms and connects them to this environment. Repeats return the
   * original version; different terms under the same install are refused.
   */
  HostedTermsCatalogVersion install() {
    var published = published();
    var binding = terms.publishEnvironmentBinding(installed.bindingRequestId());
    if (binding.status() != HostedTermsEnvironmentBindingRepository.PublicationStatus.COMMITTED
        || !published.versionId().equals(binding.candidate().catalogVersionId())) {
      throw unavailable();
    }
    return published;
  }

  /** Reads what to show this Account. It registers no party and accepts nothing. */
  Shown show(UUID authenticatedAccount) {
    var current = install();
    return new Shown(
        authenticatedAccount,
        partyId(authenticatedAccount),
        current.versionId(),
        current.documentDigest(),
        current.documentBytes(),
        current.operatorLegalIdentity(),
        current.operatorIdentityVersion(),
        installed.adultStatement(),
        installed.adultStatementDigest());
  }

  /**
   * Records the signed-in creator's explicit answer to exactly what was shown. The same acceptance
   * request returns its original result.
   */
  IndividualHostedTermsAcceptance accept(
      UUID authenticatedAccount, UUID signInRequestId, Answer answer) {
    HostedTermsEncoding.requireUuid(signInRequestId, "sign-in request");
    Objects.requireNonNull(answer);
    var shown = show(authenticatedAccount);
    if (!answer.confirmsAdultStatement()
        || !answer.acceptsTerms()
        || !shown.creatorPartyId().equals(answer.creatorPartyId())
        || !shown.termsVersionId().equals(answer.termsVersionId())
        || !shown.documentDigest().equals(answer.documentDigest())
        || !shown.operatorLegalIdentity().equals(answer.operatorLegalIdentity())
        || shown.operatorIdentityVersion() != answer.operatorIdentityVersion()
        || !shown.adultStatementDigest().equals(answer.adultStatementDigest())) {
      throw unavailable();
    }
    return record(authenticatedAccount, signInRequestId, answer, shown);
  }

  /** One at a time, so an overlapping repeat waits and then reads the original result. */
  private synchronized IndividualHostedTermsAcceptance record(
      UUID authenticatedAccount, UUID signInRequestId, Answer answer, Shown shown) {
    var recorded = recorded(answer.acceptanceRequestId());
    if (recorded != null) {
      if (!authenticatedAccount.equals(recorded.accountId())
          || !shown.creatorPartyId().equals(recorded.creatorPartyId())
          || !shown.termsVersionId().equals(recorded.termsVersionId())) {
        throw unavailable();
      }
      return recorded;
    }
    transaction.executeWithoutResult(ignored ->
        parties.registerInitial(
            new IndividualCreatorPartySource(
                shown.creatorPartyId(),
                authenticatedAccount,
                VerificationStatus.VERIFIED,
                1L,
                installed.adultStatementPolicyReference(),
                installed.adultStatementPolicyVersion(),
                "playable-dev-creator-statement/"
                    + shown.adultStatementDigest()
                    + "/"
                    + answer.acceptanceRequestId(),
                1L,
                1L)));
    var action =
        new AcceptanceAction(
            answer.acceptanceRequestId(),
            true,
            authenticatedAccount,
            shown.creatorPartyId(),
            installed.hostedScopeId(),
            shown.termsVersionId(),
            shown.documentDigest(),
            shown.operatorLegalIdentity(),
            shown.operatorIdentityVersion(),
            "playable-dev-operator-sign-in/" + signInRequestId,
            1L,
            databaseNow());
    if (answers.putIfAbsent(action.actionRequestId(), action) != null) throw unavailable();
    try {
      return terms.accept(action.actionRequestId());
    } finally {
      answers.remove(action.actionRequestId(), action);
    }
  }

  /** One individual party for each Account, so a caller cannot choose another party. */
  static UUID partyId(UUID account) {
    HostedTermsEncoding.requireUuid(account, "authenticated Account");
    return UUID.nameUUIDFromBytes(
        ("playable-dev-individual-creator-party/v1/" + account).getBytes(StandardCharsets.UTF_8));
  }

  private HostedTermsCatalogVersion published() {
    var result = terms.publish(installed.publicationRequestId());
    if (result.status() != PublicationStatus.COMMITTED) throw unavailable();
    return result.candidate();
  }

  private PublicationEvidence publicationEvidence(UUID request) {
    if (!installed.publicationRequestId().equals(request)) throw unavailable();
    return installed.evidence();
  }

  private AcceptanceAction acceptanceAction(UUID request) {
    var action = answers.get(request);
    if (action == null) throw unavailable();
    return action;
  }

  private HostedTermsEnvironmentBinding.PublicationEvidence bindingEvidence(UUID request) {
    if (!installed.bindingRequestId().equals(request)) throw unavailable();
    var current = published();
    return new HostedTermsEnvironmentBinding.PublicationEvidence(
        environment.currentBoundary().environmentBoundary(),
        current.hostedScopeId(),
        current.operatorLegalIdentity(),
        current.operatorIdentityVersion(),
        current.versionId(),
        current.sourceVersion(),
        AccountDevOperatorInvocation.URI,
        "playable-dev-terms-binding/" + request + "/" + installed.adultPolicyDigest(),
        null,
        null);
  }

  private IndividualHostedTermsAcceptance recorded(UUID request) {
    return transaction.execute(ignored -> repository.readAcceptanceByRequest(request).orElse(null));
  }

  private OffsetDateTime databaseNow() {
    var row = dsl.fetchOne("SELECT clock_timestamp() AS observed_at");
    if (row == null) throw unavailable();
    return Objects.requireNonNull(row.get("observed_at", OffsetDateTime.class));
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact playable-dev creator terms are unavailable");
  }
}
