package net.firedevops.firemud.entitymanagement.items;

import static net.firedevops.firemud.gamesession.v1.PlayerAction.Kind.KIND_CREATE;
import static net.firedevops.firemud.gamesession.v1.PlayerAction.Kind.KIND_DROP;
import static net.firedevops.firemud.gamesession.v1.PlayerAction.Kind.KIND_GET;
import static net.firedevops.firemud.gamesession.v1.PlayerAction.Kind.KIND_PUT;
import static net.firedevops.firemud.gamesession.v1.PlayerAction.Kind.KIND_REMOVE;
import static net.firedevops.firemud.gamesession.v1.PlayerAction.Kind.KIND_TAKE;
import static net.firedevops.firemud.gamesession.v1.PlayerAction.Kind.KIND_WEAR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import io.grpc.Context;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.authoring.WorldItemPlan;
import net.firedevops.firemud.common.command.ItemBatchContract;
import net.firedevops.firemud.common.command.RegionCommandExamples;
import net.firedevops.firemud.common.testing.WorldContentFixture;
import net.firedevops.firemud.entitymanagement.EntityManagementServiceApplication;
import net.firedevops.firemud.entitymanagement.health.RegionHealthRepository;
import net.firedevops.firemud.entitymanagement.items.WorldItemSetup.Placement;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.service.impl.RegionLookEntities;
import net.firedevops.firemud.entitymanagement.testing.WalkItems;
import net.firedevops.firemud.entitymanagement.v1.HealthActor;
import net.firedevops.firemud.entitymanagement.v1.HealthContribution;
import net.firedevops.firemud.entitymanagement.v1.HealthTarget;
import net.firedevops.firemud.entitymanagement.v1.ItemAnswer;
import net.firedevops.firemud.entitymanagement.v1.ItemBatch;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.ItemMutation;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionRequest;
import net.firedevops.firemud.entitymanagement.v1.SealedHealthPlan;
import net.firedevops.firemud.entitymanagement.v1.SealedItem;
import net.firedevops.firemud.gamesession.v1.ActorPlace;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.LookRead;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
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
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = false)
@SuppressWarnings("resource")
@SpringBootTest(
    webEnvironment = WebEnvironment.NONE,
    classes = EntityManagementServiceApplication.class,
    properties = "spring.grpc.server.port=0")
class RegionItemsPostgresIntegrationTest {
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

  @Autowired private DSLContext dsl;
  @Autowired private PlatformTransactionManager transactions;
  @Autowired private CharacterRepository characters;
  @MockitoBean private GrpcServerLifecycle grpcServerLifecycle;
  private final UUID tenant = UUID.randomUUID();
  private final UUID realm = UUID.randomUUID();
  private final UUID instance = UUID.randomUUID();
  private final UUID version = UUID.randomUUID();
  private final UUID namespace = UUID.randomUUID();
  private final ItemKind lamp = kind("a brass lamp", "brass lamps", "lamp").build();
  private final ItemKind coins =
      kind("a copper coin", "copper coins", "coin").setStacks(true).build();
  private final ItemKind bag = kind("a canvas bag", "canvas bags", "bag").setHolds(1).build();
  private final ItemKind cloak =
      kind("a wool cloak", "wool cloaks", "cloak").setWornWhere("back").build();
  private final ItemKind fixed =
      kind("a fixed lamp", "fixed lamps", "lamp").setCanCarry(false).build();
  private final ItemKind large = kind("a large bag", "large bags", "bag").setHolds(200).build();
  private final List<ItemKind> kinds = List.of(lamp, coins, bag, cloak, fixed, large);
  private final List<Placement> ground =
      List.of(put(lamp, 1), put(coins, 10), put(bag, 1), put(fixed, 1));
  private RegionItemRepository items;
  private WorldItemSetup setup;
  private PlayerExecutionContext ash;
  private PlayerExecutionContext bryn;
  private RegionOwner owner;
  private final AtomicLong tick = new AtomicLong();

  private ItemKind.Builder kind(String name, String plural, String word) {
    return ItemKind.newBuilder()
        .setKindId(UUID.randomUUID().toString())
        .setName(name)
        .setPlural(plural)
        .addWords(word)
        .setCanCarry(true)
        .setGameVersionId(version.toString());
  }

  private static Placement put(ItemKind kind, int quantity) {
    return new Placement(9, UUID.fromString(kind.getKindId()), quantity);
  }

  private PlayerExecutionContext player(int n) {
    return ItemPlayers.assign(characters, tenant, instance, version, realm, namespace, n);
  }

  private RegionOwner nextRegion() {
    return RegionCommandExamples.TURN.getOwner().toBuilder()
        .setRegion(
            RegionCommandExamples.REGION.toBuilder()
                .setTenantId(tenant.toString())
                .setGameInstanceId(instance.toString())
                .setRegionId(UUID.randomUUID().toString()))
        .build();
  }

  private static RegionOwner successor(RegionOwner prior) {
    return prior.toBuilder()
        .setOwnerCount(prior.getOwnerCount() + 1)
        .setExecutorFence(UUID.randomUUID().toString())
        .build();
  }

  private void install(RegionOwner next) {
    var request =
        RegionItemsServiceSettleRegionRequest.newBuilder()
            .setInstalling(next)
            .setNothingForEntity(Empty.getDefaultInstance())
            .build();
    assertThat(items.settle(request).hasInstalledWithoutItems()).isTrue();
    owner = next;
  }

  @BeforeEach
  void start() {
    setup = new WorldItemSetup(dsl, transactions, 200);
    setup.install(tenant, instance, version, kinds, ground);
    items = new RegionItemRepository(dsl, transactions, 100, 200);
    ash = player(1);
    bryn = player(2);
    install(nextRegion());
  }

  private LookRead read(PlayerExecutionContext player, long work) {
    var example = RegionCommandExamples.LOOK;
    return LookRead.newBuilder()
        .setFloor(
            example.getFloor().toBuilder()
                .setRegion(owner.getRegion())
                .setRegionEpoch(owner.getRegionEpoch())
                .setRoomInstanceId(9)
                .setCommittedTick(work))
        .setWork(
            example.getEntity().toBuilder().setLastWorkTick(work).setNoLaterWorkThroughTick(work))
        .setPlayer(player)
        .build();
  }

  private List<ItemFact> ground() {
    return new RegionLookEntities(dsl)
        .read(ReadLookEntitiesRequest.newBuilder().setRead(read(ash, tick.get() - 1)).build())
        .getItemsList();
  }

  private List<ItemFact> carried(PlayerExecutionContext player) {
    return ItemReads.carried(
            dsl, ReadCarriedRequest.newBuilder().setRead(read(player, tick.get() - 1)).build())
        .getItemsList();
  }

  private static ItemFact find(List<ItemFact> all, ItemKind kind) {
    return all.stream().filter(i -> i.getKind().equals(kind)).findFirst().orElseThrow();
  }

  @Test
  void sealedHealthReplayAfterOwnerReplacementKeepsBothActorsAndRejectsAnotherPlan() {
    var player = healthActor(UUID.fromString(ash.getCharacterId()), 17, 20);
    var creature = healthActor(UUID.randomUUID(), 11, 11);
    var plan = healthPlan(player, creature);
    var original = new RegionHealthRepository(dsl);
    original.allocate(plan, owner); // Discard the allocation response as if the caller stopped.
    var allocation = new RegionHealthRepository(dsl).allocate(plan, owner);
    assertThat(allocation.getEffectIdsCount()).isEqualTo(2);
    assertThat(
            dsl.fetchSingle(
                    "select count(*) from entity_region_health_effect where tenant_id=?", tenant)
                .get(0, Integer.class))
        .isEqualTo(2);
    var receipt = original.apply(plan, allocation, owner); // Commit before losing the apply reply.
    var past = owner;
    install(successor(owner));
    var restarted = new RegionHealthRepository(dsl);
    assertThatThrownBy(() -> restarted.apply(plan, allocation, past))
        .isInstanceOf(StatusRuntimeException.class);
    assertThat(restarted.allocate(plan, owner)).isEqualTo(allocation);
    assertThat(restarted.apply(plan, allocation, owner)).isEqualTo(receipt);
    assertThat(receipt.getAnswersList())
        .anySatisfy(answer -> {
          assertThat(answer.getActor()).isEqualTo(player);
          assertThat(answer.getValue().getCurrent()).isEqualTo(14);
        })
        .anySatisfy(answer -> {
          assertThat(answer.getActor()).isEqualTo(creature);
          assertThat(answer.getValue().getCurrent()).isEqualTo(7);
        });
    assertThat(receipt.getAnswersList())
        .allSatisfy(answer -> {
          assertThat(answer.getValue().getRevision()).isOne();
          var stored = health(answer.getActor());
          assertThat(stored.get("current_hp", Integer.class))
              .isEqualTo(answer.getValue().getCurrent());
          assertThat(stored.get("revision", Long.class)).isEqualTo(answer.getValue().getRevision());
        });
    var secondBatch = plan.toBuilder().setBatchId(UUID.randomUUID().toString()).build();
    assertThatThrownBy(() -> restarted.allocate(secondBatch, owner))
        .isInstanceOf(StatusRuntimeException.class);
    var altered = plan.toBuilder();
    altered.getTargetsBuilder(0).getContributionsBuilder(0).setDelta(-99);
    assertThatThrownBy(() -> restarted.allocate(altered.build(), owner))
        .isInstanceOf(StatusRuntimeException.class);
  }

  @Test
  void lateRevisionConflictRollsBackEarlierHealthGuardAndAnswer() {
    var first = healthActor(UUID.fromString("04000000-0000-4000-8000-000000000001"), 17, 20);
    var last = healthActor(UUID.fromString("04000000-0000-4000-8000-000000000002"), 11, 11);
    var plan = healthPlan(first, last);
    var repository = new RegionHealthRepository(dsl);
    var allocation = repository.allocate(plan, owner);
    dsl.execute(
        "update entity_region_health_state set revision=1 where tenant_id=? and actor_id=?",
        tenant,
        UUID.fromString(last.getActorId()));
    assertThatThrownBy(() -> repository.apply(plan, allocation, owner))
        .isInstanceOf(StatusRuntimeException.class);
    assertThat(health(first).get("current_hp", Integer.class)).isEqualTo(17);
    assertThat(health(first).get("revision", Long.class)).isZero();
    assertThat(health(last).get("current_hp", Integer.class)).isEqualTo(11);
    assertThat(
            dsl.fetchSingle(
                    "select count(*) from entity_region_health_tick_guard where tenant_id=?",
                    tenant)
                .get(0, Integer.class))
        .isZero();
    assertThat(
            dsl.fetchSingle(
                    "select count(*) from entity_region_health_effect where tenant_id=? and answer is not null",
                    tenant)
                .get(0, Integer.class))
        .isZero();
  }

  private HealthActor healthActor(UUID actor, int current, int maximum) {
    dsl.execute(
        """
        insert into entity_region_health_state
          (tenant_id,game_instance_id,namespace_id,actor_id,region_id,minimum_hp,current_hp,maximum_hp,revision)
        values (?,?,?,?,?,0,?,?,0)
        """,
        tenant,
        instance,
        namespace,
        actor,
        UUID.fromString(owner.getRegion().getRegionId()),
        current,
        maximum);
    return HealthActor.newBuilder()
        .setNamespaceId(namespace.toString())
        .setActorId(actor.toString())
        .build();
  }

  private org.jooq.Record health(HealthActor actor) {
    return dsl.fetchSingle(
        """
        select current_hp,revision from entity_region_health_state
        where tenant_id=? and game_instance_id=? and namespace_id=? and actor_id=?
        """,
        tenant,
        instance,
        namespace,
        UUID.fromString(actor.getActorId()));
  }

  private SealedHealthPlan healthPlan(HealthActor player, HealthActor creature) {
    var attack = dsl.fetchSingle("select uuidv7()").get(0, UUID.class).toString();
    var response = dsl.fetchSingle("select uuidv7()").get(0, UUID.class).toString();
    var targets =
        List.of(
            HealthTarget.newBuilder()
                .setActor(player)
                .setExpectedRevision(0)
                .addContributions(
                    HealthContribution.newBuilder()
                        .setAdmittedActionId(response)
                        .setSlot(0)
                        .setDelta(-3))
                .build(),
            HealthTarget.newBuilder()
                .setActor(creature)
                .setExpectedRevision(0)
                .addContributions(
                    HealthContribution.newBuilder()
                        .setCommandRootEffectId(attack)
                        .setSlot(0)
                        .setDelta(-4))
                .build());
    return SealedHealthPlan.newBuilder()
        .setSchema(1)
        .setBatchId(UUID.randomUUID().toString())
        .setTurn(CommandTurn.newBuilder().setOwner(owner).setTickId(0))
        .addAllTargets(
            targets.stream()
                .sorted(java.util.Comparator.comparing(t -> t.getActor().getActorId()))
                .toList())
        .build();
  }

  private static String id() {
    var random = UUID.randomUUID();
    return new UUID(
            (System.currentTimeMillis() << 16)
                | 0x7000L
                | (random.getMostSignificantBits() & 0xfffL),
            random.getLeastSignificantBits())
        .toString();
  }

  private static SealedItem create(PlayerExecutionContext player, ItemKind kind, int amount) {
    return action(player, KIND_CREATE, kind, amount, null, null);
  }

  private static SealedItem move(
      PlayerExecutionContext player, Kind action, ItemFact item, int amount) {
    return action(player, action, item.getKind(), amount, item, null);
  }

  private static SealedItem action(
      PlayerExecutionContext player,
      Kind kind,
      ItemKind definition,
      int amount,
      ItemFact item,
      ItemFact container) {
    var mutation = ItemMutation.newBuilder().setKindId(definition.getKindId()).setQuantity(amount);
    var action = PlayerAction.newBuilder().setKind(kind).setItem(definition.getWords(0));
    if (kind != KIND_WEAR && kind != KIND_REMOVE) action.setQuantity(amount);
    if (item != null)
      mutation
          .setItemId(item.getItemId())
          .setExpectedHolder(item.getHolder())
          .setExpectedVersion(item.getVersion());
    if (container != null) {
      action.setContainer(container.getKind().getWords(0));
      mutation
          .setContainerId(container.getItemId())
          .setContainerVersion(container.getVersion())
          .setContainerHolder(container.getHolder());
    }
    return SealedItem.newBuilder()
        .setEffectId(id())
        .setMutation(mutation)
        .setMove(
            PickedMove.newBuilder()
                .setPlayer(player)
                .setAction(action)
                .setCommandId(id())
                .setBindingGeneration("1")
                .setCommandRevision(1)
                .setContentFingerprint(ByteString.copyFrom(new byte[32]))
                .setActorOrder(1)
                .setPlace(
                    ActorPlace.newBuilder()
                        .setRoomInstanceId(9)
                        .setLocationVersion(1)
                        .setLifecycleEpoch(1)))
        .build();
  }

  private ItemBatch batch(SealedItem... members) {
    var batch =
        ItemBatch.newBuilder()
            .setTurn(CommandTurn.newBuilder().setOwner(owner).setTickId(tick.getAndIncrement()))
            .setBatchId(id());
    for (var member : members)
      batch.addMembers(member.toBuilder().setOrdinal(batch.getMembersCount()));
    return seal(batch);
  }

  private static ItemBatch seal(ItemBatch.Builder batch) {
    var sealed = batch.setDigest(ItemBatchContract.digest(batch.build())).build();
    assertThat(ItemBatchContract.valid(sealed)).isTrue();
    return sealed;
  }

  private List<ItemAnswer> apply(SealedItem... members) {
    var batch = batch(members);
    var answers = items.apply(batch).getStored();
    assertThat(ItemBatchContract.answersMatch(batch, answers)).isTrue();
    assertThat(items.apply(batch).getStored()).isEqualTo(answers);
    return answers.getAnswersList();
  }

  private void ok(SealedItem... members) {
    assertThat(apply(members)).allMatch(ItemAnswer::hasApplied);
  }

  private void refused(SealedItem member, String reason) {
    assertThat(apply(member).getFirst().getRefusedReason()).isEqualTo(reason);
  }

  private long total(ItemKind kind) {
    return dsl.fetchSingle(
            "SELECT coalesce(sum(quantity),0) FROM entity_item WHERE tenant_id=? AND kind_id=?",
            tenant,
            UUID.fromString(kind.getKindId()))
        .get(0, Long.class);
  }

  @Test
  void groundAndCarriedUseOneSnapshotAndSetupNeverReplacesMovedItems() {
    var first = find(ground(), lamp);
    assertThat(UUID.fromString(first.getItemId()).version()).isEqualTo(7);
    var get = move(ash, KIND_GET, first, 1);
    var query =
        ReadItemFactsRequest.newBuilder()
            .setTurn(CommandTurn.newBuilder().setOwner(owner).setTickId(0))
            .addMoves(get.getMove())
            .build();
    var facts = items.facts(query);
    try (var clock = Executors.newSingleThreadScheduledExecutor()) {
      var late = Context.current().withDeadlineAfter(-1, TimeUnit.SECONDS, clock);
      assertThatThrownBy(() -> late.call(() -> items.facts(query)))
          .isInstanceOf(StatusRuntimeException.class)
          .hasMessageContaining("DEADLINE_EXCEEDED");
      late.cancel(null);
    }
    assertThat(facts.getFacts(0).getCommandId()).isEqualTo(get.getMove().getCommandId());
    assertThat(facts.getFacts(0).getItemsList()).contains(first);
    assertThatThrownBy(() -> items.facts(query.toBuilder().addMoves(get.getMove()).build()))
        .isInstanceOf(IllegalArgumentException.class);
    var impostor = ash.toBuilder().setAccountId(bryn.getAccountId());
    assertThat(
            items
                .facts(
                    query.toBuilder()
                        .setMoves(0, get.getMove().toBuilder().setPlayer(impostor))
                        .build())
                .getFactsList())
        .singleElement()
        .satisfies(answer -> assertThat(answer.getUnreadable()).isTrue())
        .satisfies(answer -> assertThat(answer.getItemsList()).isEmpty());
    ok(get);
    setup.install(tenant, instance, version, kinds, ground);
    assertThatThrownBy(
            () -> setup.install(tenant, instance, version, kinds, List.of(put(coins, 1))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(find(carried(ash), lamp).getItemId()).isEqualTo(first.getItemId());
    assertThat(carried(bryn)).isEmpty();
    assertThat(ground()).noneMatch(i -> i.getKind().equals(lamp));
    assertThat(total(lamp)).isOne();
    assertThatThrownBy(() ->
            ItemReads.carried(dsl, ReadCarriedRequest.newBuilder().setRead(read(ash, 1)).build()))
        .isInstanceOf(StatusRuntimeException.class);
    assertThatThrownBy(() -> items.facts(query)).isInstanceOf(StatusRuntimeException.class);
    var seen =
        new RegionLookEntities(dsl)
            .read(ReadLookEntitiesRequest.newBuilder().setRead(read(ash, -1)).build());
    assertThat(seen.getProof().getAppliedWorkTick()).isZero();
  }

  @Test
  void publishedPopulationWithoutPortableKindsSurvivesConcurrentSetup() throws Exception {
    var village = UUID.randomUUID();
    var release = UUID.randomUUID();
    var source =
        WorldContentFixture.twoRoomsJson()
            .replace(
                "\"start\":",
                """
                "people":{"guide":{"name":"A guide","names":["guide"],"room":"hall",
                    "look":[{"say":"A guide waits."}],"examine":[{"say":"A red hat."}]}},
                "start":
                """);
    var plan =
        WorldItemPlan.request(
            tenant, village, release, WorldContent.parse(source).things(), room -> 51L);
    assertThat(plan.getKindsList()).isEmpty();
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var calls =
          List.of(setup, new WorldItemSetup(dsl, transactions, 200)).stream()
              .map(owner ->
                  pool.submit(() -> {
                    start.await();
                    owner.install(plan);
                    return true;
                  }))
              .toList();
      start.countDown();
      for (var call : calls) assertThat(call.get(10, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(population(village)).singleElement().asString().contains("guide", "A red hat.");
    assertThatThrownBy(
            () -> setup.install(tenant, UUID.randomUUID(), release, List.of(), List.of()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Different population for this game version");
  }

  @Test
  void publishedPopulationHasOneDurableStartPerInstance() {
    var village = UUID.randomUUID();
    var release = UUID.randomUUID();
    String source =
        WorldContentFixture.villageJson()
            .replace("\"carry\":true", "\"carry\":true,\"starts\":{\"hall\":1}");
    var part = WorldContent.parse(source).things();
    var plan =
        WorldItemPlan.request(
            tenant, village, release, part, room -> room.equals("hall") ? 51L : 52L);
    assertThatThrownBy(
            () -> setup.install(plan.toBuilder().removePopulationRooms("garden").build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> setup.install(plan.toBuilder().clearGround().build()))
        .isInstanceOf(IllegalArgumentException.class);
    setup.install(plan);
    var starts = population(village);
    assertThat(starts).hasSize(2);
    assertThat(starts.get(0)).contains("attendant", "Good day.", "51", "true");
    assertThat(starts.get(1)).contains("dial", "It has a needle.", "52", "player:ready");
    assertThat(
            dsl.execute(
                "UPDATE entity_item SET room_instance_id=52 WHERE tenant_id=? AND game_instance_id=?",
                tenant,
                village))
        .isOne();
    var restarted = new WorldItemSetup(dsl, transactions, 200);
    restarted.install(plan);
    assertThat(population(village)).isEqualTo(starts);
    assertThat(
            dsl.fetch(
                    "SELECT room_instance_id FROM entity_item WHERE tenant_id=? AND game_instance_id=?",
                    tenant,
                    village)
                .getValues(0, Long.class))
        .containsExactly(52L);
    assertThatThrownBy(
            () -> restarted.install(plan.toBuilder().putPopulationRooms("garden", 53L).build()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Different setup for this instance");

    var other = UUID.randomUUID();
    var changed = WorldContent.parse(source.replace("Good day.", "Hello.")).things();
    assertThatThrownBy(() ->
            restarted.install(
                WorldItemPlan.request(
                    tenant, other, release, changed, room -> room.equals("hall") ? 61L : 62L)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Different population for this game version");
    assertThat(population(other)).isEmpty();
    restarted.install(
        WorldItemPlan.request(
            tenant, other, release, part, room -> room.equals("hall") ? 61L : 62L));
    assertThat(population(other)).hasSize(2);
    assertThat(population(village)).isEqualTo(starts);
  }

  private List<String> population(UUID village) {
    return dsl.fetch(
            """
            SELECT to_jsonb(p)::text||':'||xmin::text FROM entity_room_population p
            WHERE tenant_id=? AND game_instance_id=? ORDER BY source_key
            """,
            tenant,
            village)
        .getValues(0, String.class);
  }

  @Test
  void aBatchReadsEachRoomsGroundOnceAndLeavesOutOnlyTheUnconfirmedPlayer() {
    var stranger = ash.toBuilder().setCharacterId(UUID.randomUUID().toString()).build();
    var nextDoor = read(bryn, -1).toBuilder();
    nextDoor.getFloorBuilder().setRoomInstanceId(10);
    var seen =
        new RegionLookEntities(dsl)
            .readAll(
                ReadLookContentsRequest.newBuilder()
                    .addReads(read(stranger, -1))
                    .addReads(read(ash, -1))
                    .addReads(nextDoor)
                    .addReads(read(bryn, -1))
                    .build());
    assertThat(seen.getAnswersCount()).isEqualTo(4);
    assertThat(seen.getAnswers(0).hasProof()).isFalse();
    assertThat(seen.getGroundsCount()).isEqualTo(2);
    assertThat(seen.getAnswers(3).getGround()).isEqualTo(seen.getAnswers(1).getGround());
    assertThat(seen.getGrounds(seen.getAnswers(2).getGround()).getItemsList()).isEmpty();
    assertThat(seen.getGrounds(seen.getAnswers(1).getGround()).getItemsList()).hasSize(4);
    for (var player : List.of(1, 3)) {
      var alone =
          new RegionLookEntities(dsl)
              .read(
                  ReadLookEntitiesRequest.newBuilder()
                      .setRead(read(player == 1 ? ash : bryn, -1))
                      .build());
      assertThat(seen.getAnswers(player).getProof()).isEqualTo(alone.getProof());
      assertThat(seen.getGrounds(seen.getAnswers(player).getGround()).getItemsList())
          .isEqualTo(alone.getItemsList());
    }
  }

  @Test
  void populatedRoomsShareOneGroundPerRoom() {
    var village = UUID.randomUUID();
    var release = UUID.randomUUID();
    String source =
        WorldContentFixture.villageJson()
            .replace("\"carry\":true", "\"carry\":true,\"starts\":{\"hall\":1}");
    var part = WorldContent.parse(source).things();
    setup.install(
        WorldItemPlan.request(
            tenant, village, release, part, key -> key.equals("hall") ? 9L : 10L));
    var first =
        ItemPlayers.assign(characters, tenant, village, release, realm, UUID.randomUUID(), 3);
    var second =
        ItemPlayers.assign(characters, tenant, village, release, realm, UUID.randomUUID(), 4);
    var region = nextRegion().toBuilder();
    region.getRegionBuilder().setGameInstanceId(village.toString());
    install(region.build());
    var garden = read(first, -1).toBuilder();
    garden.getFloorBuilder().setRoomInstanceId(10);
    var batch =
        new RegionLookEntities(dsl)
            .readAll(
                ReadLookContentsRequest.newBuilder()
                    .addReads(read(first, -1))
                    .addReads(read(second, -1))
                    .addReads(garden)
                    .build());
    assertThat(batch.getGroundsList()).hasSize(2);
    int hall = batch.getAnswers(0).getGround();
    assertThat(batch.getAnswers(1).getGround()).isEqualTo(hall);
    assertThat(batch.getGrounds(hall).getSubjectsList())
        .extracting(subject -> subject.getName() + " / " + subject.getLook())
        .containsExactly("An attendant / An attendant waits.");
    assertThat(batch.getGrounds(hall).getItemsList())
        .singleElement()
        .satisfies(item -> assertThat(item.getKind().getName()).isEqualTo("a tag"));
    assertThat(batch.getGrounds(batch.getAnswers(2).getGround()).getSubjectsList()).isEmpty();
  }

  @Test
  void examineWritesOnlyItsPublishedFactAndKeepsTheReplyThroughReplayAndExpiry() {
    var village = UUID.randomUUID();
    var release = UUID.randomUUID();
    var source =
        WorldContentFixture.villageJson()
            .replace(
                "{\"when\":[\"has:tag\"],\"say\":\"A nod.\"}",
                """
                {"when":["player:noticed"],"say":"A nod."},
                {"when":["has:tag"],"say":"The attendant notices your tag."}
                """)
            .replace(
                "{\"say\":\"A neat uniform.\"}",
                """
                {"when":["has:tag"],"say":"A tag pocket.","remember":["player:wrong-line"]},
                {"say":"A neat uniform.","remember":["player:noticed for 2 minutes"]}
                """);
    var part = WorldContent.parse(source).things();
    setup.install(
        WorldItemPlan.request(
            tenant, village, release, part, room -> room.equals("hall") ? 9L : 10L));
    var viewer =
        ItemPlayers.assign(characters, tenant, village, release, realm, UUID.randomUUID(), 3);
    var neighbor =
        ItemPlayers.assign(
            characters,
            tenant,
            village,
            release,
            realm,
            UUID.fromString(viewer.getPlayableStateNamespaceId()),
            4);
    var region = nextRegion().toBuilder();
    region.getRegionBuilder().setGameInstanceId(village.toString());
    install(region.build());

    var examiner = create(viewer, lamp, 1).toBuilder();
    examiner
        .getMoveBuilder()
        .setAction(PlayerAction.newBuilder().setKind(Kind.KIND_EXAMINE).setItem("attendant"));
    examiner.setMutation(ItemMutation.newBuilder().setExaminePlayer(""));
    var inspected = batch(examiner.build());
    var before = dsl.fetchSingle("SELECT clock_timestamp()").get(0, OffsetDateTime.class);
    var first = items.apply(inspected).getStored();
    var afterApply = dsl.fetchSingle("SELECT clock_timestamp()").get(0, OffsetDateTime.class);
    assertThat(first.getAnswers(0).getExamination()).isEqualTo("A neat uniform.");
    var expiration =
        dsl.fetchSingle(
                "SELECT expires_at FROM entity_player_fact WHERE tenant_id=? AND fact_key='noticed'",
                tenant)
            .get(0, OffsetDateTime.class);
    assertThat(expiration).isNotNull().isBetween(before.plusMinutes(2), afterApply.plusMinutes(2));
    var same = new RegionItemRepository(dsl, transactions, 100, 200);
    var next = successor(owner);
    same.settle(settle(next, inspected));
    owner = next;

    var look = new RegionLookEntities(dsl);
    var seen =
        look.readAll(
            ReadLookContentsRequest.newBuilder()
                .addReads(read(viewer, tick.get() - 1))
                .addReads(read(neighbor, tick.get() - 1))
                .build());
    assertThat(seen.getGrounds(seen.getAnswers(0).getGround()).getSubjects(0).getLook())
        .isEqualTo("A nod.");
    assertThat(seen.getGrounds(seen.getAnswers(1).getGround()).getSubjects(0).getLook())
        .isEqualTo("An attendant waits.");
    dsl.execute(
        "UPDATE entity_player_fact SET expires_at=transaction_timestamp()-interval '1 second' WHERE tenant_id=?",
        tenant);
    assertThat(same.apply(inspected).getStored()).isEqualTo(first);
    var after =
        look.read(
            ReadLookEntitiesRequest.newBuilder().setRead(read(viewer, tick.get() - 1)).build());
    assertThat(after.getSubjects(0).getLook()).isEqualTo("An attendant waits.");
    assertThat(
            dsl.fetchSingle(
                    "SELECT count(*) FROM entity_player_fact WHERE tenant_id=? AND fact_key='noticed' AND expires_at < now()",
                    tenant)
                .get(0, Long.class))
        .isOne();
    assertThat(
            dsl.fetchSingle("SELECT count(*) FROM entity_player_fact WHERE tenant_id=?", tenant)
                .get(0, Long.class))
        .isOne();
    var tag =
        ItemKind.newBuilder()
            .setKindId(
                net.firedevops.firemud.common.authoring.WorldThings.kindId(tenant, "tag")
                    .toString())
            .addWords("tag")
            .build();
    ok(create(viewer, tag, 1));
    var holding =
        look.read(
            ReadLookEntitiesRequest.newBuilder().setRead(read(viewer, tick.get() - 1)).build());
    assertThat(holding.getSubjects(0).getLook()).isEqualTo("The attendant notices your tag.");
  }

  @Test
  void theLaunchedWalkPlacesItsThingsOnce() {
    var other = UUID.randomUUID();
    var published = UUID.randomUUID();
    WalkItems.install(dsl, transactions, tenant, other, published, 9);
    var walker =
        ItemPlayers.assign(characters, tenant, other, published, realm, UUID.randomUUID(), 3);
    var region = nextRegion().toBuilder();
    region.getRegionBuilder().setGameInstanceId(other.toString());
    install(region.build());
    var look = new RegionLookEntities(dsl);
    var first =
        look.read(ReadLookEntitiesRequest.newBuilder().setRead(read(walker, -1)).build())
            .getItemsList();
    assertThat(first)
        .extracting(i -> i.getQuantity() + " " + i.getKind().getName())
        .containsExactlyInAnyOrder(
            "1 a brass lamp", "1 a canvas bag", "10 a copper coin", "1 a wool cloak");

    var light =
        first.stream()
            .filter(i -> i.getKind().getWordsList().contains("lamp"))
            .findFirst()
            .orElseThrow();
    ok(move(walker, KIND_GET, light, 1));
    assertThat(
            dsl.fetchSingle(
                    "SELECT action FROM entity_item_change WHERE tenant_id=? AND game_instance_id=?",
                    tenant,
                    other)
                .get(0, String.class))
        .isEqualTo("GET");
    WalkItems.install(dsl, transactions, tenant, other, published, 9);
    assertThat(carried(walker)).extracting(ItemFact::getItemId).containsExactly(light.getItemId());
    assertThat(
            look.read(ReadLookEntitiesRequest.newBuilder().setRead(read(walker, 0)).build())
                .getItemsList())
        .containsExactlyInAnyOrderElementsOf(first.stream().filter(i -> !i.equals(light)).toList());
  }

  @Test
  void sealOrderChoosesOneLampAndChargesOnlyTheCoinsLeft() {
    var brass = find(ground(), lamp);
    var money = find(ground(), coins);
    var race = apply(move(ash, KIND_GET, brass, 1), move(bryn, KIND_GET, brass, 1));
    assertThat(race.getFirst().hasApplied()).isTrue();
    assertThat(race.getLast().getRefusedReason()).isEqualTo("ITEM_CHANGED");
    assertThat(total(lamp)).isOne();
    ok(move(ash, KIND_GET, money, 3), move(bryn, KIND_GET, money, 3));
    assertThat(find(carried(ash), coins).getQuantity()).isEqualTo(3);
    assertThat(find(carried(bryn), coins).getQuantity()).isEqualTo(3);
    assertThat(find(ground(), coins).getQuantity()).isEqualTo(4);
    var shortage = apply(move(ash, KIND_GET, money, 3), move(bryn, KIND_GET, money, 3));
    assertThat(shortage.getFirst().hasApplied()).isTrue();
    assertThat(shortage.getLast().getRefusedReason()).isEqualTo("NOT_ENOUGH");
    assertThat(total(coins)).isEqualTo(10);
    ok(
        move(ash, KIND_DROP, find(carried(ash), coins), 6),
        move(bryn, KIND_DROP, find(carried(bryn), coins), 3));
    assertThat(find(ground(), coins).getQuantity()).isEqualTo(10);
    assertThat(total(coins)).isEqualTo(10);
    ok(move(ash, KIND_DROP, find(carried(ash), lamp), 1));
    refused(move(bryn, KIND_GET, brass, 1), "ITEM_CHANGED");
    ok(move(bryn, KIND_GET, find(ground(), lamp), 1));
    assertThat(total(lamp)).isOne();
    ok(create(bryn, coins, 2));
    assertThat(total(coins)).isEqualTo(12);
  }

  @Test
  void bagFollowsItsHolderAndContentsAreOnlyReadForTake() {
    var canvas = find(ground(), bag);
    ok(move(ash, KIND_GET, find(ground(), lamp), 1));
    var brass = find(carried(ash), lamp);
    ok(action(ash, KIND_PUT, lamp, 1, brass, canvas));
    assertThat(ground()).contains(canvas).noneMatch(item -> item.getKind().equals(lamp));
    ok(move(ash, KIND_GET, find(ground(), coins), 3));
    refused(action(ash, KIND_PUT, coins, 1, find(carried(ash), coins), canvas), "CONTAINER_FULL");
    ok(move(bryn, KIND_GET, canvas, 1));
    var owned = find(carried(bryn), bag);
    var take =
        action(
            bryn,
            KIND_TAKE,
            lamp,
            1,
            brass.toBuilder().setHolder(ItemFact.Holder.HOLDER_CONTAINER).build(),
            owned);
    var request =
        ReadItemFactsRequest.newBuilder()
            .setTurn(CommandTurn.newBuilder().setOwner(owner).setTickId(tick.get()))
            .addMoves(take.getMove())
            .addMoves(move(ash, KIND_DROP, find(carried(ash), coins), 1).getMove())
            .build();
    var facts = items.facts(request);
    var inside = find(facts.getFacts(0).getItemsList(), lamp);
    assertThat(inside.getContainerId()).isEqualTo(owned.getItemId());
    assertThat(facts.getFacts(1).getItemsList()).noneMatch(i -> i.getKind().equals(lamp));
    refused(action(ash, KIND_TAKE, lamp, 1, inside, canvas), "ITEM_CHANGED");
    ok(action(bryn, KIND_TAKE, lamp, 1, inside, owned));
    var lampAgain = find(carried(bryn), lamp);
    refused(action(bryn, KIND_PUT, bag, 1, owned, lampAgain), "NOT_CONTAINER");
    ok(create(bryn, bag, 1));
    var second =
        carried(bryn).stream()
            .filter(i -> i.getKind().equals(bag) && !i.getItemId().equals(owned.getItemId()))
            .findFirst()
            .orElseThrow();
    refused(action(bryn, KIND_PUT, bag, 1, owned, second), "NOT_CONTAINER");
    assertThat(total(lamp)).isOne();
    assertThat(total(coins)).isEqualTo(10);
  }

  private AtomicInteger countStatements() {
    var count = new AtomicInteger();
    items =
        new RegionItemRepository(
            DSL.using(
                dsl.configuration()
                    .deriveAppending(
                        ExecuteListener.onExecuteStart(ctx -> count.incrementAndGet()))),
            transactions,
            100,
            200);
    return count;
  }

  /**
   * Counts can include this connection's earlier unflushed work. Compare two readings.
   *
   * <p>Leaves out the item kinds: PostgreSQL may scan all of that small table for each item,
   * depending on when it last gathered statistics. {@link #kindRowsRead} counts them where the test
   * gives that table other kinds and current statistics.
   */
  private long rowsRead() {
    return dsl.fetchSingle(
            """
            SELECT coalesce(sum(seq_tup_read+idx_tup_fetch),0) FROM pg_stat_xact_user_tables
            WHERE schemaname=current_schema() AND relname IN ('entity_item_region','entity_item',
              'characters','entity_preseeded_actor_assignment_operations','entity_preseeded_actor_runtime_projections')
            """)
        .get(0, Long.class);
  }

  private long kindRowsRead() {
    return dsl.fetchSingle(
            """
            SELECT coalesce(sum(seq_tup_read+idx_tup_fetch),0) FROM pg_stat_xact_user_tables
            WHERE schemaname=current_schema() AND relname='entity_item_kind'
            """)
        .get(0, Long.class);
  }

  private static PickedMove takeFrom(PlayerExecutionContext player, String container) {
    var pick = RegionCommandExamples.GET_LAMP.toBuilder().setCommandId(id()).setPlayer(player);
    pick.getPlaceBuilder().setRoomInstanceId(10);
    pick.getActionBuilder().setKind(KIND_TAKE).setContainer(container);
    return pick.build();
  }

  @Test
  void packedRoomReadsOnlyTheSelectedBagOnceForBothPlayers() {
    dsl.execute(
        """
        INSERT INTO entity_item(tenant_id,item_id,kind_id,kind_version_id,stacks,quantity,version,game_instance_id,room_instance_id)
        SELECT ?,uuidv7(),?,?,false,1,1,?,10 FROM generate_series(1,100)
        """,
        tenant,
        UUID.fromString(large.getKindId()),
        version,
        instance);
    assertThat(
            dsl.execute(
                """
                INSERT INTO entity_item(tenant_id,item_id,kind_id,kind_version_id,stacks,quantity,version,container_id)
                SELECT tenant_id,uuidv7(),?,?,false,1,1,item_id FROM entity_item CROSS JOIN generate_series(1,200)
                WHERE tenant_id=? AND game_instance_id=? AND room_instance_id=10
                """,
                UUID.fromString(lamp.getKindId()),
                version,
                tenant,
                instance))
        .isEqualTo(20000);
    // Kinds that nobody holds. Reading them for every item would go far past the limit below.
    dsl.execute(
        """
        INSERT INTO entity_item_kind(tenant_id,kind_id,game_version_id,name,plural,words,stacks,can_carry,holds)
        SELECT ?,gen_random_uuid(),?,'a pebble','pebbles',ARRAY['pebble'],false,true,0 FROM generate_series(1,2000)
        """,
        tenant,
        version);
    dsl.execute("ANALYZE entity_item_kind");
    var count = countStatements();
    var request =
        ReadItemFactsRequest.newBuilder()
            .setTurn(CommandTurn.newBuilder().setOwner(owner).setTickId(tick.get()))
            .addMoves(takeFrom(ash, "the BAG"));
    var first = items.facts(request.build()).getFacts(0);
    int one = count.getAndSet(0);
    request.addMoves(takeFrom(bryn, "large bags"));
    var read = new TransactionTemplate(transactions);
    read.setReadOnly(true);
    read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    read.executeWithoutResult(status -> {
      long before = rowsRead();
      long kindsBefore = kindRowsRead();
      var response = items.facts(request.build());
      long rows = rowsRead() - before;
      long kindRows = kindRowsRead() - kindsBefore;
      int bytes = response.getSerializedSize();
      System.out.println(
          "Entity items for 2 TAKE commands in 100 full bags, "
              + count.get()
              + " statements, "
              + rows
              + " rows read, "
              + kindRows
              + " kind rows read, "
              + bytes
              + " bytes");
      assertThat(count.get()).isEqualTo(one);
      assertThat(rows).isPositive().isLessThan(1500L);
      assertThat(kindRows).isPositive().isLessThan(1500L);
      assertThat(bytes).isLessThan(200000);
      assertThat(response.getFacts(0)).isEqualTo(first);
      assertThat(response.getFacts(1).getItemsList()).isEqualTo(first.getItemsList());
      var facts = first.getItemsList();
      assertThat(facts).hasSize(300);
      assertThat(facts.subList(0, 100)).allMatch(item -> item.getKind().equals(large));
      assertThat(facts.subList(100, 300))
          .allMatch(item -> item.getContainerId().equals(facts.getFirst().getItemId()));
    });

    // Only Ash now has a second kind of bag. Neither command should see the other's contents.
    ok(create(ash, bag, 1));
    request.getTurnBuilder().setTickId(tick.get());
    var mixed = items.facts(request.build());
    assertThat(mixed.getFacts(0).getItemsList())
        .hasSize(101)
        .noneMatch(item -> item.getHolder() == ItemFact.Holder.HOLDER_CONTAINER);
    assertThat(mixed.getFacts(1).getItemsList()).isEqualTo(first.getItemsList());
  }

  @Test
  void fixedItemsWornItemsAndOccupiedSlotsDoNotMove() {
    refused(move(ash, KIND_GET, find(ground(), fixed), 1), "NOT_PORTABLE");
    ok(move(ash, KIND_GET, find(ground(), lamp), 1));
    refused(move(ash, KIND_WEAR, find(carried(ash), lamp), 1), "NOT_WEARABLE");
    ok(create(ash, cloak, 2));
    var first = find(carried(ash), cloak);
    ok(move(ash, KIND_WEAR, first, 1));
    var worn = find(carried(ash), cloak);
    assertThat(worn.getWornWhere()).isEqualTo("back");
    var second =
        carried(ash).stream()
            .filter(i -> i.getKind().equals(cloak) && i.getWornWhere().isEmpty())
            .findFirst()
            .orElseThrow();
    refused(move(ash, KIND_WEAR, second, 1), "SLOT_TAKEN");
    refused(move(ash, KIND_DROP, worn, 1), "WORN");
    refused(action(ash, KIND_PUT, cloak, 1, worn, find(ground(), bag)), "WORN");
    ok(move(ash, KIND_REMOVE, worn, 1));
    ok(move(ash, KIND_DROP, find(carried(ash), cloak), 1));
    assertThat(total(cloak)).isEqualTo(2);
  }

  @Test
  void fullHoldersStillAllowAMergeAndNeverLoseAnItem() {
    items = new RegionItemRepository(dsl, transactions, 1, 4);
    ok(move(ash, KIND_GET, find(ground(), coins), 1));
    refused(move(ash, KIND_GET, find(ground(), lamp), 1), "CARRY_FULL");
    ok(move(ash, KIND_GET, find(ground(), coins), 1));
    ok(create(bryn, lamp, 1));
    refused(move(bryn, KIND_DROP, find(carried(bryn), lamp), 1), "GROUND_FULL");
    ok(move(ash, KIND_DROP, find(carried(ash), coins), 2));
    assertThat(total(coins)).isEqualTo(10);
    assertThat(total(lamp)).isEqualTo(2);
  }

  private static RegionItemsServiceSettleRegionRequest settle(RegionOwner next, ItemBatch batch) {
    return RegionItemsServiceSettleRegionRequest.newBuilder()
        .setInstalling(next)
        .setOpenBatch(batch)
        .build();
  }

  @Test
  void twoSendsTakeoverAndLateSendAlwaysReturnTheSameAnswer() {
    long expected = 10;
    // Both sends are identical, so these are all distinct orders through the region lock.
    for (String order : List.of("AAS", "ASA", "SAA")) {
      install(nextRegion());
      var batch = batch(create(ash, coins, 2));
      var next = successor(owner);
      var request = settle(next, batch);
      ItemBatchAnswers first = null;
      for (char operation : order.toCharArray()) {
        items = new RegionItemRepository(dsl, transactions, 100, 200);
        var result =
            operation == 'A' ? items.apply(batch).getStored() : items.settle(request).getSettled();
        assertThat(ItemBatchContract.answersMatch(batch, result)).isTrue();
        if (first == null) first = result;
        assertThat(result).isEqualTo(first);
      }
      assertThat(items.apply(batch).getStored()).isEqualTo(first);
      assertThat(items.settle(request).getSettled()).isEqualTo(first);
      if (order.startsWith("S")) {
        assertThat(first.getAnswers(0).hasNever()).isTrue();
      } else {
        assertThat(first.getAnswers(0).hasApplied()).isTrue();
        expected += 2;
      }
      assertThat(total(coins)).isEqualTo(expected);
      owner = next;
      ok(create(ash, coins, 1));
      ok(create(bryn, coins, 1));
      expected += 2;
      assertThat(items.settle(request).getSettled()).isEqualTo(first);
      assertThat(items.apply(batch).getStored()).isEqualTo(first);
      assertThat(total(coins)).isEqualTo(expected);
    }
  }

  @Test
  void delayedEmptySettlementIsIndependentAndCannotUndoALaterApply() {
    var delayed = successor(successor(nextRegion()));
    var empty =
        RegionItemsServiceSettleRegionRequest.newBuilder()
            .setInstalling(delayed)
            .setNothingForEntity(Empty.getDefaultInstance())
            .build();
    var earlier = batch(create(ash, coins, 1));
    var first = items.apply(earlier);
    assertThat(first.getStored().getAnswers(0).hasApplied()).isTrue();

    // Hold the active region's row while a separate transaction installs the other region.
    var independent = new TransactionTemplate(transactions);
    independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    new TransactionTemplate(transactions)
        .executeWithoutResult(status -> {
          dsl.fetchSingle(
              "SELECT 1 FROM entity_item_region WHERE tenant_id=? AND game_instance_id=? AND"
                  + " region_id=? FOR UPDATE",
              tenant,
              instance,
              UUID.fromString(owner.getRegion().getRegionId()));
          independent.executeWithoutResult(
              other -> assertThat(items.settle(empty).hasInstalledWithoutItems()).isTrue());
        });
    owner = delayed;
    var award = batch(create(bryn, coins, 2));
    var answer = items.apply(award);
    assertThat(answer.getStored().getAnswers(0).hasApplied()).isTrue();
    assertThat(items.settle(empty).hasInstalledWithoutItems()).isTrue();
    assertThat(items.apply(award)).isEqualTo(answer);
    assertThat(items.apply(earlier)).isEqualTo(first);
    assertThat(items.apply(seal(award.toBuilder().setBatchId(id()))).hasStaleTick()).isTrue();

    // An intervening owner need never have contacted Entity.
    install(successor(successor(delayed)));
    assertThat(items.settle(empty).hasStaleOwner()).isTrue();
    assertThat(items.apply(award)).isEqualTo(answer);
    assertThat(total(coins)).isEqualTo(13);
  }

  @Test
  void aLostAwardReplyAndNewOwnerGiveExactlyOneItemAndOneStack() {
    var grant = batch(create(ash, lamp, 1), create(bryn, coins, 6));
    var committed = items.apply(grant).getStored();
    assertThat(committed.getAnswersList()).hasSize(2).allMatch(ItemAnswer::hasApplied);
    var lampHolder = carried(ash);
    var coinHolder = carried(bryn);
    assertThat(lampHolder).singleElement().isEqualTo(find(lampHolder, lamp));
    assertThat(coinHolder).singleElement().isEqualTo(find(coinHolder, coins));
    assertThat(lampHolder.getFirst().getQuantity()).isOne();
    assertThat(coinHolder.getFirst().getQuantity()).isEqualTo(6);

    // Discard the response, replace the command owner and resume from the retained batch.
    var restarted = new RegionItemRepository(dsl, transactions, 100, 200);
    var replacement = successor(owner);
    assertThat(restarted.settle(settle(replacement, grant)).getSettled()).isEqualTo(committed);
    owner = replacement;
    assertThat(restarted.apply(grant).getStored()).isEqualTo(committed);
    var changed =
        seal(
            grant.toBuilder()
                .setMembers(
                    1,
                    grant.getMembers(1).toBuilder()
                        .setMove(
                            grant.getMembers(1).getMove().toBuilder()
                                .setAction(
                                    grant.getMembers(1).getMove().getAction().toBuilder()
                                        .setQuantity(7)))
                        .setMutation(
                            grant.getMembers(1).getMutation().toBuilder().setQuantity(7))));
    assertThat(restarted.apply(changed).hasDigestConflict()).isTrue();
    assertThat(carried(ash)).containsExactlyElementsOf(lampHolder);
    assertThat(carried(bryn)).containsExactlyElementsOf(coinHolder);
  }

  @Test
  void oldEpochWrongOwnerContradictoryDigestAndDisplacedAnswersChangeNothing() {
    owner = nextRegion();
    var unknown = batch(create(ash, coins, 1));
    assertThat(items.apply(unknown).hasNotOwner()).isTrue();
    var next = successor(owner);
    var never = items.settle(settle(next, unknown));
    assertThat(never.getSettled().getAnswers(0).hasNever()).isTrue();
    assertThat(items.apply(unknown).getStored()).isEqualTo(never.getSettled());
    assertThat(items.settle(settle(owner, unknown)).hasStaleOwner()).isTrue();
    owner = next;
    var saved = batch(create(ash, coins, 3));
    var answer = items.apply(saved);
    assertThat(answer.getStored().getAnswers(0).hasApplied()).isTrue();
    var other =
        seal(saved.toBuilder().setMembers(0, create(ash, coins, 5).toBuilder().setOrdinal(0)));
    assertThat(items.apply(other).hasDigestConflict()).isTrue();
    assertThat(items.apply(saved.toBuilder().setDigest("changed").build()).hasDigestConflict())
        .isTrue();
    assertThat(items.settle(settle(successor(owner), other)).hasConflictingRequest()).isTrue();
    var later = successor(owner).toBuilder().setRegionEpoch(owner.getRegionEpoch() + 1).build();
    assertThat(items.settle(settle(later, saved)).hasConflictingRequest()).isTrue();
    assertThat(items.apply(saved)).isEqualTo(answer);
    ok(create(ash, coins, 1));
    assertThat(items.apply(saved).hasStaleTick()).isTrue();
    assertThat(items.settle(settle(successor(owner), saved)).hasConflictingRequest()).isTrue();
    install(later);
    assertThat(items.apply(saved).hasNotOwner()).isTrue();
    tick.set(0);
    ok(create(ash, coins, 1));
    assertThat(total(coins)).isEqualTo(15);
  }

  @Test
  void concurrentSendsCommitOnceAndARolledBackAnswerLeavesNoChanges() throws Exception {
    var batch = batch(create(ash, coins, 4));
    new TransactionTemplate(transactions)
        .executeWithoutResult(status -> {
          assertThat(items.apply(batch).getStored().getAnswers(0).hasApplied()).isTrue();
          status.setRollbackOnly();
        });
    assertThat(total(coins)).isEqualTo(10);
    var start = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first =
          workers.submit(() -> {
            start.await();
            return items.apply(batch);
          });
      var second =
          workers.submit(() -> {
            start.await();
            return items.apply(batch);
          });
      start.countDown();
      var result = first.get(10, TimeUnit.SECONDS);
      assertThat(result.getStored().getAnswers(0).hasApplied()).isTrue();
      assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(result);
    }
    assertThat(total(coins)).isEqualTo(14);
    assertThat(
            dsl.fetchSingle("SELECT count(*) FROM entity_item_change WHERE tenant_id=?", tenant)
                .get(0, Integer.class))
        .isOne();
    dsl.execute(
        "UPDATE entity_item_change SET changed_at=now()-interval '31 days' WHERE tenant_id=?",
        tenant);
    new ItemHistory(dsl, transactions, 30).clean();
    assertThat(
            dsl.fetchSingle("SELECT count(*) FROM entity_item_change WHERE tenant_id=?", tenant)
                .get(0, Integer.class))
        .isZero();
    assertThat(items.apply(batch).getStored().getAnswers(0).hasApplied()).isTrue();
    assertThat(total(coins)).isEqualTo(14);
  }

  @Test
  void oneAndTwoHundredMembersUseTheSameStatementsAndReadOnlyTheirOwnRows() {
    var people = new ArrayList<PlayerExecutionContext>();
    people.add(ash);
    people.add(bryn);
    new TransactionTemplate(transactions)
        .executeWithoutResult(status -> {
          for (int n = 3; n <= 200; n++) people.add(player(n));
        });
    var count = countStatements();
    int one = measure(count, List.of(ash));
    // No ANALYZE. These worlds and items do not belong to any requested holder.
    dsl.execute(
        """
        INSERT INTO entity_item(tenant_id,item_id,kind_id,kind_version_id,stacks,quantity,version,game_instance_id,room_instance_id)
        SELECT ?,uuidv7(),?,?,false,1,1,gen_random_uuid(),9 FROM generate_series(1,20000)
        """,
        tenant,
        UUID.fromString(lamp.getKindId()),
        version);
    dsl.execute(
        """
        INSERT INTO entity_item_region(tenant_id,game_instance_id,region_id,region_epoch,executor_fence,owner_count)
        SELECT ?,gen_random_uuid(),gen_random_uuid(),1,'first',1 FROM generate_series(1,20000)
        """,
        tenant);
    assertThat(measure(count, List.of(bryn))).isEqualTo(one);
    assertThat(measure(count, people)).isEqualTo(one);
    assertThat(total(coins)).isEqualTo(212);
  }

  private int measure(AtomicInteger count, List<PlayerExecutionContext> people) {
    var award = batch(people.stream().map(p -> create(p, coins, 1)).toArray(SealedItem[]::new));
    count.set(0);
    long then = System.nanoTime();
    var rows =
        new TransactionTemplate(transactions)
            .execute(status -> {
              long before = rowsRead();
              var result = items.apply(award);
              assertThat(result.getStored().getAnswersList())
                  .hasSize(people.size())
                  .allMatch(ItemAnswer::hasApplied);
              return rowsRead() - before;
            });
    long elapsed = Duration.ofNanos(System.nanoTime() - then).toMillis();
    System.out.println(
        "Entity items for "
            + people.size()
            + " members, "
            + count.get()
            + " statements, "
            + rows
            + " rows read, "
            + elapsed
            + " ms");
    assertThat(rows).isPositive().isLessThan(500L + people.size() * 30L);
    return count.get();
  }

  /** A replacement world keeps the namespace, so what a character carries comes with them. */
  private void brynCarriesAnItemFromTheNextVersion() {
    var next = UUID.randomUUID();
    var relic = kind("a next relic", "next relics", "relic").setGameVersionId(next.toString());
    setup.install(
        tenant, UUID.randomUUID(), next, List.of(relic.build()), List.of(put(relic.build(), 1)));
    assertThat(
            dsl.execute(
                """
                UPDATE entity_item SET game_instance_id=NULL,room_instance_id=NULL,namespace_id=?,character_id=?
                WHERE tenant_id=? AND kind_id=?
                """,
                namespace,
                UUID.fromString(bryn.getCharacterId()),
                tenant,
                UUID.fromString(relic.getKindId())))
        .isOne();
  }

  @Test
  void anItemFromAnotherVersionDoesNotStopSomeoneElsesPlan() {
    brynCarriesAnItemFromTheNextVersion();
    var groundLamp = find(ground(), lamp);
    var ashMove = move(ash, KIND_GET, groundLamp, 1);
    var request =
        ReadItemFactsRequest.newBuilder()
            .setTurn(CommandTurn.newBuilder().setOwner(owner).setTickId(tick.get()))
            .addMoves(ashMove.getMove())
            .addMoves(move(bryn, KIND_GET, find(ground(), coins), 1).getMove())
            .build();
    var facts = items.facts(request);
    assertThat(facts.getFactsCount()).isEqualTo(2);
    assertThat(facts.getFacts(0).getCommandId()).isEqualTo(ashMove.getMove().getCommandId());
    assertThat(facts.getFacts(0).getUnreadable()).isFalse();
    assertThat(facts.getFacts(0).getItemsList()).contains(groundLamp);
  }

  @Test
  void anItemFromAnotherVersionDoesNotStopSomeoneElsesChange() {
    brynCarriesAnItemFromTheNextVersion();
    var answers = apply(create(ash, coins, 1), create(bryn, coins, 1));
    assertThat(answers).hasSize(2);
    assertThat(answers.getFirst().hasApplied()).isTrue();
    assertThat(find(carried(ash), coins).getQuantity()).isEqualTo(1);
  }

  @Test
  void everyInstanceOfAVersionSharesTheWholeDefinitionSetEvenWhenEmpty() {
    setup.install(tenant, UUID.randomUUID(), version, kinds.reversed(), List.of());
    for (var changed :
        List.of(
            List.<ItemKind>of(),
            List.of(lamp),
            List.of(lamp, coins, bag, cloak, fixed, large, kind("a hat", "hats", "hat").build()),
            List.of(
                lamp.toBuilder().setName("a different lamp").build(),
                coins,
                bag,
                cloak,
                fixed,
                large))) {
      assertThatThrownBy(
              () -> setup.install(tenant, UUID.randomUUID(), version, changed, List.of()))
          .isInstanceOf(IllegalArgumentException.class);
    }
    var empty = UUID.randomUUID();
    var a = UUID.randomUUID();
    var b = UUID.randomUUID();
    setup.install(tenant, a, empty, List.of(), List.of());
    var addition = lamp.toBuilder().setGameVersionId(empty.toString()).build();
    assertThatThrownBy(() -> setup.install(tenant, b, empty, List.of(addition), List.of()))
        .isInstanceOf(IllegalArgumentException.class);
    setup.install(tenant, b, empty, List.of(), List.of());
    setup.install(tenant, a, empty, List.of(), List.of());
  }

  @Test
  void theNextVersionCanKeepTheSameItemKinds() {
    var next = UUID.randomUUID();
    var same = lamp.toBuilder().setGameVersionId(next.toString()).build();
    setup.install(tenant, UUID.randomUUID(), next, List.of(same), List.of(put(same, 1)));
  }

  @Test
  void carriedThingsFollowTheirKindIntoTheNextVersionAndTheRestIsKeptUnused() {
    ok(create(ash, lamp, 1), create(bryn, bag, 1));
    ok(create(ash, cloak, 1));
    ok(action(ash, KIND_WEAR, cloak, 1, find(carried(ash), cloak), null));
    var next = UUID.randomUUID();
    var world = UUID.randomUUID();
    var renamed =
        lamp.toBuilder().setGameVersionId(next.toString()).setName("a polished lamp").build();
    var coin = coins.toBuilder().setGameVersionId(next.toString()).build();
    setup.install(tenant, world, next, List.of(renamed, coin), List.of(put(coin, 3)));
    var former = ash;
    ash = ItemPlayers.assign(characters, tenant, world, next, realm, namespace, 3);
    // The fixture makes a new character for each world. Hand over what the old one carried.
    dsl.execute(
        "UPDATE entity_item SET character_id=? WHERE character_id=?",
        UUID.fromString(ash.getCharacterId()),
        UUID.fromString(former.getCharacterId()));
    owner =
        owner.toBuilder()
            .setRegion(owner.getRegion().toBuilder().setGameInstanceId(world.toString()))
            .build();
    install(owner);
    tick.set(0);
    var before = carried(ash);
    assertThat(before).hasSize(2);
    var old = find(before, renamed);
    assertThat(old.getUnusable()).isFalse();
    var kept = find(before, cloak);
    assertThat(kept.getUnusable()).isTrue();
    var added = cloak.toBuilder().setGameVersionId(next.toString()).build();
    assertThatThrownBy(() ->
            setup.install(
                tenant, UUID.randomUUID(), next, List.of(renamed, coin, added), List.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(find(carried(ash), cloak).getUnusable()).isTrue();
    refused(move(ash, KIND_DROP, kept, 1), "OUT_OF_USE");
    ok(move(ash, KIND_REMOVE, kept, 1));
    ok(move(ash, KIND_DROP, old, 1));
    assertThat(find(ground(), renamed).getItemId()).isEqualTo(old.getItemId());
    assertThat(carried(ash)).singleElement().matches(ItemFact::getUnusable);
  }

  @Test
  void anActorWithoutRecordsIsRefusedAlone() {
    var stranger = bryn.toBuilder().setCharacterId(UUID.randomUUID().toString()).build();
    var request =
        ReadItemFactsRequest.newBuilder()
            .setTurn(CommandTurn.newBuilder().setOwner(owner).setTickId(tick.get()))
            .addMoves(move(stranger, KIND_GET, find(ground(), lamp), 1).getMove())
            .addMoves(move(ash, KIND_GET, find(ground(), lamp), 1).getMove())
            .build();
    var facts = items.facts(request).getFactsList();
    assertThat(facts.getFirst().getUnreadable()).isTrue();
    assertThat(facts.getLast().getItemsCount()).isPositive();
    var answers = apply(create(stranger, coins, 1), create(ash, coins, 1));
    assertThat(answers.getFirst().getRefusedReason()).isEqualTo("ITEMS_UNREADABLE");
    assertThat(answers.getLast().hasApplied()).isTrue();
  }

  /** As much as a content file may place. The launch waits ten seconds for it. */
  @Test
  void theLargestWorldIsSetUpWellWithinTheLaunchsWait() {
    var most = new ArrayList<ItemKind>();
    var placed = new ArrayList<Placement>();
    var next = UUID.randomUUID();
    for (int i = 0; i < 500; i++) {
      var kind =
          kinds.getFirst().toBuilder()
              .setKindId(UUID.randomUUID().toString())
              .setGameVersionId(next.toString())
              .setStacks(false)
              .setHolds(0)
              .setWornWhere("")
              .build();
      most.add(kind);
      placed.add(new Placement(1000 + i, UUID.fromString(kind.getKindId()), 20));
    }
    var world = UUID.randomUUID();
    long started = System.nanoTime();
    setup.install(tenant, world, next, most, placed);
    long first = System.nanoTime();
    setup.install(tenant, world, next, most.reversed(), placed.reversed());
    long repeated = System.nanoTime();
    System.out.printf(
        "ITEM_SETUP things=500 placed=10000 ms=%d repeatMs=%d%n",
        (first - started) / 1_000_000, (repeated - first) / 1_000_000);
    assertThat(Duration.ofNanos(first - started)).isLessThan(Duration.ofSeconds(5));
  }

  @Test
  void aKindCannotStartStacking() {
    var next = UUID.randomUUID();
    var heap = lamp.toBuilder().setGameVersionId(next.toString()).setStacks(true).build();
    assertThatThrownBy(
            () -> setup.install(tenant, UUID.randomUUID(), next, List.of(heap), List.of()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theWorldDecidesTheVersionWhicheverActorComesFirst() {
    var wrong =
        ItemPlayers.assign(characters, tenant, instance, new UUID(9, 9), realm, namespace, 3);
    var early =
        ItemPlayers.assign(characters, tenant, instance, new UUID(-1, -1), realm, namespace, 4);
    for (var bad : List.of(wrong, early)) {
      var good = create(ash, coins, 1);
      var other = create(bad, coins, 1);
      var first = apply(good, other);
      var last = apply(create(bad, coins, 1), create(ash, coins, 1));
      assertThat(List.of(first.getFirst(), last.getLast())).allMatch(ItemAnswer::hasApplied);
      assertThat(List.of(first.getLast(), last.getFirst()))
          .allMatch(answer -> answer.getRefusedReason().equals("ITEMS_UNREADABLE"));
      assertThat(
              dsl.fetchCount(
                  DSL.table("entity_item"),
                  DSL.field("character_id", UUID.class).eq(UUID.fromString(bad.getCharacterId()))))
          .isZero();
      var facts =
          items.facts(
              ReadItemFactsRequest.newBuilder()
                  .setTurn(CommandTurn.newBuilder().setOwner(owner).setTickId(tick.get()))
                  .addMoves(move(bad, KIND_GET, find(ground(), lamp), 1).getMove())
                  .addMoves(move(ash, KIND_GET, find(ground(), lamp), 1).getMove())
                  .build());
      assertThat(facts.getFacts(0).getUnreadable()).isTrue();
      assertThat(facts.getFacts(1).getUnreadable()).isFalse();
      assertThatThrownBy(() -> carried(bad))
          .isInstanceOf(StatusRuntimeException.class)
          .hasMessageContaining("FAILED_PRECONDITION");
      assertThat(carried(ash)).isNotEmpty();
    }
  }

  @Test
  void tooManyThingsOnOnePlayerRefuseOnlyThem() {
    assertThat(
            dsl.execute(
                """
                INSERT INTO entity_item(tenant_id,item_id,kind_id,kind_version_id,stacks,quantity,version,namespace_id,character_id)
                SELECT ?,uuidv7(),?,?,false,1,1,?,? FROM generate_series(1,201)
                """,
                tenant,
                UUID.fromString(lamp.getKindId()),
                version,
                namespace,
                UUID.fromString(bryn.getCharacterId())))
        .isEqualTo(201);
    var facts =
        items.facts(
            ReadItemFactsRequest.newBuilder()
                .setTurn(CommandTurn.newBuilder().setOwner(owner).setTickId(tick.get()))
                .addMoves(move(bryn, KIND_GET, find(ground(), lamp), 1).getMove())
                .addMoves(move(ash, KIND_GET, find(ground(), lamp), 1).getMove())
                .build());
    assertThat(facts.getFacts(0).getUnreadable()).isTrue();
    assertThat(facts.getFacts(0).getItemsList()).isEmpty();
    assertThat(facts.getFacts(1).getItemsCount()).isPositive();
    var answers = apply(create(bryn, coins, 1), create(ash, coins, 1));
    assertThat(answers.getFirst().getRefusedReason()).isEqualTo("ITEMS_UNREADABLE");
    assertThat(answers.getLast().hasApplied()).isTrue();
  }

  @Test
  void launchesAtTheSameMomentCannotDisagreeAboutStacking() throws Exception {
    var kind = kind("a red bead", "red beads", "bead").build();
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    try (var pool = Executors.newSingleThreadExecutor()) {
      var waiting =
          new TransactionTemplate(transactions)
              .execute(status -> {
                setup.install(
                    tenant,
                    UUID.randomUUID(),
                    first,
                    List.of(kind.toBuilder().setGameVersionId(first.toString()).build()),
                    List.of());
                var other =
                    pool.submit(() ->
                        setup.install(
                            tenant,
                            UUID.randomUUID(),
                            second,
                            List.of(
                                kind.toBuilder()
                                    .setGameVersionId(second.toString())
                                    .setStacks(true)
                                    .build()),
                            List.of()));
                assertThatThrownBy(() -> other.get(300, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
                return other;
              });
      assertThatThrownBy(() -> waiting.get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalArgumentException.class);
    }
    assertThat(
            dsl.fetchSingle(
                    "SELECT count(DISTINCT stacks) FROM entity_item_kind WHERE kind_id=?",
                    UUID.fromString(kind.getKindId()))
                .get(0, Integer.class))
        .isOne();
  }

  @Test
  void aKindCannotStartOrStopHoldingThings() {
    var next = UUID.randomUUID();
    for (var changed :
        List.of(bag.toBuilder().setHolds(0).build(), lamp.toBuilder().setHolds(3).build())) {
      var kind = changed.toBuilder().setGameVersionId(next.toString()).build();
      assertThatThrownBy(
              () -> setup.install(tenant, UUID.randomUUID(), next, List.of(kind), List.of()))
          .isInstanceOf(IllegalArgumentException.class);
    }
    var roomier = bag.toBuilder().setGameVersionId(next.toString()).setHolds(9).build();
    setup.install(tenant, UUID.randomUUID(), next, List.of(roomier), List.of());
  }
}
