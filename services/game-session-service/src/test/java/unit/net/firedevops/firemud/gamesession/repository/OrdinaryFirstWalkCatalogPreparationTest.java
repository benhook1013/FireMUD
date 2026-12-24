package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.UUID;
import java.util.function.Consumer;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.publication.PublishedRealmEntryPolicySetEvidence;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

/** Wrong or fixture evidence refuses before any owner write; the launch proof covers success. */
class OrdinaryFirstWalkCatalogPreparationTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final OrdinaryFirstWalkLaunchRequest REQUEST =
      new OrdinaryFirstWalkLaunchRequest(
          new UUID(0, 1),
          new UUID(0, 2),
          new UUID(0, 3),
          new UUID(0, 4),
          91L,
          new UUID(0, 5),
          new UUID(0, 6),
          new UUID(0, 7),
          DIGEST,
          "first-world",
          "first-walk",
          "publish-workflow",
          DIGEST);

  @Test
  void substitutedSourceOrTenantEvidenceRefusesBeforeThePolicyAndAnyWrite() {
    refuses(source -> when(source.targetNamespace()).thenReturn("firemud"), creation -> {});
    refuses(source -> when(source.canonicalTenantId()).thenReturn(new UUID(0, 9)), creation -> {});
    refuses(source -> when(source.operationId()).thenReturn(new UUID(0, 9)), creation -> {});
    refuses(source -> when(source.worldSlug()).thenReturn("other-world"), creation -> {});
    refuses(
        source -> when(source.provenanceKind()).thenReturn("RUN_OWNED_FIXTURE"), creation -> {});
    refuses(source -> {}, creation -> when(creation.targetNamespace()).thenReturn("firemud"));
    refuses(
        source -> {}, creation -> when(creation.creationRequestId()).thenReturn(new UUID(0, 9)));
    refuses(
        source -> {},
        creation -> when(creation.requestDigest()).thenReturn("sha256:" + "b".repeat(64)));
    refuses(source -> {}, creation -> when(creation.sourceGameRowId()).thenReturn(12L));
    refuses(
        source -> {}, creation -> when(creation.provenanceKind()).thenReturn("RUN_OWNED_FIXTURE"));
  }

  private static void refuses(
      Consumer<AuthoredWorldSourceEvidence> changeSource,
      Consumer<FreshTenantCreationEvidence> changeCreation) {
    var sources = mock(GameSessionAuthoredWorldSourceRepository.class);
    var tenants = mock(GameSessionFreshTenantAssociationRepository.class);
    var catalogs = mock(GameSessionCanonicalRealmCatalogRepository.class);
    var transactions = mock(PlatformTransactionManager.class);
    var source = mock(AuthoredWorldSourceEvidence.class);
    when(source.targetNamespace()).thenReturn("playable-dev");
    when(source.operationId()).thenReturn(REQUEST.sourceOperationId());
    when(source.worldSlug()).thenReturn(REQUEST.worldSlug());
    when(source.canonicalTenantId()).thenReturn(REQUEST.canonicalTenantId());
    when(source.sourceGameRowId()).thenReturn(11L);
    when(source.sourceGameTenantKey()).thenReturn("source-key");
    when(source.provenanceKind()).thenReturn("NEW_GAME_ROW");
    var creation = mock(FreshTenantCreationEvidence.class);
    when(creation.targetNamespace()).thenReturn("playable-dev");
    when(creation.canonicalTenantId()).thenReturn(REQUEST.canonicalTenantId());
    when(creation.creationRequestId()).thenReturn(REQUEST.tenantCreationRequestId());
    when(creation.requestDigest()).thenReturn(DIGEST);
    when(creation.sourceGameRowId()).thenReturn(11L);
    when(creation.sourceGameTenantKey()).thenReturn("source-key");
    when(creation.provenanceKind()).thenReturn("NEW_GAME_ROW");
    var policies = mock(PublishedRealmEntryPolicySetEvidence.class);
    changeSource.accept(source);
    changeCreation.accept(creation);

    assertThatThrownBy(() ->
            new OrdinaryFirstWalkCatalogPreparation(sources, tenants, catalogs, transactions)
                .prepare(REQUEST, source, creation, policies))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(sources, tenants, catalogs, transactions, policies);
  }
}
