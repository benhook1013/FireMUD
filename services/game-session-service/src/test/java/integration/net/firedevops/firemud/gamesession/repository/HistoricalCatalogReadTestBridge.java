package net.firedevops.firemud.gamesession.repository;

import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.gamesession.dto.CanonicalRealmCatalogSnapshot;

/** Stubs only the later catalog mapping absent from the migration-1005 fixture. */
public final class HistoricalCatalogReadTestBridge {
  private HistoricalCatalogReadTestBridge() {}

  public static void stubImmutableByRequest(
      GameSessionCanonicalRealmCatalogRepository repository,
      String namespace,
      UUID requestId,
      CanonicalRealmCatalogSnapshot snapshot) {
    when(repository.readImmutableByRequest(namespace, requestId)).thenReturn(Optional.of(snapshot));
  }
}
