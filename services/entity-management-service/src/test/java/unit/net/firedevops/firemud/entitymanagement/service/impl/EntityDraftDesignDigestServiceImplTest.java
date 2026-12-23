package net.firedevops.firemud.entitymanagement.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Set;
import net.firedevops.firemud.entitymanagement.entity.BodyLayoutSlotDefinition;
import net.firedevops.firemud.entitymanagement.entity.CraftingIngredient;
import net.firedevops.firemud.entitymanagement.entity.CraftingRecipe;
import net.firedevops.firemud.entitymanagement.entity.EquipmentSlotDefinition;
import net.firedevops.firemud.entitymanagement.entity.Item;
import net.firedevops.firemud.entitymanagement.entity.Npc;
import net.firedevops.firemud.entitymanagement.repository.BodyLayoutSlotDefinitionRepository;
import net.firedevops.firemud.entitymanagement.repository.CraftingRecipeRepository;
import net.firedevops.firemud.entitymanagement.repository.EquipmentSlotDefinitionRepository;
import net.firedevops.firemud.entitymanagement.repository.ItemRepository;
import net.firedevops.firemud.entitymanagement.repository.NpcRepository;
import net.firedevops.firemud.entitymanagement.service.EntityDraftDesignDigestService.EntityDraftDesignDigest;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;

class EntityDraftDesignDigestServiceImplTest {
  @Test
  void rejectsZeroTenantIdBeforeRepositoryReads() {
    ItemRepository itemRepository = Mockito.mock(ItemRepository.class);
    NpcRepository npcRepository = Mockito.mock(NpcRepository.class);
    CraftingRecipeRepository craftingRecipeRepository =
        Mockito.mock(CraftingRecipeRepository.class);
    EquipmentSlotDefinitionRepository equipmentSlotDefinitionRepository =
        Mockito.mock(EquipmentSlotDefinitionRepository.class);
    BodyLayoutSlotDefinitionRepository bodyLayoutSlotDefinitionRepository =
        Mockito.mock(BodyLayoutSlotDefinitionRepository.class);
    EntityDraftDesignDigestServiceImpl service =
        new EntityDraftDesignDigestServiceImpl(
            itemRepository,
            npcRepository,
            craftingRecipeRepository,
            equipmentSlotDefinitionRepository,
            bodyLayoutSlotDefinitionRepository,
            new ObjectMapper());

    assertThrows(IllegalArgumentException.class, () -> service.getDraftDesignDigest("0", "7"));

    Mockito.verifyNoInteractions(
        itemRepository,
        npcRepository,
        craftingRecipeRepository,
        equipmentSlotDefinitionRepository,
        bodyLayoutSlotDefinitionRepository);
  }

  @Test
  void rejectsZeroVersionIdBeforeRepositoryReads() {
    ItemRepository itemRepository = Mockito.mock(ItemRepository.class);
    NpcRepository npcRepository = Mockito.mock(NpcRepository.class);
    CraftingRecipeRepository craftingRecipeRepository =
        Mockito.mock(CraftingRecipeRepository.class);
    EquipmentSlotDefinitionRepository equipmentSlotDefinitionRepository =
        Mockito.mock(EquipmentSlotDefinitionRepository.class);
    BodyLayoutSlotDefinitionRepository bodyLayoutSlotDefinitionRepository =
        Mockito.mock(BodyLayoutSlotDefinitionRepository.class);
    EntityDraftDesignDigestServiceImpl service =
        new EntityDraftDesignDigestServiceImpl(
            itemRepository,
            npcRepository,
            craftingRecipeRepository,
            equipmentSlotDefinitionRepository,
            bodyLayoutSlotDefinitionRepository,
            new ObjectMapper());

    assertThrows(IllegalArgumentException.class, () -> service.getDraftDesignDigest("1", "0"));

    Mockito.verifyNoInteractions(
        itemRepository,
        npcRepository,
        craftingRecipeRepository,
        equipmentSlotDefinitionRepository,
        bodyLayoutSlotDefinitionRepository);
  }

  @Test
  void computesDigestFromVersionScopedTemplateRows() {
    ItemRepository itemRepository = Mockito.mock(ItemRepository.class);
    NpcRepository npcRepository = Mockito.mock(NpcRepository.class);
    CraftingRecipeRepository craftingRecipeRepository =
        Mockito.mock(CraftingRecipeRepository.class);
    Mockito.when(itemRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    Mockito.when(npcRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    Mockito.when(craftingRecipeRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    EntityDraftDesignDigestServiceImpl service =
        service(itemRepository, npcRepository, craftingRecipeRepository);

    var digest = service.getDraftDesignDigest("1", "7");

    assertEquals("1", digest.tenantId());
    assertEquals("7", digest.scopeValue());
    assertEquals("version:7", digest.appliedCommitId());
    Mockito.verify(itemRepository).findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L);
    Mockito.verify(itemRepository, Mockito.never()).findByTenantIdOrderByIdAsc(Mockito.anyLong());
  }

  @Test
  void normalizesMissingAndBlankEquipmentSlotGroupKeysToTheSameDigest() {
    var missingDigest = digestForEquipmentSlotGroupKey(null);
    var blankDigest = digestForEquipmentSlotGroupKey(" \t ");

    assertEquals(2, missingDigest.digestSchemaVersion());
    assertEquals(missingDigest.contentDigest(), blankDigest.contentDigest());
  }

  @Test
  void equipmentSlotGroupConstraintChangesTheDigest() {
    var wingsDigest = digestForEquipmentSlotGroupKey(" wings ");
    var normalizedWingsDigest = digestForEquipmentSlotGroupKey("WINGS");
    var torsoDigest = digestForEquipmentSlotGroupKey("TORSO");

    assertEquals(2, wingsDigest.digestSchemaVersion());
    assertEquals(wingsDigest.contentDigest(), normalizedWingsDigest.contentDigest());
    assertNotEquals(wingsDigest.contentDigest(), torsoDigest.contentDigest());
  }

  @Test
  void canonicalizesEquivalentEquipmentSlotValues() {
    var spacedDigest = digestForEquipmentSlot(" head ");
    var normalizedDigest = digestForEquipmentSlot("HEAD");

    assertEquals(spacedDigest.contentDigest(), normalizedDigest.contentDigest());
  }

  @Test
  void distinctEquipmentSlotValuesChangeTheDigest() {
    var headDigest = digestForEquipmentSlot("HEAD");
    var torsoDigest = digestForEquipmentSlot("TORSO");

    assertNotEquals(headDigest.contentDigest(), torsoDigest.contentDigest());
  }

  @Test
  void equipmentSlotDefinitionSemanticsChangeTheDigest() {
    var head = slotDefinition("HEAD", "Head", "UPPER");
    var differentDisplayName = slotDefinition("HEAD", "Crown", "UPPER");
    var differentGroup = slotDefinition("HEAD", "Head", "LOWER");
    var differentSlot = slotDefinition("TORSO", "Head", "UPPER");

    var original = digestForDefinitions(List.of(head), List.of());

    assertNotEquals(
        original.contentDigest(),
        digestForDefinitions(List.of(differentDisplayName), List.of()).contentDigest());
    assertNotEquals(
        original.contentDigest(),
        digestForDefinitions(List.of(differentGroup), List.of()).contentDigest());
    assertNotEquals(
        original.contentDigest(),
        digestForDefinitions(List.of(differentSlot), List.of()).contentDigest());
  }

  @Test
  void bodyLayoutSlotSemanticsChangeTheDigest() {
    var original = digestForDefinitions(List.of(), List.of(bodyLayoutSlot("HUMANOID", "HEAD")));
    var differentLayout =
        digestForDefinitions(List.of(), List.of(bodyLayoutSlot("QUADRUPED", "HEAD")));
    var differentSlot =
        digestForDefinitions(List.of(), List.of(bodyLayoutSlot("HUMANOID", "TORSO")));

    assertNotEquals(original.contentDigest(), differentLayout.contentDigest());
    assertNotEquals(original.contentDigest(), differentSlot.contentDigest());
  }

  @Test
  void rejectsNoncanonicalEquipmentSlotDefinitionKeys() {
    for (String slotKey : new String[] {null, "", " \t ", " HEAD ", "head"}) {
      assertThrows(
          IllegalStateException.class,
          () -> digestForDefinitions(List.of(slotDefinition(slotKey, "Head", null)), List.of()));
    }
  }

  @Test
  void rejectsNoncanonicalBodyLayoutDefinitionKeys() {
    for (String bodyLayoutKey : new String[] {null, "", " \t ", " HUMANOID ", "humanoid"}) {
      assertThrows(
          IllegalStateException.class,
          () -> digestForDefinitions(List.of(), List.of(bodyLayoutSlot(bodyLayoutKey, "HEAD"))));
    }
  }

  @Test
  void rejectsNoncanonicalBodyLayoutSlotKeys() {
    for (String slotKey : new String[] {null, "", " \t ", " HEAD ", "head"}) {
      assertThrows(
          IllegalStateException.class,
          () -> digestForDefinitions(List.of(), List.of(bodyLayoutSlot("HUMANOID", slotKey))));
    }
  }

  @Test
  void canonicalizesEquivalentGroupKeysAndIgnoresRowOrderAndOptimisticVersion() {
    var firstSlot = slotDefinition("TORSO", "Torso", null);
    firstSlot.setId(11L);
    firstSlot.setVersion(8);
    var secondSlot = slotDefinition("HEAD", "Head", " upper ");
    secondSlot.setId(22L);
    secondSlot.setVersion(2);
    var firstLayoutSlot = bodyLayoutSlot("HUMANOID", "TORSO");
    firstLayoutSlot.setId(31L);
    firstLayoutSlot.setVersion(9);
    var secondLayoutSlot = bodyLayoutSlot("ALPHA", "HEAD");
    secondLayoutSlot.setId(32L);
    secondLayoutSlot.setVersion(3);

    var firstDigest =
        digestForDefinitions(
            List.of(firstSlot, secondSlot), List.of(firstLayoutSlot, secondLayoutSlot));

    var normalizedSlot = slotDefinition("HEAD", "Head", "UPPER");
    normalizedSlot.setId(3L);
    normalizedSlot.setVersion(200);
    var normalizedSecondSlot = slotDefinition("TORSO", "Torso", " ");
    normalizedSecondSlot.setId(100L);
    normalizedSecondSlot.setVersion(800);
    var normalizedFirstLayoutSlot = bodyLayoutSlot("ALPHA", "HEAD");
    normalizedFirstLayoutSlot.setId(5L);
    normalizedFirstLayoutSlot.setVersion(300);
    var normalizedSecondLayoutSlot = bodyLayoutSlot("HUMANOID", "TORSO");
    normalizedSecondLayoutSlot.setId(600L);
    normalizedSecondLayoutSlot.setVersion(900);

    var equivalentDigest =
        digestForDefinitions(
            List.of(normalizedSlot, normalizedSecondSlot),
            List.of(normalizedFirstLayoutSlot, normalizedSecondLayoutSlot));

    assertEquals(firstDigest.contentDigest(), equivalentDigest.contentDigest());
  }

  @Test
  void schemaTwoFixedDigestIncludesEveryAuthoredFamily() {
    ItemRepository itemRepository = Mockito.mock(ItemRepository.class);
    NpcRepository npcRepository = Mockito.mock(NpcRepository.class);
    CraftingRecipeRepository craftingRecipeRepository =
        Mockito.mock(CraftingRecipeRepository.class);
    EquipmentSlotDefinitionRepository equipmentSlotDefinitionRepository =
        Mockito.mock(EquipmentSlotDefinitionRepository.class);
    BodyLayoutSlotDefinitionRepository bodyLayoutSlotDefinitionRepository =
        Mockito.mock(BodyLayoutSlotDefinitionRepository.class);
    Item item = new Item();
    item.setId(11L);
    item.setName("Cap");
    item.setDescription("Leather");
    item.setEquipmentSlot(" head ");
    item.setEquipmentSlotGroupKey("upper");
    Npc npc = new Npc();
    npc.setId(12L);
    npc.setName("Guard");
    npc.setBehavior("watch");
    npc.setRespawnDelaySeconds(30);
    CraftingIngredient ingredient = new CraftingIngredient();
    ingredient.setItem(item);
    ingredient.setQuantity(2);
    CraftingRecipe recipe = new CraftingRecipe();
    recipe.setId(13L);
    recipe.setName("Make cap");
    recipe.setResultItem(item);
    recipe.setResultQuantity(1);
    recipe.setIngredients(Set.of(ingredient));
    Mockito.when(itemRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of(item));
    Mockito.when(npcRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of(npc));
    Mockito.when(craftingRecipeRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of(recipe));
    Mockito.when(
            equipmentSlotDefinitionRepository.findByTenantIdAndVersionIdOrderBySlotKeyAsc(1L, 7L))
        .thenReturn(List.of(slotDefinition("HEAD", "Head", " upper ")));
    Mockito.when(
            bodyLayoutSlotDefinitionRepository
                .findByTenantIdAndVersionIdOrderByBodyLayoutKeyAscSlotKeyAsc(1L, 7L))
        .thenReturn(List.of(bodyLayoutSlot("HUMANOID", "HEAD")));
    var service =
        new EntityDraftDesignDigestServiceImpl(
            itemRepository,
            npcRepository,
            craftingRecipeRepository,
            equipmentSlotDefinitionRepository,
            bodyLayoutSlotDefinitionRepository,
            new ObjectMapper());

    var digest = service.getDraftDesignDigest("1", "7");

    // SHA-256 of the UTF-8 compact JSON with recursively sorted map keys.
    // All five authored families are nonempty, and byte changes need a
    // deliberate schema decision rather than a JVM-local equality check.
    assertEquals(2, digest.digestSchemaVersion());
    assertEquals(
        "c4fb693dd8d7db2789aada7fee392940aa79154e549f9ec79ecbbb3a4a93ae68", digest.contentDigest());
  }

  @Test
  void readsEquipmentVocabularyWithinRequestedTenantAndVersion() {
    ItemRepository itemRepository = Mockito.mock(ItemRepository.class);
    NpcRepository npcRepository = Mockito.mock(NpcRepository.class);
    CraftingRecipeRepository craftingRecipeRepository =
        Mockito.mock(CraftingRecipeRepository.class);
    EquipmentSlotDefinitionRepository equipmentSlotDefinitionRepository =
        Mockito.mock(EquipmentSlotDefinitionRepository.class);
    BodyLayoutSlotDefinitionRepository bodyLayoutSlotDefinitionRepository =
        Mockito.mock(BodyLayoutSlotDefinitionRepository.class);
    for (long tenantId : List.of(1L, 2L)) {
      for (long versionId : List.of(7L, 8L)) {
        Mockito.when(itemRepository.findByTenantIdAndVersionIdOrderByIdAsc(tenantId, versionId))
            .thenReturn(List.of());
        Mockito.when(npcRepository.findByTenantIdAndVersionIdOrderByIdAsc(tenantId, versionId))
            .thenReturn(List.of());
        Mockito.when(
                craftingRecipeRepository.findByTenantIdAndVersionIdOrderByIdAsc(
                    tenantId, versionId))
            .thenReturn(List.of());
        Mockito.when(
                equipmentSlotDefinitionRepository.findByTenantIdAndVersionIdOrderBySlotKeyAsc(
                    tenantId, versionId))
            .thenReturn(List.of(slotDefinition("SLOT-" + tenantId + versionId, "Slot", null)));
        Mockito.when(
                bodyLayoutSlotDefinitionRepository
                    .findByTenantIdAndVersionIdOrderByBodyLayoutKeyAscSlotKeyAsc(
                        tenantId, versionId))
            .thenReturn(List.of(bodyLayoutSlot("LAYOUT-" + tenantId + versionId, "SLOT")));
      }
    }
    EntityDraftDesignDigestServiceImpl service =
        new EntityDraftDesignDigestServiceImpl(
            itemRepository,
            npcRepository,
            craftingRecipeRepository,
            equipmentSlotDefinitionRepository,
            bodyLayoutSlotDefinitionRepository,
            new ObjectMapper());

    var tenantOneVersionSeven = service.getDraftDesignDigest("1", "7");
    var tenantOneVersionEight = service.getDraftDesignDigest("1", "8");
    var tenantTwoVersionSeven = service.getDraftDesignDigest("2", "7");

    assertNotEquals(tenantOneVersionSeven.contentDigest(), tenantOneVersionEight.contentDigest());
    assertNotEquals(tenantOneVersionSeven.contentDigest(), tenantTwoVersionSeven.contentDigest());
    Mockito.verify(equipmentSlotDefinitionRepository)
        .findByTenantIdAndVersionIdOrderBySlotKeyAsc(1L, 7L);
    Mockito.verify(bodyLayoutSlotDefinitionRepository)
        .findByTenantIdAndVersionIdOrderByBodyLayoutKeyAscSlotKeyAsc(1L, 7L);
    Mockito.verify(equipmentSlotDefinitionRepository)
        .findByTenantIdAndVersionIdOrderBySlotKeyAsc(1L, 8L);
    Mockito.verify(bodyLayoutSlotDefinitionRepository)
        .findByTenantIdAndVersionIdOrderByBodyLayoutKeyAscSlotKeyAsc(1L, 8L);
    Mockito.verify(equipmentSlotDefinitionRepository)
        .findByTenantIdAndVersionIdOrderBySlotKeyAsc(2L, 7L);
    Mockito.verify(bodyLayoutSlotDefinitionRepository)
        .findByTenantIdAndVersionIdOrderByBodyLayoutKeyAscSlotKeyAsc(2L, 7L);
  }

  @Test
  void canonicalizesEquivalentEffectPayloadJson() {
    var firstDigest =
        digestForEffectPayload(
            "{\"modifiers\":[{\"operation\":\"ADD\",\"target_key\":\"health\","
                + "\"value\":1,\"metadata\":{\"b\":2,\"a\":1}}]}");
    var equivalentDigest =
        digestForEffectPayload(
            " { \"modifiers\" : [ { \"metadata\" : { \"a\" : 1, \"b\" : 2 },"
                + " \"value\" : 1, \"target_key\" : \"health\", \"operation\" : \"ADD\" } ] } ");

    assertEquals(firstDigest.contentDigest(), equivalentDigest.contentDigest());
  }

  @Test
  void distinctEffectPayloadJsonChangesTheDigest() {
    var addDigest =
        digestForEffectPayload(
            "{\"modifiers\":[{\"operation\":\"ADD\",\"target_key\":\"health\",\"value\":1}]}");
    var subtractDigest =
        digestForEffectPayload(
            "{\"modifiers\":[{\"operation\":\"SUBTRACT\",\"target_key\":\"health\",\"value\":1}]}");

    assertNotEquals(addDigest.contentDigest(), subtractDigest.contentDigest());
  }

  @Test
  void rejectsMalformedNonBlankEffectPayloadJson() {
    assertThrows(IllegalStateException.class, () -> digestForEffectPayload("{\"modifiers\":[}"));
  }

  @Test
  void normalizesMissingAndBlankEffectPayloadJsonToTheSameDigest() {
    var missingDigest = digestForEffectPayload(null);
    var blankDigest = digestForEffectPayload(" \t ");

    assertEquals(missingDigest.contentDigest(), blankDigest.contentDigest());
  }

  @Test
  void readsItemsWithinTheRequestedTenantAndVersion() {
    ItemRepository itemRepository = Mockito.mock(ItemRepository.class);
    NpcRepository npcRepository = Mockito.mock(NpcRepository.class);
    CraftingRecipeRepository craftingRecipeRepository =
        Mockito.mock(CraftingRecipeRepository.class);
    Mockito.when(itemRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of(item(11L, "WINGS")));
    Mockito.when(itemRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 8L))
        .thenReturn(List.of(item(11L, "TORSO")));
    Mockito.when(itemRepository.findByTenantIdAndVersionIdOrderByIdAsc(2L, 7L))
        .thenReturn(List.of(item(11L, null)));
    for (long tenantId : List.of(1L, 2L)) {
      for (long versionId : List.of(7L, 8L)) {
        Mockito.when(npcRepository.findByTenantIdAndVersionIdOrderByIdAsc(tenantId, versionId))
            .thenReturn(List.of());
        Mockito.when(
                craftingRecipeRepository.findByTenantIdAndVersionIdOrderByIdAsc(
                    tenantId, versionId))
            .thenReturn(List.of());
      }
    }
    EntityDraftDesignDigestServiceImpl service =
        service(itemRepository, npcRepository, craftingRecipeRepository);

    var tenantOneVersionSeven = service.getDraftDesignDigest("1", "7");
    var tenantOneVersionEight = service.getDraftDesignDigest("1", "8");
    var tenantTwoVersionSeven = service.getDraftDesignDigest("2", "7");

    assertNotEquals(tenantOneVersionSeven.contentDigest(), tenantOneVersionEight.contentDigest());
    assertNotEquals(tenantOneVersionSeven.contentDigest(), tenantTwoVersionSeven.contentDigest());
    Mockito.verify(itemRepository).findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L);
    Mockito.verify(itemRepository).findByTenantIdAndVersionIdOrderByIdAsc(1L, 8L);
    Mockito.verify(itemRepository).findByTenantIdAndVersionIdOrderByIdAsc(2L, 7L);
    Mockito.verify(itemRepository, Mockito.never()).findByTenantIdOrderByIdAsc(Mockito.anyLong());
  }

  private static EntityDraftDesignDigest digestForEquipmentSlotGroupKey(String groupKey) {
    ItemRepository itemRepository = Mockito.mock(ItemRepository.class);
    NpcRepository npcRepository = Mockito.mock(NpcRepository.class);
    CraftingRecipeRepository craftingRecipeRepository =
        Mockito.mock(CraftingRecipeRepository.class);
    Mockito.when(itemRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of(item(11L, groupKey)));
    Mockito.when(npcRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    Mockito.when(craftingRecipeRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    EntityDraftDesignDigestServiceImpl service =
        service(itemRepository, npcRepository, craftingRecipeRepository);

    return service.getDraftDesignDigest("1", "7");
  }

  private static EntityDraftDesignDigest digestForEffectPayload(String effectPayloadJson) {
    Item item = item(11L, null);
    item.setEffectPayloadJson(effectPayloadJson);
    ItemRepository itemRepository = Mockito.mock(ItemRepository.class);
    NpcRepository npcRepository = Mockito.mock(NpcRepository.class);
    CraftingRecipeRepository craftingRecipeRepository =
        Mockito.mock(CraftingRecipeRepository.class);
    Mockito.when(itemRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of(item));
    Mockito.when(npcRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    Mockito.when(craftingRecipeRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    EntityDraftDesignDigestServiceImpl service =
        service(itemRepository, npcRepository, craftingRecipeRepository);

    return service.getDraftDesignDigest("1", "7");
  }

  private static EntityDraftDesignDigest digestForDefinitions(
      List<EquipmentSlotDefinition> slotDefinitions,
      List<BodyLayoutSlotDefinition> bodyLayoutSlots) {
    ItemRepository itemRepository = Mockito.mock(ItemRepository.class);
    NpcRepository npcRepository = Mockito.mock(NpcRepository.class);
    CraftingRecipeRepository craftingRecipeRepository =
        Mockito.mock(CraftingRecipeRepository.class);
    EquipmentSlotDefinitionRepository equipmentSlotDefinitionRepository =
        Mockito.mock(EquipmentSlotDefinitionRepository.class);
    BodyLayoutSlotDefinitionRepository bodyLayoutSlotDefinitionRepository =
        Mockito.mock(BodyLayoutSlotDefinitionRepository.class);
    Mockito.when(itemRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    Mockito.when(npcRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    Mockito.when(craftingRecipeRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    Mockito.when(
            equipmentSlotDefinitionRepository.findByTenantIdAndVersionIdOrderBySlotKeyAsc(1L, 7L))
        .thenReturn(slotDefinitions);
    Mockito.when(
            bodyLayoutSlotDefinitionRepository
                .findByTenantIdAndVersionIdOrderByBodyLayoutKeyAscSlotKeyAsc(1L, 7L))
        .thenReturn(bodyLayoutSlots);
    EntityDraftDesignDigestServiceImpl service =
        new EntityDraftDesignDigestServiceImpl(
            itemRepository,
            npcRepository,
            craftingRecipeRepository,
            equipmentSlotDefinitionRepository,
            bodyLayoutSlotDefinitionRepository,
            new ObjectMapper());

    return service.getDraftDesignDigest("1", "7");
  }

  private static EquipmentSlotDefinition slotDefinition(
      String slotKey, String displayName, String slotGroupKey) {
    EquipmentSlotDefinition definition = new EquipmentSlotDefinition();
    definition.setSlotKey(slotKey);
    definition.setDisplayName(displayName);
    definition.setSlotGroupKey(slotGroupKey);
    return definition;
  }

  private static BodyLayoutSlotDefinition bodyLayoutSlot(String bodyLayoutKey, String slotKey) {
    BodyLayoutSlotDefinition definition = new BodyLayoutSlotDefinition();
    definition.setBodyLayoutKey(bodyLayoutKey);
    definition.setSlotKey(slotKey);
    return definition;
  }

  private static EntityDraftDesignDigest digestForEquipmentSlot(String equipmentSlot) {
    Item item = item(11L, null);
    item.setEquipmentSlot(equipmentSlot);
    ItemRepository itemRepository = Mockito.mock(ItemRepository.class);
    NpcRepository npcRepository = Mockito.mock(NpcRepository.class);
    CraftingRecipeRepository craftingRecipeRepository =
        Mockito.mock(CraftingRecipeRepository.class);
    Mockito.when(itemRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of(item));
    Mockito.when(npcRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    Mockito.when(craftingRecipeRepository.findByTenantIdAndVersionIdOrderByIdAsc(1L, 7L))
        .thenReturn(List.of());
    EntityDraftDesignDigestServiceImpl service =
        service(itemRepository, npcRepository, craftingRecipeRepository);

    return service.getDraftDesignDigest("1", "7");
  }

  private static Item item(Long id, String equipmentSlotGroupKey) {
    Item item = new Item();
    item.setId(id);
    item.setName("Test item");
    item.setEquipmentSlotGroupKey(equipmentSlotGroupKey);
    return item;
  }

  private static EntityDraftDesignDigestServiceImpl service(
      ItemRepository itemRepository,
      NpcRepository npcRepository,
      CraftingRecipeRepository craftingRecipeRepository) {
    EquipmentSlotDefinitionRepository equipmentSlotDefinitionRepository =
        Mockito.mock(EquipmentSlotDefinitionRepository.class);
    BodyLayoutSlotDefinitionRepository bodyLayoutSlotDefinitionRepository =
        Mockito.mock(BodyLayoutSlotDefinitionRepository.class);
    Mockito.when(
            equipmentSlotDefinitionRepository.findByTenantIdAndVersionIdOrderBySlotKeyAsc(
                Mockito.anyLong(), Mockito.anyLong()))
        .thenReturn(List.of());
    Mockito.when(
            bodyLayoutSlotDefinitionRepository
                .findByTenantIdAndVersionIdOrderByBodyLayoutKeyAscSlotKeyAsc(
                    Mockito.anyLong(), Mockito.anyLong()))
        .thenReturn(List.of());
    return new EntityDraftDesignDigestServiceImpl(
        itemRepository,
        npcRepository,
        craftingRecipeRepository,
        equipmentSlotDefinitionRepository,
        bodyLayoutSlotDefinitionRepository,
        new ObjectMapper());
  }
}
