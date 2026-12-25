package net.firedevops.firemud.gamedesign.service.impl;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.gamedesign.dto.PublishedReleaseBundleDto;
import net.firedevops.firemud.gamedesign.service.AssetExportService;
import net.firedevops.firemud.gamedesign.service.ExportedAssetManifest;
import net.firedevops.firemud.gamedesign.service.FrozenAssetExportCandidate;
import net.firedevops.firemud.gamedesign.service.VersionAssetExportCandidateService;
import net.firedevops.firemud.gamedesign.service.VersionAssetPublicationService;

/**
 * Playable-dev export for a Version with no assets. It freezes the real selection and refuses to
 * continue unless that selection is empty, then records the ordinary empty manifest's digest. No
 * object is written, so this install needs no object store. It cannot repair or delete anything.
 */
final class OrdinaryDevEmptyAssetExportService implements AssetExportService {
  /** Exactly what the ordinary exporter serializes for an empty selection. */
  static final String EMPTY_MANIFEST = "{\"schemaVersion\":1,\"assets\":{}}";

  private final VersionAssetPublicationService publications;
  private final VersionAssetExportCandidateService candidates;
  private final String publicBaseUrl;

  OrdinaryDevEmptyAssetExportService(
      VersionAssetPublicationService publications,
      VersionAssetExportCandidateService candidates,
      String publicBaseUrl) {
    this.publications = Objects.requireNonNull(publications);
    this.candidates = Objects.requireNonNull(candidates);
    this.publicBaseUrl = FrozenAssetExportCandidate.normalizePublicBaseUrl(publicBaseUrl);
  }

  @Override
  public ExportedAssetManifest exportAssets(String tenantId, int version) {
    // The publication service itself confirms the committed snapshot with an independent read.
    if (!publications.freezeOrReadSnapshot(tenantId, version).items().isEmpty()) {
      throw new IllegalStateException("Playable-dev publication accepts no Version assets");
    }
    var candidate =
        new FrozenAssetExportCandidate(
            new ExportedAssetManifest(
                DevOperatorAction.sha256(EMPTY_MANIFEST.getBytes(StandardCharsets.UTF_8)),
                1,
                List.of(),
                List.of()),
            publicBaseUrl);
    if (!candidate.equals(candidates.recordExportCandidate(tenantId, version, candidate))
        || !candidate.equals(candidates.readExportCandidate(tenantId, version))) {
      throw new IllegalStateException("Empty asset candidate readback differs");
    }
    return candidate.manifest();
  }

  @Override
  public ExportedAssetManifest repairPublishedAssets(
      String tenantId, int version, PublishedReleaseBundleDto publishedBundle) {
    throw new UnsupportedOperationException("Playable-dev publication has no assets to repair");
  }

  @Override
  public void deleteExportedAssets(String tenantId, int version, List<String> manifestAssetKeys) {
    throw new UnsupportedOperationException("Playable-dev publication has no assets to delete");
  }
}
