package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import de.mkammerer.argon2.Argon2Factory;
import io.grpc.Context;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority;
import net.firedevops.firemud.accountservice.authordraft.AccountDraftSourceCompositionService;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.accountservice.creatorparty.CreatorPartyEncoding;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartyRepository;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartySource;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartySource.VerificationStatus;
import net.firedevops.firemud.accountservice.dto.AccountPlatformRestrictionBirthSource.Category;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.entity.AccountEmailLoginChallenge;
import net.firedevops.firemud.accountservice.entity.AccountLoginAuthModes;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsCatalogVersion;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsEncoding;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsEnvironmentBinding;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsEnvironmentBindingRepository;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsRepository;
import net.firedevops.firemud.accountservice.mapper.AccountMapper;
import net.firedevops.firemud.accountservice.repository.AccountAuditOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository;
import net.firedevops.firemud.accountservice.repository.AccountEmailLoginChallengeRepository;
import net.firedevops.firemud.accountservice.repository.AccountFreshEnrollmentPolicyRepository;
import net.firedevops.firemud.accountservice.repository.AccountFreshEnrollmentRepository;
import net.firedevops.firemud.accountservice.repository.AccountFreshEnrollmentRequest;
import net.firedevops.firemud.accountservice.repository.AccountJoinOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountMembershipPairAuthorityRepository;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionBirthRepository;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantAuthorityEventRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCreationBootstrapOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantEntitlementOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantMembershipRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantMembershipRoleSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.repository.RetainedSubscriptionEvidenceRepository;
import net.firedevops.firemud.accountservice.service.AccountCreatorMembershipSourceReader;
import net.firedevops.firemud.accountservice.service.AccountTenantCreationBootstrapAuthorizationSource;
import net.firedevops.firemud.accountservice.service.AccountTenantCreationBootstrapService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseCacheFixture;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAdmissionCoordinator;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.accountservice.service.session.AccountCoordinationPinnedConnectionProvider.AcknowledgementRequirements;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreatorDigest;
import net.firedevops.firemud.common.tenant.FreshTenantCreatorEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.test.ForkPostgresDatabaseTemplate.ConnectionSettings;
import net.firedevops.firemud.test.ForkPostgresDatabaseTemplate.Database;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.mapstruct.factory.Mappers;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Real Account source/auth owners with explicitly stipulated upstream creator/legal inputs. */
final class AccountControlUiOwnerSourcesFixture {
  private static final String CURRENT_CLONE_SCHEMA = "control_ui_owner_current";
  private static final String NAMESPACE = "control-ui-owner-proof";
  private static final String CONTROLLED_POLICY_SOURCE_ROOT =
      "/controlled-test/owner-protected-mount";
  static final List<String> HISTORICAL_MIGRATION_TARGETS =
      List.of("160.1", "1006", "1007", "1009", "1010");
  static final String CALLER =
      "spiffe://firemud/ns/control-ui-owner-proof/sa/logging-admin-service";
  public static final String OTP = "test-only-original-creator-otp";
  final DSLContext dsl;
  final TransactionTemplate transactions;
  final Account account;
  final AccountRepository accounts;
  final UUID tenant;
  final FreshTenantCreationEvidence creationEvidence;
  final UUID request = UUID.randomUUID(), callerContext = UUID.randomUUID();
  final AtomicReference<HostedTermsEnvironmentBinding.CurrentEnvironmentBoundary> boundary =
      new AtomicReference<>(testBoundary("test-production"));
  final AtomicInteger coordinationCalls = new AtomicInteger();
  final AccountEmailLoginChallengeRepository challenges;
  final AccountHostedTermsService terms;
  final AccountControlUiAuthority authority;
  final AccountControlUiIssuanceService service;
  final DataSourceTransactionManager manager;
  private final com.zaxxer.hikari.HikariDataSource compositionPool;
  private final DriverManagerDataSource migrationSource;
  private final String migrationSchema;
  final DraftAuthorizationFenceRepository fences;
  final AccountServiceImpl primary;
  final AccountPlatformRestrictionBirthRepository restrictionBirths;
  final AccountPlatformRestrictionOperationRepository restrictionOperations;

  /**
   * Reuses actual Account/source/auth owners while a composed test supplies signer/Redis owners.
   */
  AccountControlUiOwnerSourcesFixture(
      String jdbcUrl, String username, String password, Path root, boolean installNegativeIssuer)
      throws Exception {
    this(jdbcUrl, username, password, root, installNegativeIssuer, UUID.randomUUID());
  }

  AccountControlUiOwnerSourcesFixture(
      String jdbcUrl,
      String username,
      String password,
      Path root,
      boolean installNegativeIssuer,
      UUID tenant)
      throws Exception {
    this(jdbcUrl, username, password, root, installNegativeIssuer, tenant, null);
  }

  /**
   * Test-only predecessor frontier; production owners and the complete migration history remain
   * unchanged.
   */
  AccountControlUiOwnerSourcesFixture(
      String jdbcUrl,
      String username,
      String password,
      Path root,
      boolean installNegativeIssuer,
      UUID tenant,
      String migrationTarget)
      throws Exception {
    this(jdbcUrl, username, password, root, installNegativeIssuer, tenant, migrationTarget, false);
  }

  AccountControlUiOwnerSourcesFixture(
      String jdbcUrl,
      String username,
      String password,
      Path root,
      boolean installNegativeIssuer,
      UUID tenant,
      String migrationTarget,
      boolean ownedCompositionConnections)
      throws Exception {
    this(
        jdbcUrl,
        username,
        password,
        root,
        installNegativeIssuer,
        tenant,
        migrationTarget,
        ownedCompositionConnections,
        defaultCreation(tenant));
  }

  /** Shared immutable provenance must be supplied before any Account association is created. */
  AccountControlUiOwnerSourcesFixture(
      String jdbcUrl,
      String username,
      String password,
      Path root,
      boolean installNegativeIssuer,
      UUID tenant,
      String migrationTarget,
      boolean ownedCompositionConnections,
      FreshTenantCreationEvidence creationEvidence)
      throws Exception {
    this(
        jdbcUrl,
        username,
        password,
        root,
        installNegativeIssuer,
        tenant,
        migrationTarget,
        ownedCompositionConnections,
        creationEvidence,
        null);
  }

  /** Supplies an explicit shared abuse policy only for a proof that reaches credential owners. */
  AccountControlUiOwnerSourcesFixture(
      String jdbcUrl,
      String username,
      String password,
      Path root,
      boolean installNegativeIssuer,
      UUID tenant,
      String migrationTarget,
      boolean ownedCompositionConnections,
      FreshTenantCreationEvidence creationEvidence,
      AccountCredentialAbuseService credentialAbuse)
      throws Exception {
    this(
        new DriverManagerDataSource(jdbcUrl, username, password),
        root,
        installNegativeIssuer,
        tenant,
        migrationTarget,
        ownedCompositionConnections,
        creationEvidence,
        false,
        credentialAbuse,
        null);
  }

  /** Explicit disposable Cache and SQL custody for the negative global issuer proof. */
  static AccountControlUiOwnerSourcesFixture withPinnedCredentialCustody(
      String jdbcUrl,
      String username,
      String password,
      Path root,
      AccountCredentialAbuseCacheFixture cache)
      throws Exception {
    UUID tenant = UUID.randomUUID();
    return new AccountControlUiOwnerSourcesFixture(
        new DriverManagerDataSource(jdbcUrl, username, password),
        root,
        true,
        tenant,
        null,
        false,
        defaultCreation(tenant),
        false,
        null,
        Objects.requireNonNull(cache));
  }

  static void migrateCurrentTemplate(ConnectionSettings settings) {
    var dataSource = cloneDataSource(settings);
    dataSource.setSchema(CURRENT_CLONE_SCHEMA);
    migrationConfiguration(dataSource, CURRENT_CLONE_SCHEMA).load().migrate();
  }

  static AccountControlUiOwnerSourcesFixture fromCurrentClone(
      Database clone, Path root, UUID tenant) throws Exception {
    return new AccountControlUiOwnerSourcesFixture(
        cloneDataSource(clone.connectionSettings()),
        root,
        false,
        tenant,
        null,
        false,
        defaultCreation(tenant),
        true,
        null,
        null);
  }

  private static DriverManagerDataSource cloneDataSource(ConnectionSettings settings) {
    return new DriverManagerDataSource(settings.url(), settings.username(), settings.password());
  }

  private AccountControlUiOwnerSourcesFixture(
      DriverManagerDataSource dataSource,
      Path root,
      boolean installNegativeIssuer,
      UUID tenant,
      String migrationTarget,
      boolean ownedCompositionConnections,
      FreshTenantCreationEvidence creationEvidence,
      boolean currentClone,
      AccountCredentialAbuseService credentialAbuse,
      AccountCredentialAbuseCacheFixture pinnedCredentialAbuse)
      throws Exception {
    this.creationEvidence = Objects.requireNonNull(creationEvidence, "creationEvidence");
    if (!creationEvidence.canonicalTenantId().equals(tenant)) {
      throw new IllegalArgumentException(
          "Shared creation evidence must identify the Account tenant");
    }
    if (migrationTarget != null && !HISTORICAL_MIGRATION_TARGETS.contains(migrationTarget)) {
      throw new IllegalArgumentException(
          "Only the preserved 160.1 source-retention, 1006 parent, 1007 preliminary source-read,"
              + " 1009 selected-owner predecessor, or 1010 selected-publication closure predecessor"
              + " is supported");
    }
    this.tenant = Objects.requireNonNull(tenant);
    String schema =
        currentClone
            ? CURRENT_CLONE_SCHEMA
            : "control_ui_owner_" + UUID.randomUUID().toString().replace("-", "");
    dataSource.setSchema(schema);
    migrationSource = dataSource;
    migrationSchema = schema;
    if (!currentClone) {
      var migrations = migrationConfiguration(migrationSource, migrationSchema);
      if (migrationTarget != null) migrations.target(migrationTarget);
      migrations.load().migrate();
    }
    compositionPool = ownedCompositionConnections ? new com.zaxxer.hikari.HikariDataSource() : null;
    try {
      if (compositionPool != null) {
        compositionPool.setPoolName("account-composition-" + schema);
        compositionPool.setDataSource(dataSource);
        compositionPool.setMaximumPoolSize(8);
        compositionPool.setMinimumIdle(0);
      }
      javax.sql.DataSource ownerSource = compositionPool == null ? dataSource : compositionPool;
      manager = new DataSourceTransactionManager(ownerSource);
      transactions = new TransactionTemplate(manager);
      transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
      dsl = DSL.using(new TransactionAwareDataSourceProxy(ownerSource), SQLDialect.POSTGRES);
      var generations = new AccountAuthorityGenerationRepository(dsl);
      var outbox = new AccountAuthorityOutboxRepository(dsl);
      var sourceEvidence = new AccountAuthoritySourceEvidenceRepository(dsl, generations, outbox);
      accounts = new AccountRepository(dsl, sourceEvidence);
      restrictionBirths = new AccountPlatformRestrictionBirthRepository(dsl);
      restrictionOperations =
          new AccountPlatformRestrictionOperationRepository(
              dsl, generations, outbox, sourceEvidence, restrictionBirths);
      account =
          tx(() -> {
            Account candidate = new Account();
            String suffix = UUID.randomUUID().toString();
            candidate.setUsername("owner-" + suffix);
            candidate.setEmail(suffix + "@example.test");
            candidate.setPasswordHash(hash("test-only-disabled-password"));
            candidate.setLoginAuthModes("EMAIL_OTP");
            return accounts.save(candidate);
          });
      var creator = testCreation(account.getAccountUuid(), creationEvidence);
      var fresh =
          new FreshTenantIdentityAssociationRepository(dsl, creationEvidence.targetNamespace());
      var pairs = new AccountMembershipPairAuthorityRepository(dsl);
      var memberships = new AccountTenantMembershipRepository(dsl, accounts, fresh, pairs);
      var roles = new AccountTenantMembershipRoleSnapshotRepository(dsl);
      var bootstrapOperations = new AccountTenantCreationBootstrapOperationRepository(dsl);
      var reader =
          new AccountCreatorMembershipSourceReader(
              accounts,
              new AccountJoinOperationRepository(dsl),
              memberships,
              pairs,
              roles,
              fresh,
              generations,
              outbox,
              sourceEvidence,
              bootstrapOperations,
              new AccountTenantAuthorityEventRepository(
                  dsl,
                  outbox,
                  new AccountTenantEntitlementOutboxRepository(dsl),
                  fresh,
                  generations));
      var beans = new StaticListableBeanFactory();
      AccountTenantCreationBootstrapAuthorizationSource externalBootstrap =
          (actual, mutation) -> {
            if (!creator.equals(actual)
                || !TransactionSynchronizationManager.isActualTransactionActive()) {
              throw new IllegalStateException(
                  "Exact test-only external bootstrap fixture required");
            }
            return mutation.get();
          };
      beans.addBean("testOnlyBootstrapAuthority", externalBootstrap);
      var bootstrap =
          new AccountTenantCreationBootstrapService(
              accounts,
              fresh,
              reader,
              pairs,
              memberships,
              roles,
              outbox,
              new AccountAuditOutboxRepository(dsl),
              bootstrapOperations,
              beans.getBeanProvider(AccountTenantCreationBootstrapAuthorizationSource.class));
      // One transaction, as Account's own creation completes: only that gives it capacity usage.
      tx(() -> {
        fresh.importVerified(creator.creationEvidence());
        generations.initializeTenantIfAbsent(tenant);
        return bootstrap.bootstrap(creator);
      });
      var party =
          new IndividualCreatorPartySource(
              UUID.randomUUID(),
              account.getAccountUuid(),
              VerificationStatus.VERIFIED,
              1L,
              "test-only-policy",
              1L,
              "test-only-verification",
              1L,
              1L);
      insertTestParty(dsl, party);
      var parties = new IndividualCreatorPartyRepository(dsl, fresh, bootstrapOperations);
      tx(() -> parties.associateFresh(UUID.randomUUID(), creator, party));
      fences = new DraftAuthorizationFenceRepository(dsl);
      Map<UUID, AccountHostedTermsService.PublicationEvidence> publications = new HashMap<>();
      Map<UUID, AccountHostedTermsService.AcceptanceAction> actions = new HashMap<>();
      Map<UUID, HostedTermsEnvironmentBinding.PublicationEvidence> bindings = new HashMap<>();
      terms =
          new AccountHostedTermsService(
              manager,
              new HostedTermsRepository(dsl),
              parties,
              fences,
              id -> externalFixture(publications, id),
              id -> externalFixture(actions, id),
              new HostedTermsEnvironmentBindingRepository(dsl),
              id -> externalFixture(bindings, id),
              () -> {
                requireOutsideTransaction();
                return boundary.get();
              });
      UUID publication = UUID.randomUUID();
      publications.put(
          publication,
          new AccountHostedTermsService.PublicationEvidence(
              UUID.randomUUID(),
              "Test-only Operator",
              1L,
              bytes("Test-only initial terms"),
              HostedTermsCatalogVersion.Materiality.INITIAL,
              null,
              null,
              "test-only-publication-audit",
              1L,
              "test-only-notice",
              1L,
              Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.MICROS)));
      var catalog = terms.publish(publication).candidate();
      UUID action = UUID.randomUUID();
      actions.put(
          action,
          new AccountHostedTermsService.AcceptanceAction(
              action,
              true,
              account.getAccountUuid(),
              party.creatorPartyId(),
              catalog.hostedScopeId(),
              catalog.versionId(),
              catalog.documentDigest(),
              catalog.operatorLegalIdentity(),
              catalog.operatorIdentityVersion(),
              "test-only-affirmative-action",
              1L,
              OffsetDateTime.now(ZoneOffset.UTC)));
      terms.accept(action);
      UUID binding = UUID.randomUUID();
      bindings.put(
          binding,
          new HostedTermsEnvironmentBinding.PublicationEvidence(
              "test-production",
              catalog.hostedScopeId(),
              catalog.operatorLegalIdentity(),
              catalog.operatorIdentityVersion(),
              catalog.versionId(),
              catalog.sourceVersion(),
              "test-only-environment-publisher",
              "test-only-environment-publication/" + binding,
              null,
              null));
      terms.publishEnvironmentBinding(binding);
      authority =
          new AccountControlUiAuthority(
              new AccountDraftSourceCompositionService(
                  dsl, parties, bootstrap, terms, sourceEvidence),
              accounts,
              sourceEvidence,
              restrictionOperations,
              dsl);
      challenges = new AccountEmailLoginChallengeRepository(dsl);
      tx(() -> {
        var challenge = new AccountEmailLoginChallenge();
        var now = LocalDateTime.now().withNano(0);
        challenge.setAccountId(account.getId());
        challenge.setCodeHash(hash(OTP));
        challenge.setExpiresAt(now.plusMinutes(5));
        challenge.setResendAvailableAt(now.plusMinutes(1));
        challenge.setCreatedAt(now);
        challenge.setUpdatedAt(now);
        return challenges.save(challenge);
      });
      var primaryTarget =
          new AccountServiceImpl(
              accounts,
              generations,
              sourceEvidence,
              outbox,
              mock(
                  net.firedevops.firemud.accountservice.repository
                      .AccountPasswordResetOperationRepository.class),
              mock(
                  net.firedevops.firemud.accountservice.repository
                      .AccountLogoutAllOperationRepository.class),
              mock(
                  net.firedevops.firemud.accountservice.repository
                      .AccountSecurityStateOperationRepository.class),
              mock(
                  net.firedevops.firemud.accountservice.service
                      .AccountPasswordResetDraftSourceChangeRepository.class),
              mock(AccountAuditOutboxRepository.class),
              mock(AccountJoinOperationRepository.class),
              challenges,
              null, // Realm grants are not used by primary authentication.
              null, // Tenant memberships are not used by primary authentication.
              Mappers.getMapper(AccountMapper.class),
              null, // Profiles are not used by primary authentication.
              null, // Profile mapper is not used by primary authentication.
              null, // Payment transactions are not used by primary authentication.
              // Retained evidence is not read by primary authentication.
              org.mockito.Mockito.mock(RetainedSubscriptionEvidenceRepository.class),
              null, // External identities are not used by primary authentication.
              null, // Password reset tokens are not used by primary authentication.
              null, // Email verification tokens are not used by primary authentication.
              null, // Notifications are not used by primary authentication.
              null, // Email delivery is not used by primary authentication.
              null, // Mail properties are not used by primary authentication.
              null, // Token properties are not used by primary authentication.
              null, // JWT auth properties are not used by primary authentication.
              null, // JWT utility is not used by primary authentication.
              null, // Session service is not used by primary authentication.
              manager);
      // Exercise the real MANDATORY interceptor: noRollbackFor must not poison the owner callback.
      var primaryProxy = new ProxyFactory(primaryTarget);
      primaryProxy.setProxyTargetClass(true);
      primaryProxy.addAdvice(
          new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
      primary = (AccountServiceImpl) primaryProxy.getProxy();
      if (!installNegativeIssuer) {
        service = null;
        return;
      }
      var signerFixture = new AccountControlUiSignerFixture(this, root);
      signerFixture.prepareInitialPrepublication();
      var signer = signerFixture.signer;
      var operations = new AccountControlUiIssuanceRepository(dsl);
      var crypto =
          new AccountControlUiResponseCryptography(
              new AccountControlUiKeyring(root.resolve("custody")), Clock.systemUTC());
      var registry =
          new AccountControlUiCoordination(
              () -> {
                coordinationCalls.incrementAndGet();
                throw new IllegalStateException("No physical Redis fixture in this negative proof");
              },
              new AcknowledgementRequirements(1, 1, 1000),
              RedisScriptCatalog.fromContributions(List.of()));
      var publicSource =
          new AccountJwtJwksTrustedSource(
              signerFixture.client,
              signerFixture.trust,
              signerFixture.desired,
              signerFixture.publication,
              manager);
      var actors =
          new AccountControlUiActorService(
              operations,
              authority,
              signer,
              registry,
              publicSource,
              fences,
              manager,
              Clock.systemUTC());
      var abuseControl =
          pinnedCredentialAbuse == null
              ? credentialAbuse
              : pinnedCredentialAbuse.pinAndService(dsl);
      if (pinnedCredentialAbuse != null) {
        primary.warmGuardedPrimaryCredentialVerification();
      }
      var custody =
          pinnedCredentialAbuse == null
              ? null
              : new AccountCredentialAdmissionCoordinator(
                  abuseControl,
                  new AccountCredentialAdmissionReservationRepository(dsl),
                  abuseControl::settleRetainedFailure,
                  manager);
      service =
          new AccountControlUiIssuanceService(
              primary,
              abuseControl,
              operations,
              authority,
              fences,
              signer,
              crypto,
              registry,
              actors,
              manager,
              Clock.systemUTC(),
              300_000L,
              CALLER,
              custody);
    } catch (Exception | Error failure) {
      try {
        closeOwnedConnections();
      } catch (RuntimeException | Error cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      }
      throw failure;
    }
  }

  AccountControlUiIssuanceService.Request request(String secret) {
    return new AccountControlUiIssuanceService.Request(
        request, account.getEmail(), secret, tenant, callerContext);
  }

  /** Fresh real Account/auth sources only; no tenant membership or current restriction is added. */
  Account createGlobalAccount(String password) {
    return tx(() -> {
      Account candidate = new Account();
      String suffix = UUID.randomUUID().toString();
      candidate.setUsername("global-owner-" + suffix);
      candidate.setEmail(suffix + "@example.test");
      candidate.setPasswordHash(hash(password));
      candidate.setEmailVerified(true);
      candidate.setLoginAuthModes(AccountLoginAuthModes.DEFAULT_SERIALIZED);
      return accounts.save(candidate);
    });
  }

  /**
   * Genuine insert and both category certifications under controlled SQL policy publications.
   * Publication bytes and owner delivery are stipulated here; no protected mount custody is proved.
   * The ordinary createGlobalAccount helper deliberately remains uncertified for negative proofs.
   */
  Account createCertifiedGlobalAccount(String password) {
    return tx(() -> {
      for (Category category : Category.values()) {
        ensureControlledFreshEnrollmentPolicy(category);
      }
      String suffix = UUID.randomUUID().toString();
      var result =
          new AccountFreshEnrollmentRepository(
                  dsl,
                  accounts,
                  new AccountFreshEnrollmentPolicyRepository(dsl),
                  restrictionOperations)
              .enroll(
                  new AccountFreshEnrollmentRequest(
                      UUID.randomUUID(),
                      "global-" + suffix,
                      suffix + "@example.test",
                      hash(password),
                      true,
                      AccountLoginAuthModes.DEFAULT_SERIALIZED));
      assertThat(result.accountSecurityLock().receipt()).isPresent();
      assertThat(result.platformAccessBan().receipt()).isPresent();
      return accounts.findById(result.accountId()).orElseThrow();
    });
  }

  private void ensureControlledFreshEnrollmentPolicy(Category category) {
    String categoryValue = category.storageValue();
    String owner =
        category == Category.ACCOUNT_SECURITY_LOCK
            ? "account-service/account-security-enrollment-policy/v1"
            : "logging-admin-service/platform-access-enrollment-policy/v1";
    var current =
        dsl.fetchOptional(
            "SELECT c.publication_id AS current_publication_id, c.revision AS current_revision,"
                + " p.publication_id AS matched_publication_id, p.category AS publication_category,"
                + " p.revision AS publication_revision, p.policy_id, p.closure_id, p.policy_rule,"
                + " p.closure_rule, p.source_identity, p.source_root, p.publication_digest,"
                + " p.publication_bytes FROM account_fresh_enrollment_policy_current c"
                + " LEFT JOIN account_fresh_enrollment_policy_publications p"
                + " ON p.publication_id = c.publication_id WHERE c.category = ?",
            categoryValue);
    if (current.isPresent()) {
      var row = current.orElseThrow();
      UUID publication = row.get("current_publication_id", UUID.class);
      UUID policy = row.get("policy_id", UUID.class);
      UUID closure = row.get("closure_id", UUID.class);
      assertThat(publication).isNotNull();
      assertThat(policy).isNotNull();
      assertThat(closure).isNotNull();
      assertThat(row.get("matched_publication_id", UUID.class)).isEqualTo(publication);
      assertThat(row.get("publication_category", String.class)).isEqualTo(categoryValue);
      assertThat(row.get("current_revision", Long.class)).isEqualTo(1L);
      assertThat(row.get("publication_revision", Long.class)).isEqualTo(1L);
      assertThat(row.get("policy_rule", String.class)).isEqualTo("CERTIFY_NEW_ACTIVE_ACCOUNT");
      assertThat(row.get("closure_rule", String.class)).isEqualTo("EXACT_FRESH_INSERT_ONLY");
      assertThat(row.get("source_identity", String.class)).isEqualTo(owner);
      assertThat(row.get("source_root", String.class)).isEqualTo(CONTROLLED_POLICY_SOURCE_ROOT);
      byte[] publicationBytes =
          canonicalPolicyPublicationBytes(
              category,
              owner,
              publication,
              1,
              policy,
              "CERTIFY_NEW_ACTIVE_ACCOUNT",
              closure,
              "EXACT_FRESH_INSERT_ONLY");
      assertThat(row.get("publication_digest", String.class))
          .isEqualTo("sha256:" + AccountControlUiIssuanceRepository.hash(publicationBytes));
      assertThat(row.get("publication_bytes", byte[].class)).containsExactly(publicationBytes);
      return;
    }

    if (dsl.fetchOptional(
            "SELECT publication_id FROM account_fresh_enrollment_policy_publications"
                + " WHERE category = ?",
            categoryValue)
        .isPresent()) {
      throw new IllegalStateException(
          "Controlled fresh-enrollment publication exists without its current policy row");
    }
    UUID publication = UUID.randomUUID(), policy = UUID.randomUUID(), closure = UUID.randomUUID();
    byte[] publicationBytes =
        canonicalPolicyPublicationBytes(
            category,
            owner,
            publication,
            1,
            policy,
            "CERTIFY_NEW_ACTIVE_ACCOUNT",
            closure,
            "EXACT_FRESH_INSERT_ONLY");
    dsl.execute(
        "INSERT INTO account_fresh_enrollment_policy_publications (publication_id, category,"
            + " revision, policy_id, closure_id, policy_rule, closure_rule, source_identity,"
            + " source_root, publication_digest, publication_bytes) VALUES (?, ?, 1, ?, ?,"
            + " 'CERTIFY_NEW_ACTIVE_ACCOUNT', 'EXACT_FRESH_INSERT_ONLY', ?, ?, ?, ?)",
        publication,
        categoryValue,
        policy,
        closure,
        owner,
        CONTROLLED_POLICY_SOURCE_ROOT,
        "sha256:" + AccountControlUiIssuanceRepository.hash(publicationBytes),
        publicationBytes);
    dsl.execute(
        "INSERT INTO account_fresh_enrollment_policy_current (category, publication_id, revision)"
            + " VALUES (?, ?, 1)",
        categoryValue,
        publication);
  }

  private static byte[] canonicalPolicyPublicationBytes(
      Category category,
      String owner,
      UUID publication,
      long revision,
      UUID policy,
      String policyRule,
      UUID closure,
      String closureRule) {
    return AccountControlUiAuthority.canonical(
        Map.of(
            "schemaVersion",
            "account-fresh-enrollment-policy/v1",
            "category",
            category.storageValue(),
            "sourceIdentity",
            owner,
            "publicationId",
            publication.toString(),
            "revision",
            Long.toString(revision),
            "policyId",
            policy.toString(),
            "policyRule",
            policyRule,
            "closureId",
            closure.toString(),
            "closureRule",
            closureRule));
  }

  /** Stores an actual hashed email-OTP challenge for the separate Account's real primary path. */
  AccountEmailLoginChallenge installGlobalOtp(Account globalAccount, String otp) {
    return tx(() -> {
      challenges.lockAccountChallenge(globalAccount.getId());
      if (challenges.findByAccountId(globalAccount.getId()).isPresent()) {
        throw new IllegalStateException("Global Account already has an email challenge");
      }
      var now = LocalDateTime.now().withNano(0);
      var challenge = new AccountEmailLoginChallenge();
      challenge.setAccountId(globalAccount.getId());
      challenge.setCodeHash(hash(otp));
      challenge.setExpiresAt(now.plusMinutes(5));
      challenge.setResendAvailableAt(now.plusMinutes(1));
      challenge.setCreatedAt(now);
      challenge.setUpdatedAt(now);
      return challenges.save(challenge);
    });
  }

  <T> T tx(Supplier<T> action) {
    return transactions.execute(ignored -> action.get());
  }

  /** Uses the real owner to advance generation, fence and source event with the scalar role. */
  Account changeRoleToAdmin() {
    Account current = accounts.findById(account.getId()).orElseThrow();
    current.setRole("admin");
    return accounts.save(current);
  }

  void assertNoIssuance() {
    assertThat(dsl.fetchCount(DSL.table("account_control_ui_issuance_operations"))).isZero();
    assertThat(dsl.fetchCount(DSL.table("account_control_ui_response_envelopes"))).isZero();
    assertThat(coordinationCalls).hasValue(0);
  }

  static FreshTenantCreationEvidence defaultCreation(UUID tenant) {
    UUID request = UUID.randomUUID(), operation = UUID.randomUUID();
    String key = "test-only-game-row-17";
    String digest =
        GameTenantCreationDigest.requestDigest(NAMESPACE, request, key, "Test game", null);
    return new FreshTenantCreationEvidence(
        1,
        NAMESPACE,
        request,
        operation,
        digest,
        tenant,
        17L,
        key,
        "NEW_GAME_ROW",
        GameTenantCreationDigest.evidenceDigest(
            NAMESPACE, request, operation, digest, tenant, 17L, key, "NEW_GAME_ROW"));
  }

  private static FreshTenantCreatorEvidence testCreation(
      UUID account, FreshTenantCreationEvidence creation) {
    UUID authorization = UUID.randomUUID();
    String authorizationDigest = "sha256:" + "8".repeat(64);
    return new FreshTenantCreatorEvidence(
        1,
        creation,
        account,
        authorization,
        authorizationDigest,
        FreshTenantCreatorDigest.evidenceDigest(
            1, creation, account, authorization, authorizationDigest));
  }

  private static void insertTestParty(DSLContext dsl, IndividualCreatorPartySource party) {
    byte[] source = CreatorPartyEncoding.party(party);
    dsl.execute(
        "INSERT INTO account_individual_creator_party_sources (creator_party_id, account_uuid,"
            + " verification_status, identity_version, policy_reference, policy_version,"
            + " verification_evidence_reference, verification_evidence_version, source_version,"
            + " source_payload, source_digest) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        party.creatorPartyId(),
        party.accountId(),
        party.verificationStatus().name(),
        party.identityVersion(),
        party.policyReference(),
        party.policyVersion(),
        party.verificationEvidenceReference(),
        party.verificationEvidenceVersion(),
        party.sourceVersion(),
        source,
        CreatorPartyEncoding.digest(source));
  }

  static HostedTermsEnvironmentBinding.CurrentEnvironmentBoundary testBoundary(String name) {
    byte[] source = bytes("test-only-environment-observation/" + name);
    return new HostedTermsEnvironmentBinding.CurrentEnvironmentBoundary(
        name,
        "test-only-environment-owner",
        "test-only-observation/" + name,
        source,
        HostedTermsEncoding.digest(source));
  }

  private static <T> T externalFixture(Map<UUID, T> values, UUID request) {
    requireOutsideTransaction();
    return Objects.requireNonNull(
        values.get(request), "Exact test-only external evidence required");
  }

  private static void requireOutsideTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "External fixture observation must precede Account owner locks");
    }
  }

  static PeerScope withPeer(String uri) {
    var attached =
        Context.current()
            .withValue(GrpcPeerIdentity.CONTEXT_KEY, GrpcPeerIdentity.parseUri(uri).orElseThrow());
    return new PeerScope(attached.attach(), attached);
  }

  record PeerScope(Context previous, Context attached) implements AutoCloseable {
    @Override
    public void close() {
      attached.detach(previous);
    }
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static String hash(String value) {
    char[] secret = value.toCharArray();
    var argon = Argon2Factory.create();
    try {
      return argon.hash(2, 4096, 1, secret);
    } finally {
      argon.wipeArray(secret);
    }
  }

  void closeOwnedConnections() {
    if (compositionPool != null) compositionPool.close();
  }

  /** Applies only the remaining real migrations, without rewriting retained fixture rows. */
  void upgradeToCurrent() {
    migrationConfiguration(migrationSource, migrationSchema).load().migrate();
  }

  private static FluentConfiguration migrationConfiguration(
      DriverManagerDataSource migrationSource, String migrationSchema) {
    return Flyway.configure()
        .dataSource(migrationSource)
        .schemas(migrationSchema)
        .defaultSchema(migrationSchema)
        .placeholders(Map.of("serviceSchema", migrationSchema))
        .locations(
            "filesystem:" + accountMigrations(),
            "filesystem:"
                + accountMigrations()
                    .resolve("../../../../../../common-saga/src/main/resources/db/migration/saga")
                    .normalize());
  }

  private static Path accountMigrations() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null) {
      Path migrations = current.resolve("services/account-service/src/main/resources/db/migration");
      if (java.nio.file.Files.isDirectory(migrations)) return migrations;
      current = current.getParent();
    }
    throw new IllegalStateException("Exact Account migration directory is required");
  }
}
