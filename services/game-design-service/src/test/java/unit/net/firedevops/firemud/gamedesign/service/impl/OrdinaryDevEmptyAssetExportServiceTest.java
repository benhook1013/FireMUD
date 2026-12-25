package net.firedevops.firemud.gamedesign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.gamedesign.repository.VersionAssetPublicationRepository.AssetSelection;
import net.firedevops.firemud.gamedesign.repository.VersionAssetPublicationRepository.ExportSnapshot;
import net.firedevops.firemud.gamedesign.service.FrozenAssetExportCandidate;
import net.firedevops.firemud.gamedesign.service.VersionAssetExportCandidateService;
import net.firedevops.firemud.gamedesign.service.VersionAssetPublicationService;
import org.junit.jupiter.api.Test;

class OrdinaryDevEmptyAssetExportServiceTest {
  private static final String TENANT = "tenant-key";
  private static final String ORIGIN = "https://assets.example.test/assets";
  private final VersionAssetPublicationService publications =
      mock(VersionAssetPublicationService.class);
  private final VersionAssetExportCandidateService candidates =
      mock(VersionAssetExportCandidateService.class);
  private final OrdinaryDevEmptyAssetExportService export =
      new OrdinaryDevEmptyAssetExportService(publications, candidates, ORIGIN);

  @Test
  void recordsTheEmptyManifestOnlyForAnEmptyFrozenSelection() {
    selected(List.of());
    var recorded = new AtomicReference<FrozenAssetExportCandidate>();
    when(candidates.recordExportCandidate(anyString(), anyInt(), any()))
        .thenAnswer(call -> {
          recorded.set(call.getArgument(2));
          return recorded.get();
        });
    when(candidates.readExportCandidate(TENANT, 1)).thenAnswer(call -> recorded.get());

    var manifest = export.exportAssets(TENANT, 1);

    // The digest of the ordinary exporter's own bytes for an empty selection.
    assertThat(manifest.manifestHash())
        .isEqualTo("sha256:8d2e7a0b2129551a9723a11a0785651afba45f5e4696d3b0b86ce81b6e7c57a1");
    assertThat(recorded.get().manifest()).isEqualTo(manifest);
    assertThat(recorded.get().publicBaseUrl()).isEqualTo(ORIGIN);
  }

  @Test
  void refusesASelectionWithAnyAssetAndAnUnconfirmedCandidate() {
    selected(List.of(new AssetSelection("logo", 1L, 1L, "image/png", "sha256:" + "a".repeat(64))));
    assertThatThrownBy(() -> export.exportAssets(TENANT, 1))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(candidates);

    selected(List.of());
    assertThatThrownBy(() -> export.exportAssets(TENANT, 1))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void neverRepairsOrDeletes() {
    assertThatThrownBy(() -> export.repairPublishedAssets(TENANT, 1, null))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> export.deleteExportedAssets(TENANT, 1, List.of()))
        .isInstanceOf(UnsupportedOperationException.class);
    verifyNoInteractions(publications, candidates);
  }

  private void selected(List<AssetSelection> assets) {
    when(publications.freezeOrReadSnapshot(TENANT, 1))
        .thenReturn(
            new ExportSnapshot(TENANT, 1L, 1, 1L, UUID.randomUUID(), UUID.randomUUID(), assets));
  }
}
