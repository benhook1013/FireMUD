package net.firedevops.firemud.entitymanagement;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.data.domain.Pageable;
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

@Testcontainers(disabledWithoutDocker = true)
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
          executor.submit(
              () ->
                  new TransactionTemplate(transactionManager)
                      .executeWithoutResult(
                          status -> {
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
          .executeWithoutResult(
              status -> {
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
      if (!latch.await(10, TimeUnit.SECONDS)) {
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
