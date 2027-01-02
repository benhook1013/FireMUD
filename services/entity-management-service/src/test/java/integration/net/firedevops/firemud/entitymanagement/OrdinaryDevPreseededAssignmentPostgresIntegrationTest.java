package net.firedevops.firemud.entitymanagement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import net.firedevops.firemud.common.account.AccountActorStagingEligibilityEvidence;
import net.firedevops.firemud.common.account.RuntimeAccountIdentityEvidence;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire;
import net.firedevops.firemud.common.command.RegionCommandExamples;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.service.OrdinaryDevPreseededActorAssignmentOwner;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentOwnerEvidence;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptRequest;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptService;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentRequest;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentResult;
import net.firedevops.firemud.entitymanagement.service.PreseededActorCorePayload;
import net.firedevops.firemud.entitymanagement.service.impl.OrdinaryDevPreseededActorAssignmentIngress;
import net.firedevops.firemud.entitymanagement.service.impl.RegionLookEntities;
import net.firedevops.firemud.entitymanagement.service.impl.RegionLookRpc;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorResponse;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentOutcome;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentOutcome;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionLookServiceGrpc;
import net.firedevops.firemud.gamesession.v1.LookRead;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.impl.DSL;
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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;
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
  @Autowired private DSLContext dsl;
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
                        .setDisplayName("Ash"))
                .build());
    intent =
        new PreseededActorAssignmentRequest(
            assignment,
            account,
            new PreseededActorCorePayload(PreseededActorCorePayload.ActorKind.PLAYER, "Ash"),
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

    assertThat(first.refusal).isNull();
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
  void looksOnlyForTheCurrentAssignedPlayerWithProvenEmptyGroundInOneStatement() {
    var character = assign(ingress).value.getCharacterUuid();
    var example = RegionCommandExamples.LOOK;
    var region =
        example.getFloor().getRegion().toBuilder()
            .setTenantId(tenant.toString())
            .setGameInstanceId(instance.toString());
    var read =
        LookRead.newBuilder()
            .setFloor(example.getFloor().toBuilder().setRegion(region))
            .setPlayer(
                example.getPlayer().toBuilder()
                    .setTenantId(tenant.toString())
                    .setGameInstanceId(instance.toString())
                    .setAccountId(account.toString())
                    .setRealmId(realm.toString())
                    .setCharacterId(character)
                    .setPlayableStateNamespaceId(namespace.toString()))
            .setWork(example.getEntity().toBuilder().setLastWorkTick(-1))
            .build();
    var request = ReadLookEntitiesRequest.newBuilder().setRead(read).build();
    var count = new AtomicInteger();
    var service =
        new RegionLookEntities(
            DSL.using(
                dsl.configuration()
                    .deriveAppending(
                        ExecuteListener.onExecuteStart(ctx -> count.incrementAndGet()))));
    var peer =
        new GrpcPeerIdentity(
            "spiffe://firemud/ns/playable-dev/sa/game-logic-service",
            "playable-dev",
            "game-logic-service");
    var rpc =
        new RegionLookRpc(
            method -> {
              assertThat(method)
                  .isEqualTo(RegionLookServiceGrpc.getReadLookEntitiesMethod().getFullMethodName());
              return peer;
            },
            service);
    var refused = new Recorded<ReadLookEntitiesResponse>();
    rpc.readLookEntities(request, refused);
    assertThat(refused.refusal).isEqualTo(Status.Code.PERMISSION_DENIED);
    var session =
        new GrpcPeerIdentity(
            "spiffe://firemud/ns/playable-dev/sa/game-session-service",
            "playable-dev",
            "game-session-service");
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, session)
        .run(
            () -> new RegionLookRpc(method -> session, service).readLookEntities(request, refused));
    assertThat(refused.refusal).isEqualTo(Status.Code.PERMISSION_DENIED);
    var refusedBatch = new Recorded<ReadLookContentsResponse>();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, session)
        .run(() ->
            new RegionLookRpc(method -> session, service)
                .readLookContents(
                    ReadLookContentsRequest.newBuilder().addReads(read).build(), refusedBatch));
    assertThat(refusedBatch.refusal).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(count.get()).isZero();
    var seen = new Recorded<ReadLookEntitiesResponse>();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() -> rpc.readLookEntities(request, seen));
    assertThat(seen.refusal).isNull();
    var response = seen.value;
    assertThat(count.get()).isOne();
    assertThat(response.getEntitiesList()).isEmpty();
    assertThat(response.getGroundList()).isEmpty();
    assertThat(response.getProof().getComponentVersion()).startsWith("entity:");
    assertThat(response.getProof().getFloor()).isEqualTo(read.getFloor());
    assertThat(response.getProof().getAppliedWorkTick()).isEqualTo(-1);
    assertThat(response.getProof().getServedThroughTick()).isEqualTo(9);

    for (var wrong :
        List.of(
            read.toBuilder().setWork(example.getEntity()),
            read.toBuilder()
                .setPlayer(read.getPlayer().toBuilder().setRealmId(UUID.randomUUID().toString())),
            read.toBuilder()
                .setPlayer(read.getPlayer().toBuilder().setAccountId(UUID.randomUUID().toString())),
            read.toBuilder()
                .setPlayer(
                    read.getPlayer().toBuilder().setCharacterId(UUID.randomUUID().toString())))) {
      assertThatThrownBy(() -> service.read(request.toBuilder().setRead(wrong).build()))
          .isInstanceOfSatisfying(
              io.grpc.StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.FAILED_PRECONDITION));
    }
    // A holder anywhere in the instance rules out the empty-ground projection.
    jdbc.update(
        """
        WITH item AS (INSERT INTO items (name, tenant_id) VALUES ('Test item', 1) RETURNING id)
        INSERT INTO room_ground_inventory (tenant_id, game_instance_id, room_instance_id, item_id, quantity)
        SELECT 1, ?, 'R-9', id, 1 FROM item
        """,
        instance.toString());
    assertThatThrownBy(() -> service.read(request))
        .isInstanceOfSatisfying(
            io.grpc.StatusRuntimeException.class,
            failure ->
                assertThat(failure.getStatus().getCode())
                    .isEqualTo(Status.Code.FAILED_PRECONDITION));
  }

  @Test
  void lostSettlementFinishesAfterTheOrderIsNoLongerCurrentWithoutAnotherWrite() {
    custody.failSettlement = true;
    var interrupted = assign(ingress);
    assertThat(interrupted.refusal).isEqualTo(Status.Code.UNAVAILABLE);
    String character = receipt("account-service").value.getCharacterUuid();
    assertOneCharacter(character);

    custody.failSettlement = false;
    custody.current = false;
    var finished = assign(ingress);
    assertThat(finished.refusal).isNull();
    assertThat(finished.value.getCharacterUuid()).isEqualTo(character);
    assertThat(custody.settlements).isEqualTo(1);
    assertOneCharacter(character);
  }

  @Test
  void aCommittedCharacterThatCannotBeReadBackIsRetryableAndSettlesOnTheNextCall() {
    var transaction = new TransactionTemplate(transactions);
    var interrupted =
        assign(
            ingress(
                custody,
                new TransactionOperations() {
                  @Override
                  public <T> T execute(TransactionCallback<T> action) {
                    T committed = transaction.execute(action);
                    jdbc.execute("ALTER TABLE characters RENAME TO characters_unreadable");
                    return committed;
                  }
                }));
    // A retry that still cannot read the stored assignment is retryable as well.
    var unread = assign(ingress);
    jdbc.execute("ALTER TABLE characters_unreadable RENAME TO characters");
    assertThat(interrupted.refusal).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(unread.refusal).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(custody.settlements).isZero();

    var finished = assign(ingress);
    assertThat(finished.refusal).isNull();
    assertThat(custody.settlements).isEqualTo(1);
    assertOneCharacter(finished.value.getCharacterUuid());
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
    assertThat(refused.refusal).isEqualTo(Status.Code.PERMISSION_DENIED);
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
  void aSecondOrderOfTheWorldCannotTakeTheNameInAnyLetterCase() {
    assign(ingress);
    assertThatThrownBy(() -> orderForAnotherPlayer("aSH"))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("ux_entity_ordinary_dev_assignment_name");
    assertThat(orderForAnotherPlayer("Bryn")).isEqualTo(1);
  }

  /** Only the stored order; the assignment itself has its own proof above. */
  private int orderForAnotherPlayer(String name) {
    return jdbc.update(
        """
        INSERT INTO entity_preseeded_actor_assignment_operations
        SELECT (jsonb_populate_record(first, jsonb_build_object(
            'assignment_uuid', gen_random_uuid(), 'account_uuid', gen_random_uuid(),
            'display_name', ?::text, 'status', 'PENDING', 'character_uuid', NULL,
            'completed_at', NULL))).*
        FROM entity_preseeded_actor_assignment_operations first WHERE assignment_uuid = ?
        """,
        name,
        assignment);
  }

  @Test
  void anExpiredOrderIsRefusedForGoodAndAccountSettlesOnlyFromThatRefusal() {
    custody = new AccountStandIn(grant(System.currentTimeMillis() + 3_000L));
    ingress = ingress(custody);
    assertThat(outcome().refusal).isEqualTo(Status.Code.NOT_FOUND);
    assertThat(resolve().value).isNull();
    assertThat(refusalRows()).isZero();

    awaitExpiry();
    assertThat(outcome().refusal).isEqualTo(Status.Code.NOT_FOUND);
    var refused = resolve();
    assertThat(refused.refusal).isNull();
    assertThat(refused.value.getRefused().getOriginalGrantDigest())
        .isEqualTo(custody.grant.digest());
    assertThat(resolve().value).isEqualTo(refused.value);
    assertThat(outcome().value).isEqualTo(refused.value);
    assertThat(terminal(refused.value).outcome()).isEqualTo(DevOperatorCustody.Outcome.NOT_APPLIED);
    assertThat(custody.settlements).isZero();
    assertThat(refusalRows()).isEqualTo(1);

    assertThat(assign(ingress).value).isNull();
    // Even another, current order for the same assignment cannot write after the refusal.
    assertThatThrownBy(() -> write(grant(System.currentTimeMillis() + 30_000L)))
        .hasRootCauseInstanceOf(org.postgresql.util.PSQLException.class)
        .hasStackTraceContaining("already refused");
    assertThatThrownBy(() ->
            characters.assignPreseededActor(
                intent, evidence(), identity(), intent.mutationIntentDigest()))
        .hasStackTraceContaining("already refused");
    assertThat(assignmentRows()).isZero();
    for (String change :
        List.of(
            "DELETE FROM entity_ordinary_dev_assignment_refusals",
            "UPDATE entity_ordinary_dev_assignment_refusals SET refused_at = now()",
            "TRUNCATE entity_ordinary_dev_assignment_refusals")) {
      assertThatThrownBy(() -> jdbc.update(change)).hasStackTraceContaining("immutable");
    }
  }

  @Test
  void anAssignmentThatCommittedBeforeExpiryIsConfirmedAndNeverRefused() {
    custody = new AccountStandIn(grant(System.currentTimeMillis() + 3_000L));
    ingress = ingress(custody);
    custody.failSettlement = true;
    assertThat(assign(ingress).refusal).isEqualTo(Status.Code.UNAVAILABLE);
    awaitExpiry();

    var resolved = resolve();
    assertThat(resolved.value.getCommitted()).isEqualTo(receipt("account-service").value);
    assertThat(terminal(resolved.value).outcome()).isEqualTo(DevOperatorCustody.Outcome.COMMITTED);
    assertThatThrownBy(() -> characters.refuseOrdinaryDevAssignment(intent, custody.grant))
        .hasStackTraceContaining("already applied");
    assertThat(refusalRows()).isZero();
    assertOneCharacter(resolved.value.getCommitted().getCharacterUuid());
  }

  @Test
  void aRefusalWaitsForAnAssignmentStillCommittingAndThenReturnsIt() throws Exception {
    custody = new AccountStandIn(grant(System.currentTimeMillis() + 3_000L));
    ingress = ingress(custody);
    var written = new CountDownLatch(1);
    var commit = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var writer =
          workers.submit(() ->
              new TransactionTemplate(transactions)
                  .execute(status -> {
                    var result = write(custody.grant);
                    written.countDown();
                    await(commit);
                    return result;
                  }));
      try {
        await(written);
        awaitExpiry();
        var resolver = workers.submit(this::resolve);
        awaitAdvisoryWaiter();
        assertThat(resolver.isDone()).isFalse();
        commit.countDown();
        assertThat(resolver.get(20, TimeUnit.SECONDS).value.getCommitted().getCharacterUuid())
            .isEqualTo(writer.get(20, TimeUnit.SECONDS).characterUuid().toString());
      } finally {
        commit.countDown();
      }
    }
    assertThat(refusalRows()).isZero();
    assertThat(assignmentRows()).isEqualTo(1);
  }

  @Test
  void anAssignmentThatWaitedForTheRefusalIsBlockedOnceItCommits() throws Exception {
    // A current order, so that only the refusal, not expiry, can stop this write.
    refusalBlocks(() -> write(grant(System.currentTimeMillis() + 60_000L)));
  }

  @Test
  void anAssignmentWithoutAnOrderAlsoWaitsForTheRefusalAndIsBlocked() throws Exception {
    refusalBlocks(() ->
        characters.assignPreseededActor(
            intent, evidence(), identity(), intent.mutationIntentDigest()));
  }

  private void refusalBlocks(Callable<PreseededActorAssignmentResult> assignment) throws Exception {
    custody = new AccountStandIn(grant(System.currentTimeMillis() - 1L));
    var refused = new CountDownLatch(1);
    var commit = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var refuser =
          workers.submit(() ->
              new TransactionTemplate(transactions)
                  .executeWithoutResult(status -> {
                    characters.refuseOrdinaryDevAssignment(intent, custody.grant);
                    refused.countDown();
                    await(commit);
                  }));
      try {
        await(refused);
        var writer = workers.submit(assignment);
        awaitAdvisoryWaiter();
        assertThat(writer.isDone()).isFalse();
        commit.countDown();
        refuser.get(20, TimeUnit.SECONDS);
        assertThatThrownBy(() -> writer.get(20, TimeUnit.SECONDS))
            .hasStackTraceContaining("already refused");
      } finally {
        commit.countDown();
      }
    }
    assertThat(refusalRows()).isEqualTo(1);
    assertThat(assignmentRows()).isZero();
  }

  @Test
  void aRefusalNeedsReadCommittedAndOnlyAccountMayAskForOne() {
    custody = new AccountStandIn(grant(System.currentTimeMillis() - 1L));
    ingress = ingress(custody);
    var snapshot = new TransactionTemplate(transactions);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    assertThatThrownBy(() ->
            snapshot.executeWithoutResult(
                status -> characters.refuseOrdinaryDevAssignment(intent, custody.grant)))
        .hasStackTraceContaining("read committed");
    for (var method :
        List
            .<BiConsumer<
                    AssignPreseededActorRequest,
                    StreamObserver<OrdinaryDevPreseededActorAssignmentOutcome>>>
                of(ingress::resolveExpiredAssignment, ingress::readAssignmentOutcome)) {
      assertThat(call("game-session-service", method).refusal)
          .isEqualTo(Status.Code.PERMISSION_DENIED);
    }
    assertThat(refusalRows()).isZero();
  }

  private PreseededActorAssignmentResult write(DevOperatorGrant grant) {
    return characters.assignOrdinaryDevPreseededActor(
        intent, evidence(), identity(), intent.mutationIntentDigest(), grant);
  }

  private Recorded<OrdinaryDevPreseededActorAssignmentOutcome> resolve() {
    return call("account-service", ingress::resolveExpiredAssignment);
  }

  private Recorded<OrdinaryDevPreseededActorAssignmentOutcome> outcome() {
    return call("account-service", ingress::readAssignmentOutcome);
  }

  private net.firedevops.firemud.common.authoring.DevOperatorTerminal terminal(
      OrdinaryDevPreseededActorAssignmentOutcome outcome) {
    return OrdinaryDevPreseededAssignmentWire.terminal(
        custody.grant, OrdinaryDevPreseededAssignmentWire.canonicalIntent(wire), wire, outcome);
  }

  private int count(String sql, Object... arguments) {
    return Objects.requireNonNull(jdbc.queryForObject(sql, Integer.class, arguments));
  }

  private int refusalRows() {
    return count(
        "SELECT count(*) FROM entity_ordinary_dev_assignment_refusals WHERE assignment_uuid = ?",
        assignment);
  }

  /** PostgreSQL's own clock decides expiry. */
  private void awaitExpiry() {
    jdbc.queryForList(
        "SELECT pg_sleep(greatest(0, ? / 1000.0 - extract(epoch FROM clock_timestamp()) + 0.05))"
            + "::text",
        custody.grant.validBeforeEpochMillis());
  }

  private void awaitAdvisoryWaiter() throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (count("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted")
        == 0) {
      assertThat(System.nanoTime()).isLessThan(deadline);
      Thread.sleep(20);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(20, TimeUnit.SECONDS)) throw new AssertionError("Timed out");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  @Test
  void onlyGameSessionAssignsAndOnlyAccountReadsTheReceipt() {
    assertThat(call("account-service", ingress::assignPreseededActor).refusal)
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(receipt("game-session-service").refusal).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(receipt("account-service").refusal).isEqualTo(Status.Code.NOT_FOUND);
    assertThat(assignmentRows()).isZero();
  }

  private OrdinaryDevPreseededActorAssignmentIngress ingress(AccountStandIn standIn) {
    return ingress(standIn, new TransactionTemplate(transactions));
  }

  private OrdinaryDevPreseededActorAssignmentIngress ingress(
      AccountStandIn standIn, TransactionOperations transaction) {
    return new OrdinaryDevPreseededActorAssignmentIngress(
        new OrdinaryDevPreseededActorAssignmentOwner(
            true,
            "playable-dev",
            standIn,
            (accountUuid, requestUuid) -> identity(),
            (accountUuid, tenantUuid, requestUuid) -> staging,
            (request, accountIdentity, eligibility) -> evidence(),
            characters,
            transaction));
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
    return count(
        "SELECT count(*) FROM entity_preseeded_actor_assignment_operations "
            + "WHERE assignment_uuid = ?",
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
    private Status.Code refusal;

    @Override
    public void onNext(T next) {
      value = next;
    }

    @Override
    public void onError(Throwable failure) {
      refusal = Status.fromThrowable(failure).getCode();
    }

    @Override
    public void onCompleted() {}
  }
}
