package net.firedevops.firemud.automationscripting.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import net.firedevops.firemud.automationscripting.entity.ScriptDefinition;
import net.firedevops.firemud.automationscripting.entity.ScriptEventBinding;
import net.firedevops.firemud.automationscripting.repository.ScriptDefinitionRepository;
import net.firedevops.firemud.automationscripting.repository.ScriptEventBindingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

class ScriptDesignDigestServiceImplTest {
  @Mock private ScriptDefinitionRepository repository;
  @Mock private ScriptEventBindingRepository bindingRepository;

  private ScriptDesignDigestServiceImpl service;

  @BeforeEach
  void setUp() {
    MockitoAnnotations.openMocks(this);
    service = new ScriptDesignDigestServiceImpl(repository, bindingRepository, new ObjectMapper());
    when(repository.findScriptPatchBaseVersionId("1", "patch-1")).thenReturn(Optional.of(1L));
  }

  @Test
  void capturedSnapshotMatchesLiveDigestWithoutReadingMutableRowsAgain() {
    var definition = snapshotDefinition("alpha", 1L, "patch-1");
    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-1"))
        .thenReturn(List.of(definition));
    when(bindingRepository
            .findByTenantIdAndScriptPatchVersionOrderByEventTypeAscEventSchemaVersionAscPriorityAscScriptIdAsc(
                1L, "patch-1"))
        .thenReturn(List.of());
    var live = service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1");
    org.mockito.Mockito.clearInvocations(repository, bindingRepository);
    assertEquals(
        live,
        service.getDraftDesignDigestForScriptPatchSnapshot(
            "1", 1L, "patch-1", List.of(definition), List.of()));
    verifyNoInteractions(repository, bindingRepository);
  }

  @Test
  void capturedSnapshotRejectsForeignOrDuplicateRows() {
    var alpha = snapshotDefinition("alpha", 1L, "patch-1");
    for (var invalid :
        List.of(
            snapshotDefinition("foreign-version", 2L, "patch-1"),
            snapshotDefinition("foreign-patch", 1L, "other"),
            alpha)) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              service.getDraftDesignDigestForScriptPatchSnapshot(
                  "1", 1L, "patch-1", List.of(alpha, invalid), List.of()));
    }
    alpha.setBaseVersionId(2L);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.getDraftDesignDigestForScriptPatchSnapshot(
                "1", 1L, "patch-1", List.of(alpha), List.of()));
    verifyNoInteractions(repository, bindingRepository);
  }

  @Test
  void capturedSnapshotRejectsForeignBindingsAndMissingPatch() {
    var definition = snapshotDefinition("alpha", 1L, "patch-1");
    var binding = new ScriptEventBinding();
    binding.setTenantId(2L);
    binding.setScriptPatchVersion("patch-1");
    binding.setBaseVersionId(1L);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.getDraftDesignDigestForScriptPatchSnapshot(
                "1", 1L, "patch-1", List.of(definition), List.of(binding)));
    binding.setTenantId(1L);
    binding.setScriptPatchVersion("other");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.getDraftDesignDigestForScriptPatchSnapshot(
                "1", 1L, "patch-1", List.of(definition), List.of(binding)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.getDraftDesignDigestForScriptPatchSnapshot(
                "1", 1L, "patch-1", List.of(), List.of()));
    verifyNoInteractions(repository, bindingRepository);
  }

  @Test
  void capturedSnapshotRetainsOwnerDefinitionOrderAndCanonicalBindingOrder() {
    var definitions =
        List.of(
            snapshotDefinition("éclair", 1L, "patch-1"),
            snapshotDefinition("zebra", 1L, "patch-1"));
    var first = binding("binding-a");
    var second = binding("binding-b");
    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-1"))
        .thenReturn(definitions);
    when(bindingRepository
            .findByTenantIdAndScriptPatchVersionOrderByEventTypeAscEventSchemaVersionAscPriorityAscScriptIdAsc(
                1L, "patch-1"))
        .thenReturn(List.of(first, second));
    var live = service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1");
    assertEquals(
        "92e4200157ea21a575680e67798570863d1a6539e6a7889ef214935bf4d1b83e", live.contentDigest());
    org.mockito.Mockito.clearInvocations(repository, bindingRepository);
    assertEquals(
        live,
        service.getDraftDesignDigestForScriptPatchSnapshot(
            "1", 1L, "patch-1", definitions, List.of(second, first)));
    first.setBaseVersionId(2L);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.getDraftDesignDigestForScriptPatchSnapshot(
                "1", 1L, "patch-1", definitions, List.of(first)));
    verifyNoInteractions(repository, bindingRepository);
  }

  private static ScriptDefinition snapshotDefinition(String name, long tenantId, String patch) {
    var definition = new ScriptDefinition();
    definition.setTenantId(tenantId);
    definition.setName(name);
    definition.setScriptVersion(patch);
    definition.setBaseVersionId(1L);
    definition.setDefinition("return 1");
    return definition;
  }

  @Test
  void getDraftDesignDigestReturnsStablePatchDigest() {
    ScriptDefinition one = new ScriptDefinition();
    one.setTenantId(1L);
    one.setName("alpha");
    one.setScriptVersion("patch-1");
    one.setBaseVersionId(1L);
    one.setDefinition("return 1");
    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-1"))
        .thenReturn(List.of(one));
    when(bindingRepository
            .findByTenantIdAndScriptPatchVersionOrderByEventTypeAscEventSchemaVersionAscPriorityAscScriptIdAsc(
                1L, "patch-1"))
        .thenReturn(List.of());

    var digest = service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1");

    assertEquals("patch-1", digest.scopeValue());
    assertEquals("script-patch:patch-1", digest.appliedCommitId());
    assertEquals(5, digest.digestSchemaVersion());
  }

  @Test
  void getDraftDesignDigestForVersionRejectsZeroTenantIdBeforeLookups() {
    assertThrows(
        IllegalArgumentException.class, () -> service.getDraftDesignDigestForVersion("0", "7"));

    verifyNoInteractions(repository, bindingRepository);
  }

  @Test
  void getDraftDesignDigestReturnsStableFullVersionDigest() {
    ScriptDefinition one = new ScriptDefinition();
    one.setTenantId(1L);
    one.setName("alpha");
    one.setScriptVersion("patch-1");
    one.setDefinition("return 1");
    when(repository.findByTenantIdOrderByNameAscScriptVersionAsc(1L)).thenReturn(List.of(one));
    when(bindingRepository
            .findByTenantIdOrderByScriptPatchVersionAscEventTypeAscEventSchemaVersionAscPriorityAscScriptIdAsc(
                1L))
        .thenReturn(List.of());

    var digest = service.getDraftDesignDigestForVersion("1", "7");

    assertEquals("7", digest.scopeValue());
    assertEquals("version:7", digest.appliedCommitId());
    assertEquals(5, digest.digestSchemaVersion());
  }

  @Test
  void getDraftDesignDigestForScriptPatchRejectsZeroTenantIdBeforeLookups() {
    assertThrows(
        IllegalArgumentException.class,
        () -> service.getDraftDesignDigestForScriptPatch("0", 1L, "patch-1"));

    verifyNoInteractions(repository, bindingRepository);
  }

  @Test
  void getDraftDesignDigestRejectsRequestedBaseDifferentFromRetainedOwnerBase() {
    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.getDraftDesignDigestForScriptPatch("1", 2L, "patch-1"));

    assertEquals("script_patch_base_version_mismatch", exception.getMessage());
  }

  @Test
  void getDraftDesignDigestFailsClosedWhenOwnerBaseIsUnknown() {
    when(repository.findScriptPatchBaseVersionId("1", "patch-1")).thenReturn(Optional.empty());

    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1"));

    assertEquals("script_patch_base_version_unavailable", exception.getMessage());
  }

  @Test
  void getDraftDesignDigestFailsClosedForMixedBaseScriptRows() {
    ScriptDefinition first = new ScriptDefinition();
    first.setTenantId(1L);
    first.setName("alpha");
    first.setScriptVersion("patch-1");
    first.setBaseVersionId(1L);
    first.setDefinition("return 1");
    ScriptDefinition second = new ScriptDefinition();
    second.setTenantId(1L);
    second.setName("beta");
    second.setScriptVersion("patch-1");
    second.setBaseVersionId(2L);
    second.setDefinition("return 2");
    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-1"))
        .thenReturn(List.of(first, second));

    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1"));

    assertEquals("script_patch_base_version_mismatch:script", exception.getMessage());
  }

  @Test
  void getDraftDesignDigestFailsClosedForScriptRowWithUnknownBase() {
    ScriptDefinition script = new ScriptDefinition();
    script.setName("alpha");
    script.setScriptVersion("patch-1");
    script.setDefinition("return 1");
    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-1"))
        .thenReturn(List.of(script));

    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1"));

    assertEquals("script_patch_base_version_unavailable:script", exception.getMessage());
  }

  @Test
  void getDraftDesignDigestFailsClosedForMixedBaseBindingRows() {
    ScriptDefinition script = new ScriptDefinition();
    script.setTenantId(1L);
    script.setName("alpha");
    script.setScriptVersion("patch-1");
    script.setBaseVersionId(1L);
    script.setDefinition("return 1");
    ScriptEventBinding binding = binding("binding-1");
    binding.setBaseVersionId(2L);
    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-1"))
        .thenReturn(List.of(script));
    when(bindingRepository
            .findByTenantIdAndScriptPatchVersionOrderByEventTypeAscEventSchemaVersionAscPriorityAscScriptIdAsc(
                1L, "patch-1"))
        .thenReturn(List.of(binding));

    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1"));

    assertEquals("script_patch_base_version_mismatch:binding", exception.getMessage());
  }

  @Test
  void getDraftDesignDigestFailsClosedForBindingRowWithUnknownBase() {
    ScriptDefinition script = new ScriptDefinition();
    script.setName("alpha");
    script.setScriptVersion("patch-1");
    script.setBaseVersionId(1L);
    script.setDefinition("return 1");
    ScriptEventBinding binding = binding("binding-1");
    binding.setBaseVersionId(null);
    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-1"))
        .thenReturn(List.of(script));
    when(bindingRepository
            .findByTenantIdAndScriptPatchVersionOrderByEventTypeAscEventSchemaVersionAscPriorityAscScriptIdAsc(
                1L, "patch-1"))
        .thenReturn(List.of(binding));

    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1"));

    assertEquals("script_patch_base_version_unavailable:binding", exception.getMessage());
  }

  @Test
  void getDraftDesignDigestIsIndependentOfJsonMapOrdering() {
    ScriptDefinition script = new ScriptDefinition();
    script.setTenantId(1L);
    script.setName("alpha");
    script.setScriptVersion("patch-1");
    script.setBaseVersionId(1L);
    script.setDefinition("return 1");
    ScriptEventBinding binding = new ScriptEventBinding();
    binding.setTenantId(1L);
    binding.setScriptPatchVersion("patch-1");
    binding.setBaseVersionId(1L);
    binding.setEventType("onCommand");
    binding.setEventSchemaVersion("v1");
    binding.setScriptId("script-1");
    binding.setBindingId("binding-1");
    binding.setTargetScopeType("ENTITY");
    binding.setTargetScopeId("entity-1");
    binding.setPriority(1);

    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-1"))
        .thenReturn(List.of(script));
    when(bindingRepository
            .findByTenantIdAndScriptPatchVersionOrderByEventTypeAscEventSchemaVersionAscPriorityAscScriptIdAsc(
                1L, "patch-1"))
        .thenReturn(List.of(binding));

    var defaultMapperDigest = service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1");
    var sortedMapperService =
        new ScriptDesignDigestServiceImpl(
            repository,
            bindingRepository,
            new ObjectMapper()
                .rebuild()
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .build());
    var sortedMapperDigest =
        sortedMapperService.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1");

    assertEquals(defaultMapperDigest.contentDigest(), sortedMapperDigest.contentDigest());
    assertEquals(5, defaultMapperDigest.digestSchemaVersion());
    assertEquals(5, sortedMapperDigest.digestSchemaVersion());
  }

  @Test
  void getDraftDesignDigestChangesWhenOnlyBindingIdChanges() {
    ScriptDefinition script = new ScriptDefinition();
    script.setTenantId(1L);
    script.setName("alpha");
    script.setScriptVersion("patch-1");
    script.setBaseVersionId(1L);
    script.setDefinition("return 1");
    ScriptEventBinding first = binding("binding-1");
    ScriptEventBinding second = binding("binding-2");

    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-1"))
        .thenReturn(List.of(script));
    when(bindingRepository
            .findByTenantIdAndScriptPatchVersionOrderByEventTypeAscEventSchemaVersionAscPriorityAscScriptIdAsc(
                1L, "patch-1"))
        .thenReturn(List.of(first), List.of(second));

    var firstDigest = service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1");
    var secondDigest = service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1");

    assertEquals(firstDigest.digestSchemaVersion(), secondDigest.digestSchemaVersion());
    org.junit.jupiter.api.Assertions.assertNotEquals(
        firstDigest.contentDigest(), secondDigest.contentDigest());
  }

  @Test
  void getDraftDesignDigestForScriptPatchNormalizesNullStringFields() {
    ScriptDefinition nullScript = new ScriptDefinition();
    nullScript.setBaseVersionId(1L);
    ScriptDefinition emptyScript = new ScriptDefinition();
    emptyScript.setBaseVersionId(1L);
    emptyScript.setName("");
    emptyScript.setScriptVersion("");
    emptyScript.setDefinition("");
    ScriptEventBinding nullBinding = new ScriptEventBinding();
    nullBinding.setBaseVersionId(1L);
    nullBinding.setPriorityTag(null);
    ScriptEventBinding emptyBinding = new ScriptEventBinding();
    emptyBinding.setBaseVersionId(1L);
    emptyBinding.setScriptPatchVersion("");
    emptyBinding.setEventType("");
    emptyBinding.setEventSchemaVersion("");
    emptyBinding.setScriptId("");
    emptyBinding.setBindingId("");
    emptyBinding.setTargetScopeType("");
    emptyBinding.setTargetScopeId("");
    emptyBinding.setPriorityTag("");

    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-1"))
        .thenReturn(List.of(nullScript), List.of(emptyScript));
    when(bindingRepository
            .findByTenantIdAndScriptPatchVersionOrderByEventTypeAscEventSchemaVersionAscPriorityAscScriptIdAsc(
                1L, "patch-1"))
        .thenReturn(List.of(nullBinding), List.of(emptyBinding));

    var nullDigest = service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1");
    var emptyDigest = service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1");

    assertEquals(emptyDigest.contentDigest(), nullDigest.contentDigest());
  }

  @Test
  void getDraftDesignDigestForVersionNormalizesNullScriptStringFields() {
    ScriptDefinition nullScript = new ScriptDefinition();
    ScriptDefinition emptyScript = new ScriptDefinition();
    emptyScript.setName("");
    emptyScript.setScriptVersion("");
    emptyScript.setDefinition("");

    when(repository.findByTenantIdOrderByNameAscScriptVersionAsc(1L))
        .thenReturn(List.of(nullScript), List.of(emptyScript));
    when(bindingRepository
            .findByTenantIdOrderByScriptPatchVersionAscEventTypeAscEventSchemaVersionAscPriorityAscScriptIdAsc(
                1L))
        .thenReturn(List.of(), List.of());

    var nullDigest = service.getDraftDesignDigestForVersion("1", "7");
    var emptyDigest = service.getDraftDesignDigestForVersion("1", "7");

    assertEquals(emptyDigest.contentDigest(), nullDigest.contentDigest());
  }

  @Test
  void getDraftDesignDigestIsIndependentOfBindingOrder() {
    ScriptDefinition script = new ScriptDefinition();
    script.setTenantId(1L);
    script.setName("alpha");
    script.setScriptVersion("patch-1");
    script.setBaseVersionId(1L);
    script.setDefinition("return 1");
    ScriptEventBinding first = binding("binding-1");
    ScriptEventBinding second = binding("binding-2");

    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-1"))
        .thenReturn(List.of(script));
    when(bindingRepository
            .findByTenantIdAndScriptPatchVersionOrderByEventTypeAscEventSchemaVersionAscPriorityAscScriptIdAsc(
                1L, "patch-1"))
        .thenReturn(List.of(first, second), List.of(second, first));

    var orderedDigest = service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1");
    var reversedDigest = service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-1");

    assertEquals(orderedDigest.contentDigest(), reversedDigest.contentDigest());
  }

  private static ScriptEventBinding binding(String bindingId) {
    ScriptEventBinding binding = new ScriptEventBinding();
    binding.setTenantId(1L);
    binding.setScriptPatchVersion("patch-1");
    binding.setBaseVersionId(1L);
    binding.setEventType("onCommand");
    binding.setEventSchemaVersion("v1");
    binding.setScriptId("script-1");
    binding.setBindingId(bindingId);
    binding.setTargetScopeType("ENTITY");
    binding.setTargetScopeId("entity-1");
    binding.setPriority(1);
    return binding;
  }

  @Test
  void getDraftDesignDigestFailsClosedWhenPatchMissing() {
    when(repository.findByTenantIdAndScriptVersionOrderByNameAsc(1L, "patch-2"))
        .thenReturn(List.of());

    assertThrows(
        IllegalArgumentException.class,
        () -> service.getDraftDesignDigestForScriptPatch("1", 1L, "patch-2"));
  }
}
