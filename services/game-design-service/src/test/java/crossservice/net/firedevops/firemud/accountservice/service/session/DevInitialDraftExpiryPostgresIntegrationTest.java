package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.GrpcDevOperatorCustodyClient;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.gamedesign.service.impl.DevInitialDraftCreationManualFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.lang.Nullable;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Settles an expired initial Draft hold between the actual Account custody and Game Design
 * listeners, over mTLS and real databases, without the creator. Only the completed tenant creation
 * in Account and the creator's legal and signer inputs are controlled.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class DevInitialDraftExpiryPostgresIntegrationTest {
  private static final String NAMESPACE = "playable-dev";
  private static final String ACCOUNT_SERVICE = "account-service";
  private static final String GDS_SERVICE = "game-design-service";
  private static final long GRANT_MILLIS = 10_000L;
  private static final UUID START = new UUID(0L, 0L);
  private static final Network NETWORK = Network.newNetwork();

  @Container
  static final GenericContainer<?> REDIS =
      DevReviewedDraftPhasesPostgresIntegrationTest.redis()
          .withNetwork(NETWORK)
          .withNetworkAliases("draft-expiry-primary");

  @Container
  static final GenericContainer<?> REPLICA =
      DevReviewedDraftPhasesPostgresIntegrationTest.redis(
              "--replicaof", "draft-expiry-primary", "6379")
          .withNetwork(NETWORK)
          .dependsOn(REDIS);

  @TempDir Path temporary;
  private final List<AutoCloseable> resources = new ArrayList<>();
  private final AccountExpiredLaunchProtections launches =
      mock(AccountExpiredLaunchProtections.class);
  private final AccountStartSessionOperatorAuthorizationService startSession =
      mock(AccountStartSessionOperatorAuthorizationService.class);
  private GenuineWorldSourceProofPki pki;
  private DevReviewedDraftPhasesPostgresIntegrationTest.Store gameDesign;
  private AccountControlUiOriginalOrderFixture.IssuedCreator creator;
  private DevInitialDraftCreationRequest request;
  private AccountDevOperatorAuthority custody;
  private ManagedChannel gameDesignChannel;
  private ManagedChannel accountChannel;

  @BeforeEach
  void composeActualOwners() throws Exception {
    pki = new GenuineWorldSourceProofPki(temporary.resolve("pki"), NAMESPACE);
    var gameDesigns = DevReviewedDraftPhasesPostgresIntegrationTest.GAME_DESIGNS.checkout();
    resources.add(gameDesigns);
    gameDesign = DevReviewedDraftPhasesPostgresIntegrationTest.store(gameDesigns, "game-design");
    var accounts = DevReviewedDraftPhasesPostgresIntegrationTest.ACCOUNTS.checkout();
    resources.add(accounts);
    var tenant = UUID.randomUUID();
    var account =
        new AccountControlUiOriginalOrderFixture(
            accounts,
            REDIS.getHost(),
            REDIS.getMappedPort(6379),
            temporary.resolve("account"),
            tenant,
            Clock.systemUTC());
    resources.add(account);
    creator = account.issueCreator();
    var f = creator.sources();
    byte[] completion = "completed dev tenant".getBytes(StandardCharsets.UTF_8);
    request =
        DevReviewedDraftPhasesPostgresIntegrationTest.authorizedDraftRequest(
            gameDesign, tenant, f.account.getAccountUuid(), DevOperatorAction.sha256(completion));
    completeTenantCreation(completion);

    String accountAddress = DevReviewedDraftPhasesPostgresIntegrationTest.freeAddress();
    String gameDesignAddress = DevReviewedDraftPhasesPostgresIntegrationTest.freeAddress();
    gameDesignChannel = channel(gameDesignAddress, ACCOUNT_SERVICE);
    accountChannel = channel(accountAddress, GDS_SERVICE);
    var operator =
        AccountDevOperatorManualFactory.create(
            true,
            NAMESPACE,
            accountAddress,
            DevReviewedDraftPhasesPostgresIntegrationTest.managers(pki, ACCOUNT_SERVICE)
                .getKeyManagerFactory(),
            DevReviewedDraftPhasesPostgresIntegrationTest.managers(pki, ACCOUNT_SERVICE)
                .getTrustManagerFactory(),
            f.dsl,
            creator.actors(),
            f.fences,
            f.terms,
            f.manager,
            Clock.systemUTC(),
            GRANT_MILLIS,
            gameDesignChannel,
            gameDesignChannel,
            gameDesignChannel,
            launches,
            startSession);
    custody = operator.owner();
    start(operator.unstartedServer());
    start(
        DevInitialDraftCreationManualFactory.createUnregisteredServer(
            true,
            NAMESPACE,
            gameDesignAddress,
            DevReviewedDraftPhasesPostgresIntegrationTest.managers(pki, GDS_SERVICE)
                .getKeyManagerFactory(),
            DevReviewedDraftPhasesPostgresIntegrationTest.managers(pki, GDS_SERVICE)
                .getTrustManagerFactory(),
            DevReviewedDraftPhasesPostgresIntegrationTest.logging(),
            DevReviewedDraftPhasesPostgresIntegrationTest.metrics(),
            DevReviewedDraftPhasesPostgresIntegrationTest.tracing(),
            gameDesign.dsl(),
            gameDesign.transactions(),
            accountChannel));
  }

  @AfterEach
  void closeOwners() throws Exception {
    try {
      verifyNoInteractions(launches, startSession);
    } finally {
      for (var resource : resources.reversed()) resource.close();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void aRequestGameDesignNeverReceivedIsRefusedForGoodAndFreesTheAccount(boolean successor)
      throws Exception {
    if (successor) {
      request =
          new DevInitialDraftCreationRequest(
              UUID.randomUUID(),
              UUID.randomUUID(),
              request.tenantOriginal(),
              request.tenantReceipt(),
              request.accountTenantCreationReceiptDigest(),
              "New edition",
              request.registrationRequestId(),
              request.tenantSlug(),
              request.worldSlug(),
              request.worldDisplayName(),
              UUID.randomUUID());
    }
    var held = claim();
    var f = creator.sources();
    var sweeper = sweeper();

    // Account's clock only decides when to ask. Game Design's own clock says the grant is current.
    sweeper.settleExpired(START, 32);
    assertThat(outcome()).isNull();
    assertThat(gameDesign.count("game_design_dev_initial_draft_refusal")).isZero();
    assertThatThrownBy(() -> f.tx(f::changeRoleToAdmin))
        .hasStackTraceContaining("source custody remains unsettled");

    awaitExpiry(held.grant());
    sweeper.settleExpired(START, 32);
    assertThat(outcome()).isEqualTo("NOT_APPLIED");
    assertThat(gameDesign.count("game_design_dev_initial_draft_refusal")).isEqualTo(1);

    // The delayed original request reaches Game Design only now.
    assertThatThrownBy(() -> new AccountDevInitialDraftClient(gameDesignChannel).create(request))
        .isInstanceOf(RuntimeException.class);
    assertThat(gameDesign.count("version")).isZero();
    assertThat(f.tx(f::changeRoleToAdmin).getRole()).isEqualTo("admin");
  }

  @Test
  void aDraftWhoseSettlementWasLostIsRecordedAsCommitted() throws Exception {
    var held = claim();
    var orders = new GrpcDevOperatorCustodyClient(accountChannel);
    // Game Design stopped after its commit: the listener's follow-up settlement never ran.
    var receipt =
        DevReviewedDraftPhasesPostgresIntegrationTest.draftOwner(gameDesign, orders::requireCurrent)
            .create(request);
    assertThat(outcome()).isNull();

    awaitExpiry(held.grant());
    sweeper().settleExpired(START, 32);
    assertThat(outcome()).isEqualTo("COMMITTED");
    assertThat(gameDesign.count("game_design_dev_initial_draft_refusal")).isZero();
    assertThat(gameDesign.count("version")).isEqualTo(1);
    assertThat(new AccountDevInitialDraftClient(gameDesignChannel).read(request))
        .isEqualTo(receipt);
    var f = creator.sources();
    assertThat(f.tx(f::changeRoleToAdmin).getRole()).isEqualTo("admin");
  }

  private DevOperatorCustody claim() {
    byte[] wire = request.canonicalBytes();
    var held =
        custody.claim(creator.compact(), creator.environment(), request.action(), wire, wire);
    assertThat(held.outcome()).isEqualTo(DevOperatorCustody.Outcome.HELD);
    return held;
  }

  /** The same custody on a clock past the grace period, with the production readback. */
  private AccountDevOperatorAuthority sweeper() {
    var f = creator.sources();
    return new AccountDevOperatorAuthority(
        true,
        NAMESPACE,
        f.dsl,
        creator.actors(),
        f.fences,
        new AccountDevOperatorTargetReadback(
            gameDesignChannel,
            gameDesignChannel,
            gameDesignChannel,
            launches::settleAndExcludeActivation),
        f.manager,
        Clock.offset(Clock.systemUTC(), Duration.ofSeconds(60)),
        GRANT_MILLIS);
  }

  private static void awaitExpiry(DevOperatorGrant grant) throws InterruptedException {
    while (System.currentTimeMillis() <= grant.validBeforeEpochMillis() + 100L) Thread.sleep(50L);
  }

  @Nullable
  private String outcome() {
    var settled =
        creator
            .sources()
            .dsl
            .fetchOne(
                "SELECT outcome FROM account_dev_operator_settlements"
                    + " WHERE operator_operation_id = ?",
                request.operatorOperationId());
    return settled == null ? null : settled.get(0, String.class);
  }

  /** The tenant completion owner has its own proof; only its retained rows are needed here. */
  private void completeTenantCreation(byte[] result) {
    var f = creator.sources();
    var original = request.tenantOriginal();
    String digest = DevOperatorAction.sha256(result);
    UUID intent = UUID.randomUUID();
    f.tx(() -> {
      f.dsl.execute("SET LOCAL session_replication_role = replica");
      f.dsl.execute(
          """
          INSERT INTO account_tenant_creation_original_intents (
              request_id, creation_operation_id, game_design_creation_request_id,
              initiating_account_uuid, target_namespace, source_game_tenant_key, name,
              recent_reauthentication_evidence_id, creator_party_id, consent_operation_id,
              consent_statement_version, affirmative_consent, game_design_request_digest,
              request_payload, request_digest)
          VALUES (?, ?, ?, ?, 'playable-dev', ?, 'Realm', gen_random_uuid(),
              gen_random_uuid(), gen_random_uuid(), 1, TRUE, ?, ?, ?)
          """,
          intent,
          original.accountAuthorizationOperationId(),
          original.creationRequestId(),
          original.initiatingAccountId(),
          request.tenantReceipt().sourceGameTenantKey(),
          original.creationRequestDigest(),
          result,
          digest);
      f.dsl.execute(
          """
          INSERT INTO account_dev_nonpaid_tenant_creation_completions (
              creation_operation_id, intent_request_id, tenant_uuid, policy_operation_id,
              policy_version, max_active_sessions, max_concurrent_game_instances,
              max_storage_bytes, maximum_refusals, terminal_payload, terminal_digest,
              result_payload, result_digest, audit_event_id, valid_before)
          VALUES (?, ?, ?, gen_random_uuid(), 'dev-nonpaid-tenant/v1', 2, 1, 1024, 2, ?, ?, ?, ?,
              gen_random_uuid(), clock_timestamp() + interval '1 hour')
          """,
          original.accountAuthorizationOperationId(),
          intent,
          f.tenant,
          result,
          digest,
          result,
          digest);
      return null;
    });
  }

  private ManagedChannel channel(String address, String service) throws Exception {
    var channel =
        new GrpcChannelFactory()
            .buildChannelWithoutRetries(address, 6565, pki.client(service), true);
    resources.add(channel::shutdownNow);
    return channel;
  }

  private void start(Server server) throws Exception {
    resources.add(() -> {
      server.shutdownNow();
      server.awaitTermination(5, TimeUnit.SECONDS);
    });
    server.start();
  }
}
