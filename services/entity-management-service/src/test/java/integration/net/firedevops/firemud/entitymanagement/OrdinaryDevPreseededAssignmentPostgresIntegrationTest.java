package net.firedevops.firemud.entitymanagement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BiConsumer;
import net.firedevops.firemud.common.account.AccountActorStagingEligibilityEvidence;
import net.firedevops.firemud.common.account.RuntimeAccountIdentityEvidence;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.service.OrdinaryDevPreseededActorAssignmentOwner;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentOwnerEvidence;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptRequest;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptService;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentRequest;
import net.firedevops.firemud.entitymanagement.service.PreseededActorCorePayload;
import net.firedevops.firemud.entitymanagement.service.impl.OrdinaryDevPreseededActorAssignmentIngress;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorResponse;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentOutcome;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.dao.DataAccessException;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real Entity owner, ingress, repository, migrations and PostgreSQL. Account custody and the
 * Account and Game Session evidence are in-memory stand-ins; the stand-in settles only from the
 * receipt that Entity's own ingress returns.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
@SpringBootTest(
    webEnvironment = WebEnvironment.NONE,
    classes = EntityManagementServiceApplication.class,
    properties = "spring.grpc.server.port=0")
class OrdinaryDevPreseededAssignmentPostgresIntegrationTest {
  @Container
  static final PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static final GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @DynamicPropertySource
  static void configure(DynamicPropertyRegistry registry) {
    PostgresBackedServiceTestSupport.registerPostgresService(
        registry, postgres, "entity_management_service");
    PostgresBackedServiceTestSupport.registerRedisService(registry, redis);
  }

  @Autowired private CharacterRepository characters;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactions;
  @MockitoBean private GrpcServerLifecycle grpcServerLifecycle;

  private final UUID assignment = UUID.randomUUID();
  private final UUID account = UUID.randomUUID();
  private final UUID tenant = UUID.randomUUID();
  private final UUID realm = UUID.randomUUID();
  private final UUID instance = UUID.randomUUID();
  private final UUID version = UUID.randomUUID();
  private final UUID namespace = UUID.randomUUID();
  private AssignPreseededActorRequest wire;
  private PreseededActorAssignmentRequest intent;
  private AccountStandIn custody;
  private OrdinaryDevPreseededActorAssignmentIngress ingress;

  @BeforeEach
  void compose() {
    wire =
        OrdinaryDevPreseededAssignmentWire.bindIntent(
            AssignPreseededActorRequest.newBuilder()
                .setSchemaVersion(1)
                .setAssignmentUuid(assignment.toString())
                .setCanonicalAccountUuid(account.toString())
                .setExpectedTarget(
                    net.firedevops.firemud.entitymanagement.v1
                        .PreseededActorAssignmentExpectedTarget.newBuilder()
                        .setCanonicalTenantUuid(tenant.toString())
                        .setRealmUuid(realm.toString())
                        .setWorldSlug("world")
                        .setRealmSlug("realm")
                        .setGameInstanceId(instance.toString())
                        .setCatalogRevision(1L)
                        .setCanonicalVersionUuid(version.toString())
                        .setFrozenPolicyDigest("2".repeat(64))
                        .setPlayableStateNamespaceUuid(namespace.toString())
                        .setPublishedReleaseBundleRef("release-bundle/test")
                        .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED))
                .setCorePayload(
                    PreseededActorAssignmentCorePayload.newBuilder()
                        .setActorKind(
                            CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                        .setDisplayName("First Walker"))
                .build());
    intent =
        new PreseededActorAssignmentRequest(
            assignment,
            account,
            new PreseededActorCorePayload(
                PreseededActorCorePayload.ActorKind.PLAYER, "First Walker"),
            new PreseededActorAssignmentExpectedTarget(
                tenant,
                realm,
                "world",
                "realm",
                instance.toString(),
                1L,
                version,
                "2".repeat(64),
                namespace,
                "release-bundle/test",
                PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED));
    custody = new AccountStandIn(grant(System.currentTimeMillis() + 30_000L));
    ingress = ingress(custody);
  }

  @Test
  void assignsOnceSettlesFromTheCommittedReceiptAndReplaysTheSameCharacter() {
    var first = assign(ingress);
    var replay = assign(ingress);

    assertThat(first.error).isNull();
    assertThat(first.value.getOutcome())
        .isEqualTo(PreseededActorAssignmentOutcome.PRESEEDED_ACTOR_ASSIGNMENT_OUTCOME_ASSIGNED);
    assertThat(replay.value).isEqualTo(first.value);
    assertThat(custody.settlements).isEqualTo(1);
    assertThat(custody.outcome).isEqualTo(DevOperatorCustody.Outcome.COMMITTED);
    assertOneCharacter(first.value.getCharacterUuid());
    var receipt = receipt("account-service").value;
    assertThat(receipt.getCharacterUuid()).isEqualTo(first.value.getCharacterUuid());
    assertThat(receipt.getOriginalGrantDigest()).isEqualTo(custody.grant.digest());

    var reads = PreseededActorAssignmentReceiptService.ordinaryDev(characters, transactions);
    var selector =
        new PreseededActorAssignmentReceiptRequest(
            assignment,
            account,
            UUID.fromString(first.value.getCharacterUuid()),
            intent.mutationIntentDigest(),
            intent.expectedTarget());
    assertThat(reads.read(selector)).isPresent();
    assertThat(reads.readRuntimeReference(selector)).isPresent();
  }

  @Test
  void lostSettlementFinishesAfterTheOrderIsNoLongerCurrentWithoutAnotherWrite() {
    custody.failSettlement = true;
    var interrupted = assign(ingress);
    assertThat(Status.fromThrowable(interrupted.error).getCode())
        .isEqualTo(Status.Code.UNAVAILABLE);
    String character = receipt("account-service").value.getCharacterUuid();
    assertOneCharacter(character);

    custody.failSettlement = false;
    custody.current = false;
    var finished = assign(ingress);
    assertThat(finished.error).isNull();
    assertThat(finished.value.getCharacterUuid()).isEqualTo(character);
    assertThat(custody.settlements).isEqualTo(1);
    assertOneCharacter(character);
  }

  @Test
  void anOrderThatStopsBeingCurrentDuringTheOwnerReadsWritesNothing() {
    custody.currentReads = 1;
    var refused = assign(ingress);
    assertThat(refused.value).isNull();
    assertThat(custody.settlements).isZero();
    assertThat(assignmentRows()).isZero();
  }

  @Test
  void anotherOrderForTheSameAssignmentNeverReturnsTheCharacter() {
    var first = assign(ingress);
    var other = new AccountStandIn(grant(System.currentTimeMillis() + 30_000L));
    var refused = assign(ingress(other));
    assertThat(Status.fromThrowable(refused.error).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(other.settlements).isZero();
    assertThat(
            characters
                .assignOrdinaryDevPreseededActor(
                    intent, evidence(), identity(), intent.mutationIntentDigest(), other.grant)
                .characterUuid())
        .isNull();
    assertThat(
            characters
                .assignPreseededActor(intent, evidence(), identity(), intent.mutationIntentDigest())
                .characterUuid())
        .isNull();
    assertOneCharacter(first.value.getCharacterUuid());
  }

  @Test
  void databaseRefusesAnExpiredOrderAndEveryLaterChangeToTheStoredOrder() {
    assertThatThrownBy(() ->
            characters.assignOrdinaryDevPreseededActor(
                intent,
                evidence(),
                identity(),
                intent.mutationIntentDigest(),
                grant(System.currentTimeMillis() - 1L)))
        .isInstanceOf(DataAccessException.class);
    assertThat(assignmentRows()).isZero();

    assign(ingress);
    assertThatThrownBy(() ->
            jdbc.update(
                "UPDATE entity_preseeded_actor_assignment_operations "
                    + "SET original_grant_digest = ? WHERE assignment_uuid = ?",
                "sha256:" + "0".repeat(64),
                assignment))
        .isInstanceOf(DataAccessException.class);
  }

  @Test
  void onlyGameSessionAssignsAndOnlyAccountReadsTheReceipt() {
    assertThat(
            Status.fromThrowable(call("account-service", ingress::assignPreseededActor).error)
                .getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(Status.fromThrowable(receipt("game-session-service").error).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(Status.fromThrowable(receipt("account-service").error).getCode())
        .isEqualTo(Status.Code.NOT_FOUND);
    assertThat(assignmentRows()).isZero();
  }

  private OrdinaryDevPreseededActorAssignmentIngress ingress(AccountStandIn standIn) {
    return new OrdinaryDevPreseededActorAssignmentIngress(
        new OrdinaryDevPreseededActorAssignmentOwner(
            true,
            "playable-dev",
            standIn,
            (accountUuid, requestUuid) -> identity(),
            (accountUuid, tenantUuid, requestUuid) -> staging,
            (request, accountIdentity, eligibility) -> evidence(),
            characters,
            new TransactionTemplate(transactions)));
  }

  private Recorded<AssignPreseededActorResponse> assign(
      OrdinaryDevPreseededActorAssignmentIngress target) {
    return call("game-session-service", target::assignPreseededActor);
  }

  private Recorded<OrdinaryDevPreseededActorAssignmentReceipt> receipt(String service) {
    return call(service, ingress::readAssignmentReceipt);
  }

  private <T> Recorded<T> call(
      String service, BiConsumer<AssignPreseededActorRequest, StreamObserver<T>> method) {
    var recorded = new Recorded<T>();
    var peer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/playable-dev/sa/" + service).orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() -> method.accept(wire, recorded));
    return recorded;
  }

  private void assertOneCharacter(String character) {
    assertThat(assignmentRows()).isEqualTo(1);
    assertThat(
            jdbc.queryForList(
                "SELECT character_uuid::text FROM characters WHERE account_uuid = ?",
                String.class,
                account))
        .containsExactly(character);
  }

  private int assignmentRows() {
    return jdbc.queryForObject(
        "SELECT count(*) FROM entity_preseeded_actor_assignment_operations "
            + "WHERE assignment_uuid = ?",
        Integer.class,
        assignment);
  }

  private DevOperatorGrant grant(long validBefore) {
    return new DevOperatorGrant(
        new DevOperatorAction(
            DevOperatorAction.Kind.ASSIGN_PRESEEDED,
            UUID.randomUUID(),
            assignment,
            UUID.randomUUID(),
            tenant,
            account,
            account,
            version,
            "sha256:" + "a".repeat(64),
            "sha256:" + intent.mutationIntentDigest()),
        UUID.randomUUID(),
        "sha256:" + "b".repeat(64),
        validBefore);
  }

  private RuntimeAccountIdentityEvidence identity() {
    return new RuntimeAccountIdentityEvidence(
        1, "playable-dev", assignment, account, 23L, "ACCOUNT_DATABASE_INSERT");
  }

  private final AccountActorStagingEligibilityEvidence staging =
      AccountActorStagingEligibilityEvidence.seal(
          "playable-dev",
          assignment,
          account,
          tenant,
          AccountActorStagingEligibilityEvidence.Purpose.PUBLIC_PRODUCTION_STAGING_ONLY,
          Instant.parse("2026-10-04T00:00:00Z"),
          "ACCOUNT_DATABASE_INSERT",
          "ACTIVE",
          "ACTIVE",
          true,
          "EXPLICIT_JOIN",
          1L,
          9L,
          "FRESH_GAME_DESIGN",
          UUID.randomUUID(),
          "sha256:" + "c".repeat(64),
          1L,
          UUID.randomUUID(),
          "sha256:" + "d".repeat(64),
          false);

  private PreseededActorAssignmentOwnerEvidence evidence() {
    return new PreseededActorAssignmentOwnerEvidence(
        assignment,
        account,
        PreseededActorAssignmentOwnerEvidence.Eligibility.ELIGIBLE,
        staging.observedAt(),
        staging.membershipAuthorityGeneration(),
        staging.eligibilityDecisionDigest(),
        tenant,
        realm,
        "world",
        "realm",
        instance.toString(),
        1L,
        version,
        "2".repeat(64),
        namespace,
        PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
        PreseededActorAssignmentOwnerEvidence.PublishedEntryPolicy.PRESEEDED_ONLY,
        PreseededActorAssignmentOwnerEvidence.AccountPurpose.PRESEEDED_ACTOR_STAGING,
        PreseededActorAssignmentOwnerEvidence.AccountCurrentness.CURRENT_AT_REVALIDATION,
        staging.authoritySnapshotDigest(),
        "4".repeat(64),
        "release-bundle/test");
  }

  private final class AccountStandIn implements OrdinaryDevPreseededActorAssignmentOwner.Custody {
    private final DevOperatorGrant grant;
    private DevOperatorCustody.Outcome outcome = DevOperatorCustody.Outcome.HELD;
    private String receiptDigest;
    private boolean current = true;
    private int currentReads = Integer.MAX_VALUE;
    private boolean failSettlement;
    private int settlements;

    private AccountStandIn(DevOperatorGrant grant) {
      this.grant = grant;
    }

    @Override
    public DevOperatorCustody read(UUID assignmentUuid, String requestDigest) {
      return new DevOperatorCustody(grant, outcome, receiptDigest);
    }

    @Override
    public DevOperatorGrant requireCurrent(DevOperatorAction action) {
      if (!current || currentReads-- <= 0) throw new IllegalStateException("order is not current");
      return grant;
    }

    @Override
    public DevOperatorCustody settle(DevOperatorAction action) {
      if (failSettlement) throw Status.UNAVAILABLE.asRuntimeException();
      byte[] committed =
          OrdinaryDevPreseededAssignmentWire.committedReceipt(
              grant,
              OrdinaryDevPreseededAssignmentWire.canonicalIntent(wire),
              wire,
              receipt("account-service").value);
      receiptDigest = DevOperatorAction.sha256(committed);
      outcome = DevOperatorCustody.Outcome.COMMITTED;
      settlements++;
      return read(action.targetOperationId(), action.requestDigest());
    }
  }

  private static final class Recorded<T> implements StreamObserver<T> {
    private T value;
    private Throwable error;

    @Override
    public void onNext(T next) {
      value = next;
    }

    @Override
    public void onError(Throwable failure) {
      error = failure;
    }

    @Override
    public void onCompleted() {}
  }
}
