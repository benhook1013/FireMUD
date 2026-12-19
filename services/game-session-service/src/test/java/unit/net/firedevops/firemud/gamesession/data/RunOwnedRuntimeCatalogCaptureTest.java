package net.firedevops.firemud.gamesession.data;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Collectors;
import net.firedevops.firemud.common.automation.AutomationRuntimeFamilyCatalog;
import net.firedevops.firemud.common.automation.AutomationRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalog;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.common.world.WorldRuntimeFamilyCatalog;
import net.firedevops.firemud.common.world.WorldRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.gamesession.client.AutomationRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.client.EntityRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.client.SocialRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.client.WorldRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.repository.GameSessionRuntimeFamilyCatalogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class RunOwnedRuntimeCatalogCaptureTest {
  private static final UUID REQUEST_ID = UUID.fromString("94b42309-1f96-4912-ad96-92dc9951c96e");

  private final WorldRuntimeFamilyCatalogClient world = mock(WorldRuntimeFamilyCatalogClient.class);
  private final EntityRuntimeFamilyCatalogClient entity =
      mock(EntityRuntimeFamilyCatalogClient.class);
  private final AutomationRuntimeFamilyCatalogClient automation =
      mock(AutomationRuntimeFamilyCatalogClient.class);
  private final SocialRuntimeFamilyCatalogClient social =
      mock(SocialRuntimeFamilyCatalogClient.class);
  private final GameSessionRuntimeFamilyCatalogRepository gameSession =
      mock(GameSessionRuntimeFamilyCatalogRepository.class);
  private final RunOwnedRuntimeCatalogCapture capture =
      new RunOwnedRuntimeCatalogCapture(world, entity, automation, social, gameSession);

  private final WorldRuntimeFamilyCatalog.Request worldRequest =
      new WorldRuntimeFamilyCatalog.Request(REQUEST_ID, "dev");
  private final EntityRuntimeFamilyCatalog.Request entityRequest =
      new EntityRuntimeFamilyCatalog.Request(REQUEST_ID, "dev");
  private final AutomationRuntimeFamilyCatalog.Request automationRequest =
      new AutomationRuntimeFamilyCatalog.Request(REQUEST_ID, "dev");
  private final SocialRuntimeFamilyCatalog.Request socialRequest =
      new SocialRuntimeFamilyCatalog.Request(REQUEST_ID, "dev");
  private final GameSessionRuntimeFamilyCatalog.Request gameSessionRequest =
      new GameSessionRuntimeFamilyCatalog.Request(REQUEST_ID, "dev");

  private final WorldRuntimeFamilyCatalog.Evidence worldEvidence =
      new WorldRuntimeFamilyCatalog.Evidence(
          worldRequest,
          new UUID(0, 1),
          WorldRuntimeFamilyCatalog.fromStored(
              ("""
              {"schema":"world-runtime-family-catalog/v1","owner":"world-management-service","catalogEpoch":"11",
               "families":[{"familyId":"world_instance","relation":"world_instance","component":"",
                "role":"LIFECYCLE","stateClass":"S3","freshDisposition":"REQUIRED_LIFECYCLE"}],
               "schemaFacts":[{"kind":"TABLE","identity":"world_instance",
                 "definitionDigest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}
              """)
                  .getBytes(UTF_8)));

  private final EntityRuntimeFamilyCatalog.Evidence entityEvidence =
      new EntityRuntimeFamilyCatalog.Evidence(
          entityRequest,
          new UUID(0, 2),
          EntityRuntimeFamilyCatalog.fromStored(
              ("""
              {"schema":"entity-runtime-family-catalog/v1","owner":"entity-management-service","catalogEpoch":"22",
               "families":[{"familyId":"characters","relation":"characters","component":"",
                "role":"RUNTIME_PAYLOAD","stateClass":"S1","freshDisposition":"PROVISIONAL_NAMESPACE"}],
               "schemaFacts":[{"kind":"TABLE","identity":"characters",
                 "definitionDigest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}
              """)
                  .getBytes(UTF_8)));

  private final AutomationRuntimeFamilyCatalog.Evidence automationEvidence =
      new AutomationRuntimeFamilyCatalog.Evidence(
          automationRequest,
          new UUID(0, 3),
          AutomationRuntimeFamilyCatalog.fromStored(
              ("""
              {"schema":"automation-runtime-family-catalog/v1","owner":"automation-scripting-service","catalogEpoch":"33",
               "families":[{"familyId":"npc_memory","relation":"npc_memory","component":"",
                "role":"RUNTIME_PAYLOAD","stateClass":"UNKNOWN","freshDisposition":"STATE_CLASS_UNKNOWN_BLOCKING","retentionDisposition":"UNRESOLVED_RETAINED","ownerConsequence":"Controlled fixture."}],
               "schemaFacts":[{"kind":"TABLE","identity":"npc_memory",
                 "definitionDigest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}], "nonSqlGaps":[{"id":"DURABLE_CHARGE_MARKERS","disposition":"UNSUPPORTED_BLOCKING","ownerConsequence":"Controlled fixture."}]}
              """)
                  .getBytes(UTF_8)));

  private final SocialRuntimeFamilyCatalog.Evidence socialEvidence =
      new SocialRuntimeFamilyCatalog.Evidence(
          socialRequest,
          new UUID(0, 4),
          SocialRuntimeFamilyCatalog.fromStored(
              ("""
              {"schema":"social-runtime-family-catalog/v1","owner":"social-groups-service","catalogEpoch":"44",
               "families":[{"familyId":"account_friend_links","relation":"account_friend_links","component":"",
                "role":"SOCIAL_RELATIONSHIP","freshDisposition":"ACCOUNT_PAIR_SCOPE_DRIFT","targetOwner":"NONE"}],
               "schemaFacts":[{"kind":"TABLE","identity":"account_friend_links",
                 "definitionDigest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}], "unimplementedContracts":["CHAT_RESTRICTION_AND_REVISION","DIRECTIONAL_BLOCK_LIFECYCLE","ENTITY_ESCROW_REFERENCE_FAMILIES","GAMEPLAY_WHISPER_NAMESPACE_SCOPE","SAFETY_EVIDENCE_AND_CONTENT_FREE_RECEIPTS","SOCIAL_PLAYER_STANDING_OWNER","SOCIAL_SAGA_ADOPTER_CLASSIFICATION"]}
              """)
                  .getBytes(UTF_8)));

  private final GameSessionRuntimeFamilyCatalog.Evidence gameSessionEvidence =
      new GameSessionRuntimeFamilyCatalog.Evidence(
          gameSessionRequest,
          new UUID(0, 5),
          GameSessionRuntimeFamilyCatalog.fromStored(
              ("""
              {"schema":"game-session-runtime-family-catalog/v1","owner":"game-session-service","catalogEpoch":"55",
               "families":[{"familyId":"gameplay_command","relation":"gameplay_command","component":"",
                "role":"RUNTIME_PAYLOAD","stateClass":"UNKNOWN","freshDisposition":"STATE_CLASS_UNKNOWN_BLOCKING","retentionDisposition":"UNRESOLVED_RETAINED","ownerConsequence":"Controlled fixture."}],
               "schemaFacts":[{"kind":"TABLE","identity":"gameplay_command",
                 "definitionDigest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}], "nonSqlGaps":[GAPS]}
              """
                      .replace("GAPS", gameSessionGaps()))
                  .getBytes(UTF_8)));

  @Test
  void returnsAllFiveOriginalTypedSnapshotsAndExactFramesOnReplay() {
    stubExactReads();

    var result = capture.capture(REQUEST_ID);
    assertThat(capture.capture(REQUEST_ID)).isEqualTo(result);

    verifySource(
        result.world(),
        worldEvidence,
        WorldRuntimeFamilyCatalogCodec.evidenceBytes(worldEvidence),
        11,
        worldEvidence.catalog().digest());
    verifySource(
        result.entity(),
        entityEvidence,
        EntityRuntimeFamilyCatalogCodec.evidenceBytes(entityEvidence),
        22,
        entityEvidence.catalog().digest());
    verifySource(
        result.automation(),
        automationEvidence,
        AutomationRuntimeFamilyCatalogCodec.evidenceBytes(automationEvidence),
        33,
        automationEvidence.catalog().digest());
    verifySource(
        result.social(),
        socialEvidence,
        SocialRuntimeFamilyCatalogCodec.evidenceBytes(socialEvidence),
        44,
        socialEvidence.catalog().digest());
    verifySource(
        result.gameSession(),
        gameSessionEvidence,
        GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(gameSessionEvidence),
        55,
        gameSessionEvidence.catalog().digest());
    verify(world, times(2)).read(worldRequest);
    verify(entity, times(2)).read(entityRequest);
    verify(automation, times(2)).read(automationRequest);
    verify(social, times(2)).read(socialRequest);
    verify(gameSession, times(2)).capture(gameSessionRequest);
    verifyNoMoreInteractions(world, entity, automation, social, gameSession);
  }

  @Test
  void recoversTheExactOwnerSnapshotAfterAnAmbiguousDeadline() {
    stubExactReads();
    when(world.read(worldRequest))
        .thenThrow(Status.DEADLINE_EXCEEDED.asRuntimeException())
        .thenReturn(worldEvidence);

    assertThat(capture.capture(REQUEST_ID).world().evidence()).isSameAs(worldEvidence);
    verify(world, times(2)).read(worldRequest);
    verify(entity).read(entityRequest);
    verifyNoMoreInteractions(world, entity);
  }

  @Test
  void recoversExactEntitySnapshotWhenListenerStartsAfterWorldRead() {
    stubExactReads();
    when(entity.read(entityRequest))
        .thenThrow(Status.UNAVAILABLE.asRuntimeException())
        .thenReturn(entityEvidence);

    var captured = capture.capture(REQUEST_ID);
    assertThat(captured.world().evidence()).isSameAs(worldEvidence);
    assertThat(captured.entity().evidence()).isSameAs(entityEvidence);
    verify(world).read(worldRequest);
    verify(entity, times(2)).read(entityRequest);
    verify(automation).read(automationRequest);
    verify(social).read(socialRequest);
    verify(gameSession).capture(gameSessionRequest);
    verifyNoMoreInteractions(world, entity, automation, social, gameSession);
  }

  @Test
  void stopsAfterOneExactDeadlineRetryWithoutClaimingACompleteSeries() {
    when(world.read(worldRequest)).thenThrow(Status.DEADLINE_EXCEEDED.asRuntimeException());

    assertThatThrownBy(() -> capture.capture(REQUEST_ID))
        .isInstanceOfSatisfying(
            StatusRuntimeException.class,
            failure ->
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED));
    verify(world, times(2)).read(worldRequest);
    verifyNoInteractions(entity, automation, social, gameSession);
  }

  @Test
  void refusesStaleOwnerEvidenceEvenAfterASuccessfulCapture() {
    stubExactReads();
    capture.capture(REQUEST_ID);
    when(entity.read(entityRequest))
        .thenThrow(
            Status.FAILED_PRECONDITION.withDescription("Invalidated epoch").asRuntimeException());

    assertThatThrownBy(() -> capture.capture(REQUEST_ID))
        .isInstanceOfSatisfying(
            StatusRuntimeException.class,
            failure ->
                assertThat(failure.getStatus().getCode())
                    .isEqualTo(Status.Code.FAILED_PRECONDITION));
    verify(entity, times(2)).read(entityRequest);
    verifyNoMoreInteractions(entity);
    verify(automation).read(automationRequest);
    verify(social).read(socialRequest);
    verify(gameSession).capture(gameSessionRequest);
    verifyNoMoreInteractions(automation, social, gameSession);
  }

  @Test
  void refusesAnEvidenceResponseForAnotherRequest() {
    var wrongRequest = new WorldRuntimeFamilyCatalog.Request(new UUID(0, 6), "dev");
    when(world.read(worldRequest))
        .thenReturn(
            new WorldRuntimeFamilyCatalog.Evidence(
                wrongRequest, worldEvidence.snapshotId(), worldEvidence.catalog()));

    assertThatThrownBy(() -> capture.capture(REQUEST_ID))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("mismatched runtime catalog evidence");
    verifyNoInteractions(entity, automation, social, gameSession);
  }

  @Test
  void refusesAResponseFromAShadowNamespaceEvenWhenTheRequestUuidMatches() {
    var shadowRequest = new WorldRuntimeFamilyCatalog.Request(REQUEST_ID, "preview");
    when(world.read(worldRequest))
        .thenReturn(
            new WorldRuntimeFamilyCatalog.Evidence(
                shadowRequest, worldEvidence.snapshotId(), worldEvidence.catalog()));

    assertThatThrownBy(() -> capture.capture(REQUEST_ID))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("mismatched runtime catalog evidence");
    verifyNoInteractions(entity, automation, social, gameSession);
  }

  @Test
  void refusesPartialEvidenceAndCanRetryTheOriginalIdentity() {
    stubExactReads();
    when(gameSession.capture(gameSessionRequest)).thenReturn(null, gameSessionEvidence);

    assertThatThrownBy(() -> capture.capture(REQUEST_ID))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Missing or mismatched runtime catalog evidence");
    assertThat(capture.capture(REQUEST_ID).gameSession().evidence()).isSameAs(gameSessionEvidence);
    verify(gameSession, times(2)).capture(gameSessionRequest);
  }

  @Test
  void refusesAnAmbientTransactionOrSynchronizationBeforeSourceAccess() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> capture.capture(REQUEST_ID))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("no ambient transaction");
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    TransactionSynchronizationManager.initSynchronization();
    try {
      assertThatThrownBy(() -> capture.capture(REQUEST_ID))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("no ambient transaction");
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
    verifyNoInteractions(world, entity, automation, social, gameSession);
  }

  @Test
  void refusesMissingAndNilRequestIdsBeforeSourceAccess() {
    assertThatThrownBy(() -> capture.capture(null)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> capture.capture(new UUID(0, 0)))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(world, entity, automation, social, gameSession);
  }

  private void stubExactReads() {
    when(world.read(worldRequest)).thenReturn(worldEvidence);
    when(entity.read(entityRequest)).thenReturn(entityEvidence);
    when(automation.read(automationRequest)).thenReturn(automationEvidence);
    when(social.read(socialRequest)).thenReturn(socialEvidence);
    when(gameSession.capture(gameSessionRequest)).thenReturn(gameSessionEvidence);
  }

  private static <E> void verifySource(
      RunOwnedRuntimeCatalogCapture.SourceSnapshot<E> source,
      E evidence,
      byte[] exactFrame,
      long epoch,
      String digest) {
    assertThat(source.evidence()).isSameAs(evidence);
    assertThat(source.exactFrame().toByteArray()).isEqualTo(exactFrame);
    assertThat(source.catalogEpoch()).isEqualTo(epoch);
    assertThat(source.catalogDigest()).isEqualTo(digest);
  }

  private static String gameSessionGaps() {
    return Arrays.stream(GameSessionRuntimeFamilyCatalog.GapId.values())
        .map(Enum::name)
        .sorted()
        .map(id ->
            """
            {"id":"GAP_ID","disposition":"UNRESOLVED_BLOCKING","ownerConsequence":"Controlled fixture."}
            """
                .replace("GAP_ID", id))
        .collect(Collectors.joining(","));
  }
}
