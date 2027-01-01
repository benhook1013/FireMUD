package net.firedevops.firemud.accountservice.service.session;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.AccountServiceApplication;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartyRepository;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementRequest;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsRepository;
import net.firedevops.firemud.accountservice.repository.AccountCapacityRefusalBudgetRepository;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtJwksPublicationRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCreationBootstrapOperationRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import org.jooq.DSLContext;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Starts the real Account application over the database of an {@link
 * AccountControlUiOriginalOrderFixture}, whose signer it then uses. Only Kubernetes is a double:
 * its API, the ConfigMap and the validator Pods it would list.
 */
public final class AccountFirstWalkApplicationFixture {
  /** Someone who can sign in with an email address and a password or one-time code. */
  public record Player(UUID accountId, String email) {}

  private final AccountControlUiOriginalOrderFixture original;

  public AccountFirstWalkApplicationFixture(AccountControlUiOriginalOrderFixture original) {
    this.original = Objects.requireNonNull(original);
  }

  /** The database schema that both the fixture and the application use. */
  public String schema() {
    return Objects.requireNonNull(
            original.receivingSources().dsl.fetchValue("SELECT current_schema()"))
        .toString();
  }

  public ConfigurableApplicationContext start(
      TypeExcludeFilter productionOnly, List<String> arguments) {
    return new SpringApplicationBuilder(AccountServiceApplication.class)
        .initializers(context -> kubernetes((GenericApplicationContext) context, productionOnly))
        .run(arguments.toArray(String[]::new));
  }

  /** The public key set that Account has published. */
  public byte[] publicJwks() throws IOException {
    return Files.readAllBytes(original.signerFixture.publicRoot.resolve("jwks.json"));
  }

  /** The launched tenant's nonpaid entitlement, with the limits of an ordinary first walk. */
  public void provisionDemo(ConfigurableApplicationContext account) {
    var creation = original.creationEvidence();
    var request =
        new DemoTenantEntitlementRequest(
            UUID.randomUUID(),
            creation.canonicalTenantId(),
            creation.creationRequestId(),
            creation.requestDigest(),
            null,
            null,
            null,
            true,
            true,
            true,
            true,
            new DemoTenantEntitlementRequest.Quotas(16, 1, 64L * 1024 * 1024));
    new TransactionTemplate(account.getBean(PlatformTransactionManager.class))
        .executeWithoutResult(ignored -> {
          account
              .getBean(AccountDemoTenantEntitlementRepository.class)
              .provision(request, creation);
          new AccountCapacityRefusalBudgetRepository(account.getBean(DSLContext.class))
              .provision(creation.canonicalTenantId(), 16);
        });
  }

  /** The creator who owns the launched world; signs in with {@link #oneTimeCode}. */
  public Player creator() {
    var account = original.receivingSources().account;
    return new Player(account.getAccountUuid(), account.getEmail());
  }

  /** Stores one code for the creator as if it had been mailed. */
  public void oneTimeCode(String code) {
    original.receivingSources().installGlobalOtp(original.receivingSources().account, code);
  }

  /** Someone else, enrolled by Account's own owner, who signs in with this password. */
  public Player player(String password) {
    var account = original.prepareReceivingAccount(password);
    return new Player(account.getAccountUuid(), account.getEmail());
  }

  /**
   * The records that authoring this world through Account from its first request would have left:
   * the creator's acceptance of this installation's terms and the settled initial Draft. The
   * completed tenant creation is already retained by the launch. Every owner that reads these
   * checks them as usual.
   */
  public void retainAuthoring(
      ConfigurableApplicationContext account,
      AuthoredWorldSourceEvidence source,
      UUID version,
      long versionRow,
      UUID intakeRequest) {
    acceptInstalledTerms(account);
    var sources = original.receivingSources();
    sources.tx(() -> {
      var dsl = sources.dsl;
      dsl.execute("SET LOCAL session_replication_role = replica");
      var launch =
          dsl.fetchSingle(
              "SELECT * FROM account_dev_operator_operations WHERE kind = 'LAUNCH_FIRST_WALK'");
      var creation = original.creationEvidence();
      String completed = launch.get("tenant_creation_receipt_digest", String.class);
      var request =
          new DevInitialDraftCreationRequest(
              UUID.randomUUID(),
              UUID.randomUUID(),
              new Binding(
                  creation.targetNamespace(),
                  creation.creationRequestId(),
                  launch.get("tenant_creation_operation_id", UUID.class),
                  launch.get("actor_account_uuid", UUID.class),
                  creation.requestDigest(),
                  completed),
              creation,
              completed,
              "First walk",
              source.registrationRequestId(),
              source.tenantSlug(),
              source.worldSlug(),
              source.worldDisplayName());
      var action = request.action();
      var grant =
          new DevOperatorGrant(
              action,
              launch.get("token_jti", UUID.class),
              launch.get("authority_digest", String.class),
              launch.get("valid_before_epoch_millis", Long.class));
      var receipt =
          new DevInitialDraftCreationReceipt(
              request,
              new TargetProof(
                  creation.canonicalTenantId(),
                  version,
                  versionRow,
                  creation.sourceGameTenantKey(),
                  creation.sourceGameRowId(),
                  creation.sourceGameTenantKey(),
                  creation.provenanceKind()),
              UUID.randomUUID(),
              completed,
              grant.digest(),
              source,
              intakeRequest);
      dsl.execute(
          """
          INSERT INTO account_dev_operator_operations
              (operator_operation_id, kind, target_operation_id, tenant_creation_operation_id,
               tenant_uuid, actor_account_uuid, tenant_creation_receipt_digest, request_digest,
               action_bytes, action_digest, canonical_request, owner_request, token_jti,
               authority_payload, authority_digest, valid_before_epoch_millis, grant_bytes,
               grant_digest)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          """,
          action.operatorOperationId(),
          action.kind().name(),
          action.targetOperationId(),
          action.tenantCreationOperationId(),
          action.tenantId(),
          action.actorAccountId(),
          action.tenantCreationReceiptDigest(),
          action.requestDigest(),
          action.canonicalBytes(),
          action.digest(),
          request.canonicalBytes(),
          request.canonicalBytes(),
          grant.tokenJti(),
          launch.get("authority_payload", byte[].class),
          grant.authorityDigest(),
          grant.validBeforeEpochMillis(),
          grant.canonicalBytes(),
          grant.digest());
      dsl.execute(
          "INSERT INTO account_dev_operator_sources SELECT ?, source_key, source_evidence"
              + " FROM account_dev_operator_sources WHERE operator_operation_id = ?",
          action.operatorOperationId(),
          launch.get("operator_operation_id", UUID.class));
      dsl.execute(
          "INSERT INTO account_dev_operator_settlements"
              + " (operator_operation_id, action_digest, outcome, receipt_bytes, receipt_digest)"
              + " VALUES (?, ?, 'COMMITTED', ?, ?)",
          action.operatorOperationId(),
          action.digest(),
          receipt.canonicalBytes(),
          receipt.digest());
      return null;
    });
  }

  /** The fixture's creator party accepts the terms that this application itself installed. */
  private void acceptInstalledTerms(ConfigurableApplicationContext account) {
    var shown = account.getBean(AccountDevCreatorTermsInstallation.class).install();
    var sources = original.receivingSources();
    UUID creator = sources.account.getAccountUuid();
    UUID party =
        sources
            .dsl
            .fetchSingle(
                "SELECT creator_party_id FROM account_individual_creator_party_sources"
                    + " WHERE account_uuid = ?",
                creator)
            .get(0, UUID.class);
    UUID request = UUID.randomUUID();
    var action =
        new AccountHostedTermsService.AcceptanceAction(
            request,
            true,
            creator,
            party,
            shown.hostedScopeId(),
            shown.versionId(),
            shown.documentDigest(),
            shown.operatorLegalIdentity(),
            shown.operatorIdentityVersion(),
            "test-only-affirmative-action",
            1L,
            OffsetDateTime.now(ZoneOffset.UTC));
    new AccountHostedTermsService(
            sources.manager,
            new HostedTermsRepository(sources.dsl),
            new IndividualCreatorPartyRepository(
                sources.dsl,
                new FreshTenantIdentityAssociationRepository(
                    sources.dsl, original.creationEvidence().targetNamespace()),
                new AccountTenantCreationBootstrapOperationRepository(sources.dsl)),
            sources.fences,
            ignored -> {
              throw new IllegalStateException("Nothing is published here");
            },
            ignored -> action)
        .accept(request);
  }

  private void kubernetes(GenericApplicationContext context, TypeExcludeFilter productionOnly) {
    context.getBeanFactory().registerSingleton("productionClassesOnly", productionOnly);
    var signer = original.signerFixture;
    context.registerBean(
        "accountJwtSignerMaterializerTrustBinding",
        AccountJwtSignerMaterializerTrustBinding.class,
        () -> signer.trust);
    context.registerBean(
        "accountPublicJwksApiBinding", AccountJwtJwksApiBinding.class, () -> signer.api);
    context.registerBean(
        "accountPublicJwksClient", AccountJwtJwksConfigMapClient.class, () -> signer.client);
    context.registerBean(
        "accountJwtValidatorInventory",
        AccountJwtValidatorInventorySource.class,
        () -> signer.inventory);
    context.registerBean(
        "accountJwtPrepublication",
        AccountJwtJwksPrepublicationService.class,
        () ->
            new AccountJwtJwksPrepublicationService(
                context.getBean(AccountJwtSignerDesiredStateRepository.class),
                context.getBean(AccountJwtJwksPublicationRepository.class),
                signer.trust,
                signer.client,
                context.getBean(PlatformTransactionManager.class),
                new AccountJwtJwksPrepublicationService.MountedProjection(
                    signer.privateRoot,
                    Path.of("pending.key"),
                    signer.publicRoot,
                    Path.of("jwks.json"),
                    Path.of("jwt-generation.json"))));
    context.registerBean(
        "firstWalkControlUiSigner",
        AccountControlUiSignerOwner.class,
        () ->
            new AccountControlUiSignerOwner(
                context.getBean(AccountJwtSignerDesiredStateRepository.class),
                signer.trust,
                signer.api,
                signer.privateRoot,
                signer.publicRoot));
    context.registerBean(
        "accountGameplayLoginSigner",
        AccountGameplayDelegationSigner.class,
        () ->
            new AccountGameplayDelegationSigner(
                context.getBean(AccountGameplayDelegationIssuanceRepository.class),
                context.getBean(AccountJwtSignerDesiredStateRepository.class),
                signer.trust,
                signer.api,
                context.getBean(AccountJwtJwksTrustedSource.class),
                context.getBean(AccountGameplayDelegationResponseEnvelopeService.class),
                context.getBean("transactionManager", PlatformTransactionManager.class),
                Clock.systemUTC(),
                signer.privateRoot,
                Path.of("current.key"),
                signer.publicRoot,
                Path.of("jwks.json")));
  }
}
