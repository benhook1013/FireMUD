package net.firedevops.firemud.entitymanagement;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.firedevops.firemud.common.security.GameplaySessionAttestationClaims;
import net.firedevops.firemud.common.security.GameplaySessionAttestationService;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.entitymanagement.entity.Character;
import net.firedevops.firemud.entitymanagement.entity.Item;
import net.firedevops.firemud.entitymanagement.entity.ItemStackCompatibilityMode;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.repository.ContainerInstanceRepository;
import net.firedevops.firemud.entitymanagement.repository.ItemInstanceRepository;
import net.firedevops.firemud.entitymanagement.repository.ItemRepository;
import net.firedevops.firemud.entitymanagement.repository.ItemStackRepository;
import net.firedevops.firemud.entitymanagement.service.ContainerService;
import net.firedevops.firemud.entitymanagement.service.InventoryService;
import net.firedevops.firemud.entitymanagement.service.impl.EntityManagementGrpcService;
import net.firedevops.firemud.entitymanagement.v1.ApplyActorConditionRequest;
import net.firedevops.firemud.entitymanagement.v1.ApplyActorConditionResponse;
import net.firedevops.firemud.entitymanagement.v1.DropItemToRoomRequest;
import net.firedevops.firemud.entitymanagement.v1.DropItemToRoomResponse;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.data.domain.Pageable;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SuppressWarnings("resource")
@SpringBootTest(
    webEnvironment = WebEnvironment.NONE,
    classes = EntityManagementServiceApplication.class,
    properties = "spring.grpc.server.port=0")
class ContainerInstanceLocationIntegrationTest {
  private Long tenantId;
  private static final String GAME_INSTANCE_ID = "GI-1";
  private static final String ROOM_INSTANCE_ID = "R-1";
  private static final PlayableStateScope PLAYABLE_STATE_SCOPE =
      PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @DynamicPropertySource
  static void configure(DynamicPropertyRegistry registry) {
    PostgresBackedServiceTestSupport.registerPostgresService(
        registry, postgres, "entity_management_service");
    PostgresBackedServiceTestSupport.registerRedisService(registry, redis);
  }

  @Autowired private EntityManagementGrpcService grpc;
  @MockitoBean private GameplaySessionAttestationService attestations;
  @Autowired private InventoryService inventoryService;
  @Autowired private ContainerService containerService;
  @Autowired private CharacterRepository characterRepository;
  @Autowired private ItemRepository itemRepository;
  @Autowired private ItemInstanceRepository itemInstanceRepository;
  @Autowired private ItemStackRepository itemStackRepository;
  @Autowired private ContainerInstanceRepository containerInstanceRepository;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private PlatformTransactionManager transactionManager;

  @MockitoBean private GrpcServerLifecycle grpcServerLifecycle;

  @BeforeEach
  void allocateIsolatedFixtureTenant() {
    tenantId = java.util.concurrent.ThreadLocalRandom.current().nextLong(1L, Long.MAX_VALUE);
  }

  @Test
  void nonEmptyContainerSurvivesDropAndPickupBetweenHolders() {
    Character alice = characterRepository.save(character("Alice"));
    Character bob = characterRepository.save(character("Bob"));
    Item backpack = itemRepository.save(containerItem("Backpack"));
    Item torch = itemRepository.save(ordinaryItem("Torch"));

    inventoryService.addItem(
        tenantId, alice.getId(), GAME_INSTANCE_ID, PLAYABLE_STATE_SCOPE, backpack.getId(), 1);
    inventoryService.addItem(
        tenantId, alice.getId(), GAME_INSTANCE_ID, PLAYABLE_STATE_SCOPE, torch.getId(), 1);

    var inventory =
        inventoryService.listInventory(
            tenantId, alice.getId(), GAME_INSTANCE_ID, PLAYABLE_STATE_SCOPE, Pageable.unpaged());
    var backpackEntry =
        inventory.getContent().stream()
            .filter(entry -> entry.itemId().equals(backpack.getId()))
            .findFirst()
            .orElseThrow();
    var torchEntry =
        inventory.getContent().stream()
            .filter(entry -> entry.itemId().equals(torch.getId()))
            .findFirst()
            .orElseThrow();

    containerService.putItemIntoContainer(
        tenantId,
        alice.getId(),
        backpackEntry.containerInstanceId(),
        GAME_INSTANCE_ID,
        PLAYABLE_STATE_SCOPE,
        null,
        torch.getId(),
        torchEntry.itemInstanceId(),
        null,
        1,
        null,
        null);

    inventoryService.dropItemToRoom(
        tenantId,
        alice.getId(),
        GAME_INSTANCE_ID,
        PLAYABLE_STATE_SCOPE,
        ROOM_INSTANCE_ID,
        backpack.getId(),
        backpackEntry.itemInstanceId(),
        Long.toString(backpackEntry.containerInstanceId()),
        null,
        1,
        null,
        null);

    var roomGround =
        inventoryService.listRoomGroundItems(
            tenantId, GAME_INSTANCE_ID, ROOM_INSTANCE_ID, Pageable.unpaged());
    var droppedBackpack =
        roomGround.getContent().stream()
            .filter(entry -> entry.itemId().equals(backpack.getId()))
            .findFirst()
            .orElseThrow();

    assertThat(droppedBackpack.containerInstanceId())
        .isEqualTo(backpackEntry.containerInstanceId());

    var roomContents =
        containerService.listContainerContents(
            tenantId,
            alice.getId(),
            backpackEntry.containerInstanceId(),
            GAME_INSTANCE_ID,
            PLAYABLE_STATE_SCOPE,
            ROOM_INSTANCE_ID,
            Pageable.unpaged());
    assertThat(roomContents.getContent())
        .singleElement()
        .satisfies(item -> assertThat(item.itemName()).isEqualTo("Torch"));

    inventoryService.pickupItemFromRoom(
        tenantId,
        bob.getId(),
        GAME_INSTANCE_ID,
        PLAYABLE_STATE_SCOPE,
        ROOM_INSTANCE_ID,
        backpack.getId(),
        droppedBackpack.itemInstanceId(),
        Long.toString(backpackEntry.containerInstanceId()),
        null,
        1,
        null,
        null);

    var bobContents =
        containerService.listContainerContents(
            tenantId,
            bob.getId(),
            backpackEntry.containerInstanceId(),
            GAME_INSTANCE_ID,
            PLAYABLE_STATE_SCOPE,
            null,
            Pageable.unpaged());
    assertThat(bobContents.getContent())
        .singleElement()
        .satisfies(item -> assertThat(item.itemName()).isEqualTo("Torch"));
  }

  @Test
  void identicalContainersKeepDistinctContentsByContainerInstance() {
    Character alice = characterRepository.save(character("Alice"));
    Item backpack = itemRepository.save(containerItem("Backpack"));
    Item torch = itemRepository.save(ordinaryItem("Torch"));
    Item ration = itemRepository.save(ordinaryItem("Ration"));

    inventoryService.addItem(
        tenantId, alice.getId(), GAME_INSTANCE_ID, PLAYABLE_STATE_SCOPE, backpack.getId(), 2);
    inventoryService.addItem(
        tenantId, alice.getId(), GAME_INSTANCE_ID, PLAYABLE_STATE_SCOPE, torch.getId(), 1);
    inventoryService.addItem(
        tenantId, alice.getId(), GAME_INSTANCE_ID, PLAYABLE_STATE_SCOPE, ration.getId(), 1);

    var inventory =
        inventoryService.listInventory(
            tenantId, alice.getId(), GAME_INSTANCE_ID, PLAYABLE_STATE_SCOPE, Pageable.unpaged());
    var backpacks =
        inventory.getContent().stream()
            .filter(entry -> entry.itemId().equals(backpack.getId()))
            .toList();
    var torchEntry =
        inventory.getContent().stream()
            .filter(entry -> entry.itemId().equals(torch.getId()))
            .findFirst()
            .orElseThrow();
    var rationEntry =
        inventory.getContent().stream()
            .filter(entry -> entry.itemId().equals(ration.getId()))
            .findFirst()
            .orElseThrow();

    assertThat(backpacks).hasSize(2);
    assertThat(backpacks.get(0).containerInstanceId())
        .isNotEqualTo(backpacks.get(1).containerInstanceId());

    containerService.putItemIntoContainer(
        tenantId,
        alice.getId(),
        backpacks.get(0).containerInstanceId(),
        GAME_INSTANCE_ID,
        PLAYABLE_STATE_SCOPE,
        null,
        torch.getId(),
        torchEntry.itemInstanceId(),
        null,
        1,
        null,
        null);
    containerService.putItemIntoContainer(
        tenantId,
        alice.getId(),
        backpacks.get(1).containerInstanceId(),
        GAME_INSTANCE_ID,
        PLAYABLE_STATE_SCOPE,
        null,
        ration.getId(),
        rationEntry.itemInstanceId(),
        null,
        1,
        null,
        null);

    var firstContents =
        containerService.listContainerContents(
            tenantId,
            alice.getId(),
            backpacks.get(0).containerInstanceId(),
            GAME_INSTANCE_ID,
            PLAYABLE_STATE_SCOPE,
            null,
            Pageable.unpaged());
    var secondContents =
        containerService.listContainerContents(
            tenantId,
            alice.getId(),
            backpacks.get(1).containerInstanceId(),
            GAME_INSTANCE_ID,
            PLAYABLE_STATE_SCOPE,
            null,
            Pageable.unpaged());

    assertThat(firstContents.getContent())
        .singleElement()
        .satisfies(item -> assertThat(item.itemName()).isEqualTo("Torch"));
    assertThat(secondContents.getContent())
        .singleElement()
        .satisfies(item -> assertThat(item.itemName()).isEqualTo("Ration"));
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void concurrentEffectReplaysOnlyTheSameDrop(int quantity) throws Exception {
    DropItemToRoomRequest request = stackDrop();
    var retry = request.toBuilder().setQuantity(quantity).build();
    record Deliveries(DropItemToRoomResponse first, Future<DropItemToRoomResponse> duplicate) {}
    ExecutorService executor = Executors.newSingleThreadExecutor();
    var duplicateDelivery = new AtomicReference<Future<DropItemToRoomResponse>>();
    try {
      var deliveries =
          new TransactionTemplate(transactionManager)
              .execute(status -> {
                var first = drop(request);
                assertThat(first.hasRoomGroundItem()).as(first.toString()).isTrue();
                var duplicate = executor.submit(() -> drop(retry));
                duplicateDelivery.set(duplicate);
                // Keep the successful transaction uncommitted until PostgreSQL sees the contender.
                awaitBlockedEffect();
                return new Deliveries(first, duplicate);
              });
      var result = deliveries.duplicate().get(10, TimeUnit.SECONDS);
      if (quantity == request.getQuantity()) {
        assertThat(result).isEqualTo(deliveries.first());
      } else {
        assertThat(result.getError().getCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(result.hasRoomGroundItem()).isFalse();
      }
    } finally {
      var duplicate = duplicateDelivery.get();
      if (duplicate != null && !duplicate.isDone()) {
        duplicate.cancel(true);
      }
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
    assertSingleDrop();
  }

  private void awaitBlockedEffect() {
    long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    while (System.nanoTime() < deadline) {
      if (Boolean.TRUE.equals(
          jdbcTemplate.queryForObject(
              "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted"
                  + " AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))",
              Boolean.class))) {
        return;
      }
      java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
    }
    throw new AssertionError("Duplicate did not wait for the uncommitted effect");
  }

  @Test
  void committedEffectReturnsOriginalDropOnRetry() {
    var request = stackDrop();
    var first = drop(request);
    assertThat(first.hasRoomGroundItem()).as(first.toString()).isTrue();
    assertThat(drop(request)).isEqualTo(first);
    var resumed = drop(request.toBuilder().setSessionAttestation("resumed").build());
    assertThat(resumed.getError().getCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(resumed.hasRoomGroundItem()).isFalse();
    assertThat(drop(request.toBuilder().setSessionAttestation("renewed").build())).isEqualTo(first);
    assertSingleDrop();
  }

  @Test
  void conditionReplayReturnsOriginalResultOnlyForTheOriginalExpiry() {
    var request = conditionRequest();
    var first = apply(request);
    assertThat(first.hasActiveCondition()).as(first.toString()).isTrue();
    assertThat(first.getActiveCondition().getExpiresAt()).isEqualTo(request.getExpiresAt());
    var changed = apply(request.toBuilder().setExpiresAt("2099-04-24T00:00:06Z").build());
    assertThat(changed.getError().getCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(changed.hasActiveCondition()).isFalse();
    // Simulate the expiry job deleting the live condition before the acknowledgement is retried.
    assertThat(
            jdbcTemplate.update(
                "DELETE FROM actor_active_conditions WHERE tenant_id = ?", tenantId))
        .isOne();
    assertThat(apply(request.toBuilder().setSessionAttestation("renewed").build()))
        .isEqualTo(first);
  }

  @Test
  void expiredFirstApplicationCannotReportSuccessOrConsumeTheEffect() {
    var request = conditionRequest().toBuilder().setExpiresAt("2000-01-01T00:00:00Z").build();
    var response = apply(request);
    assertThat(response.getError().getCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(response.hasActiveCondition()).isFalse();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM actor_active_conditions WHERE tenant_id = ?",
                Long.class,
                tenantId))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_mutation_effects WHERE tenant_id = ?",
                Long.class,
                tenantId))
        .isZero();
  }

  private ApplyActorConditionRequest conditionRequest() {
    var actor = attestedActor();
    return ApplyActorConditionRequest.newBuilder()
        .setTenantId(tenantId.toString())
        .setCharacterId(actor.getId().toString())
        .setGameInstanceId(GAME_INSTANCE_ID)
        .setPlayableStateScope(PLAYABLE_STATE_SCOPE)
        .setSessionAttestation("attestation")
        .setConditionKey("blocking")
        .setStackCount(1)
        .setSourceType("ACTION_STATE")
        .setSourceId(UUID.randomUUID().toString())
        .setExpiresAt("2099-04-24T00:00:05Z")
        .setEffectPayloadJson("{\"modifiers\":[]}")
        .build();
  }

  @Test
  void rolledBackEffectLeavesNoClaimAndCanBeRetried() {
    var request = stackDrop();
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(status -> {
          assertThat(drop(request).hasRoomGroundItem()).isTrue();
          assertSingleDrop();
          status.setRollbackOnly();
        });
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_mutation_effects WHERE tenant_id = ?",
                Long.class,
                tenantId))
        .isZero();
    assertThat(drop(request).hasRoomGroundItem()).isTrue();
    assertSingleDrop();
  }

  @Test
  void reusedEffectWithChangedQuantityIsRejected() {
    var request = stackDrop();
    var first = drop(request);
    assertThat(first.hasRoomGroundItem()).as(first.toString()).isTrue();
    var conflict = drop(request.toBuilder().setQuantity(2).build());
    assertThat(conflict.getError().getCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(conflict.hasRoomGroundItem()).isFalse();
    var otherTarget = drop(request.toBuilder().setItemId("999999").build());
    assertThat(otherTarget.getError().getCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(otherTarget.getError().getMessage()).contains("different mutation");
    assertThat(drop(request)).isEqualTo(first);
    assertSingleDrop();
  }

  private Character attestedActor() {
    Character actor = characterRepository.save(character("Alice"));
    Mockito.when(attestations.requireValid(Mockito.anyString()))
        .thenAnswer(call ->
            new GameplaySessionAttestationClaims(
                "GAMEPLAY_SESSION",
                tenantId.toString(),
                "resumed".equals(call.getArgument(0)) ? "43" : "42",
                actor.getAccountId().toString(),
                actor.getId().toString(),
                GAME_INSTANCE_ID,
                ROOM_INSTANCE_ID,
                "demo",
                "production",
                "17",
                "SHARED"));
    return actor;
  }

  private DropItemToRoomRequest stackDrop() {
    Character actor = attestedActor();
    Item item = ordinaryItem("Torches");
    item.setStackable(true);
    Long itemId = itemRepository.save(item).getId();
    inventoryService.addItem(
        tenantId, actor.getId(), GAME_INSTANCE_ID, PLAYABLE_STATE_SCOPE, itemId, 3);
    return DropItemToRoomRequest.newBuilder()
        .setTenantId(tenantId.toString())
        .setCharacterId(actor.getId().toString())
        .setGameInstanceId(GAME_INSTANCE_ID)
        .setPlayableStateScope(PLAYABLE_STATE_SCOPE)
        .setRoomInstanceId(ROOM_INSTANCE_ID)
        .setItemId(itemId.toString())
        .setQuantity(1)
        .setEffectId(UUID.randomUUID().toString())
        .setSessionAttestation("attestation")
        .build();
  }

  private ApplyActorConditionResponse apply(ApplyActorConditionRequest request) {
    return invoke(observer -> grpc.applyActorCondition(request, observer));
  }

  private DropItemToRoomResponse drop(DropItemToRoomRequest request) {
    return invoke(observer -> grpc.dropItemToRoom(request, observer));
  }

  private <T> T invoke(Consumer<StreamObserver<T>> rpc) {
    SessionContext.setContext(
        "test-account", List.of(), Map.of(), true, "game-session-service", "test-instance");
    try {
      var result = new AtomicReference<T>();
      rpc.accept(
          new StreamObserver<>() {
            @Override
            public void onNext(T response) {
              result.set(response);
            }

            @Override
            public void onError(Throwable t) {
              throw new AssertionError(t);
            }

            @Override
            public void onCompleted() {}
          });
      return Objects.requireNonNull(result.get());
    } finally {
      SessionContext.clear();
    }
  }

  private void assertSingleDrop() {
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM item_transfer_audits WHERE tenant_id = ? AND verb = 'DROP'",
                Long.class,
                tenantId))
        .isEqualTo(1L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT sum(quantity) FROM item_stacks WHERE tenant_id = ? AND room_instance_id = ?",
                Long.class,
                tenantId,
                ROOM_INSTANCE_ID))
        .isEqualTo(1L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT sum(quantity) FROM item_stacks WHERE tenant_id = ? AND character_id IS NOT NULL",
                Long.class,
                tenantId))
        .isEqualTo(2L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_mutation_effects WHERE tenant_id = ? AND status = 'APPLIED'",
                Long.class,
                tenantId))
        .isEqualTo(1L);
  }

  @Test
  void concurrentPlayersCannotBothPickupLastStackUnit() throws Exception {
    assertOnlyOnePlayerCanPickupLastGroundItem(true);
  }

  @Test
  void concurrentPlayersCannotBothPickupSameGroundItemInstance() throws Exception {
    assertOnlyOnePlayerCanPickupLastGroundItem(false);
  }

  private void assertOnlyOnePlayerCanPickupLastGroundItem(boolean stackable) throws Exception {
    Character alice = characterRepository.save(character("Alice"));
    Character bob = characterRepository.save(character("Bob"));
    Item item = ordinaryItem(stackable ? "Last stack unit" : "Last item instance");
    item.setStackable(stackable);
    Item savedItem = itemRepository.save(item);

    inventoryService.addItem(
        tenantId, alice.getId(), GAME_INSTANCE_ID, PLAYABLE_STATE_SCOPE, savedItem.getId(), 1);
    var aliceInventory =
        inventoryService.listInventory(
            tenantId, alice.getId(), GAME_INSTANCE_ID, PLAYABLE_STATE_SCOPE, Pageable.unpaged());
    var ownedItem =
        aliceInventory.getContent().stream()
            .filter(entry -> entry.itemId().equals(savedItem.getId()))
            .findFirst()
            .orElseThrow();
    inventoryService.dropItemToRoom(
        tenantId,
        alice.getId(),
        GAME_INSTANCE_ID,
        PLAYABLE_STATE_SCOPE,
        ROOM_INSTANCE_ID,
        savedItem.getId(),
        stackable ? null : ownedItem.itemInstanceId(),
        null,
        null,
        1,
        null,
        null);

    String sourceTable = stackable ? "item_stacks" : "item_instances";
    CountDownLatch sourceLocked = new CountDownLatch(1);
    CountDownLatch releaseSourceLock = new CountDownLatch(1);
    CountDownLatch participantsStarted = new CountDownLatch(2);
    var aliceBackend = new AtomicInteger();
    var bobBackend = new AtomicInteger();
    ExecutorService executor = Executors.newFixedThreadPool(3);
    try {
      Future<?> lockHolder =
          executor.submit(() ->
              new TransactionTemplate(transactionManager)
                  .executeWithoutResult(status -> {
                    jdbcTemplate.queryForObject(
                        "SELECT id FROM "
                            + sourceTable
                            + " WHERE tenant_id = ? AND game_instance_id = ?"
                            + " AND room_instance_id = ? AND item_id = ?"
                            + " AND character_id IS NULL AND equipment_slot IS NULL"
                            + (stackable ? " AND container_instance_id IS NULL" : "")
                            + " FOR UPDATE",
                        Long.class,
                        tenantId,
                        GAME_INSTANCE_ID,
                        ROOM_INSTANCE_ID,
                        savedItem.getId());
                    sourceLocked.countDown();
                    awaitLatch(releaseSourceLock, "release source row lock");
                  }));
      assertThat(sourceLocked.await(10, TimeUnit.SECONDS)).isTrue();

      Future<Boolean> alicePickup =
          executor.submit(() -> tryPickup(alice, savedItem, aliceBackend, participantsStarted));
      Future<Boolean> bobPickup =
          executor.submit(() -> tryPickup(bob, savedItem, bobBackend, participantsStarted));
      assertThat(participantsStarted.await(5, TimeUnit.SECONDS)).isTrue();
      awaitTwoPickupRowLockWaiters(aliceBackend.get(), bobBackend.get(), alicePickup, bobPickup);
      releaseSourceLock.countDown();
      lockHolder.get(10, TimeUnit.SECONDS);

      List<Boolean> outcomes =
          List.of(alicePickup.get(10, TimeUnit.SECONDS), bobPickup.get(10, TimeUnit.SECONDS));
      assertThat(outcomes).containsExactlyInAnyOrder(true, false);

      Long remainingGroundItems =
          jdbcTemplate.queryForObject(
              "SELECT count(*) FROM "
                  + sourceTable
                  + " WHERE tenant_id = ? AND game_instance_id = ? AND room_instance_id = ?"
                  + " AND item_id = ? AND character_id IS NULL",
              Long.class,
              tenantId,
              GAME_INSTANCE_ID,
              ROOM_INSTANCE_ID,
              savedItem.getId());
      assertThat(remainingGroundItems).isZero();

      String totalQuery =
          stackable
              ? "SELECT coalesce(sum(quantity), 0) FROM item_stacks WHERE tenant_id = ?"
                  + " AND item_id = ? AND character_id IN (?, ?)"
              : "SELECT count(*) FROM item_instances WHERE tenant_id = ? AND item_id = ?"
                  + " AND character_id IN (?, ?)";
      Long playerOwnedCount =
          jdbcTemplate.queryForObject(
              totalQuery, Long.class, tenantId, savedItem.getId(), alice.getId(), bob.getId());
      assertThat(playerOwnedCount).isEqualTo(1L);
    } finally {
      releaseSourceLock.countDown();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private boolean tryPickup(
      Character character, Item item, AtomicInteger backend, CountDownLatch started) {
    try {
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(status -> {
            backend.set(
                Objects.requireNonNull(
                    jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class),
                    "PostgreSQL must report the pickup connection backend PID"));
            started.countDown();
            inventoryService.pickupItemFromRoom(
                tenantId,
                character.getId(),
                GAME_INSTANCE_ID,
                PLAYABLE_STATE_SCOPE,
                ROOM_INSTANCE_ID,
                item.getId(),
                null,
                null,
                null,
                1,
                UUID.randomUUID().toString(),
                null);
          });
      return true;
    } catch (IllegalArgumentException expectedLostClaim) {
      return false;
    }
  }

  private void awaitTwoPickupRowLockWaiters(
      int firstBackend, int secondBackend, Future<Boolean> first, Future<Boolean> second)
      throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    while (System.nanoTime() < deadline) {
      for (var completed : List.of(first, second)) {
        if (completed.isDone()) {
          throw new AssertionError(
              "Pickup completed while its ground source was locked: " + completed.get());
        }
      }
      Boolean blocked =
          jdbcTemplate.queryForObject(
              "SELECT cardinality(pg_blocking_pids(?)) > 0 AND cardinality(pg_blocking_pids(?)) > 0",
              Boolean.class,
              firstBackend,
              secondBackend);
      if (Boolean.TRUE.equals(blocked)) {
        return;
      }
      Thread.sleep(10);
    }
    throw new AssertionError("Both pickup transactions did not wait on the locked ground source");
  }

  private static void awaitLatch(CountDownLatch latch, String description) {
    try {
      if (!latch.await(20, TimeUnit.SECONDS)) {
        throw new AssertionError("Timed out waiting to " + description);
      }
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while waiting to " + description, ex);
    }
  }

  private Character character(String name) {
    Character character = new Character();
    character.setTenantId(tenantId);
    character.setAccountId((long) name.length() + 1L);
    character.setPlayableStateKey("shared-live");
    character.setName(name);
    character.setBodyLayoutKey("DEFAULT");
    character.setLevel(1);
    character.setExperience(0);
    character.setStrength(10);
    character.setAgility(10);
    character.setIntelligence(10);
    character.setStamina(10);
    character.setHealth(100);
    character.setMana(50);
    return character;
  }

  private Item containerItem(String name) {
    Item item = ordinaryItem(name);
    item.setContainer(true);
    return item;
  }

  private Item ordinaryItem(String name) {
    Item item = new Item();
    item.setTenantId(tenantId);
    item.setVersionId(1L);
    item.setName(name);
    item.setDescription(name + " desc");
    item.setContainer(false);
    item.setStackable(false);
    item.setStackCompatibilityMode(ItemStackCompatibilityMode.DEFINITION_ONLY);
    return item;
  }
}
