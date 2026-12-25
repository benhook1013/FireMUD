package integration.net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRefusal;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.gamedesign.StartSessionLaunchDescriptorGrpcCodec.Resolved;
import net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadEvidence.Result;
import net.firedevops.firemud.common.gamesession.OriginalStartSessionCurrentAttemptEvidence.Request;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.operator.StartSessionAuthorityEvidenceBundle;
import net.firedevops.firemud.common.operator.StartSessionOperatorAction;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.common.operator.StartSessionPreAuthorizationReservationTuple;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerTestFixtures;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionLaunchDescriptorRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionLaunchDescriptorRepository.PinnedLaunchDescriptorSnapshot;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.AccountRedemptionProjection;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.AttemptClaim;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.AttemptSnapshot;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.EvidenceContinuation;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.ReservationDisposition;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.ReservationResult;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.StaleStartSessionOperatorAttemptClaimException;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionTemplateAssociationRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionTemplateAssociationRepository.PinnedAssociationSnapshot;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkLaunchRepository;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

/** PostgreSQL proof of the immutable, non-replayable StartSession owner-attempt reservation. */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class GameSessionStartSessionOperatorAttemptRepositoryIntegrationTest {
  private static final UUID TENANT = UUID.fromString("9f8f06b4-36e5-4d11-9c2a-5adfd7f41531");
  private static final UUID ACTOR = UUID.fromString("a4f5f4eb-8243-4d42-903a-33495456a622");
  private static final UUID TARGET_OWNER = UUID.fromString("36aa9ce5-0ebc-4c14-9f6b-d160edc6059a");
  private static final UUID RESERVATION_OWNER =
      UUID.fromString("7c005b65-fcb1-4ac9-a714-f3d0f449edcf");
  private static final UUID ISSUANCE_ID = UUID.fromString("f5d044bd-7e5f-4e2d-9859-9025cbdcc60f");
  private static final UUID TOKEN_JTI = UUID.fromString("a681bba7-c215-4cf1-a35b-14348912cbdc");
  private static final String NAMESPACE = "world-runtime";
  private static final String WORKLOAD =
      "spiffe://firemud/ns/world-runtime/sa/logging-admin-service";
  private static final String FINGERPRINT = "arfp/v1/test-key/" + "b".repeat(64);
  private static final String V34_3_RAW_SHA256 = "a".repeat(64);
  private static final String MIGRATION_LOCATION =
      "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize();
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  /** Writes only the catalog shape that existed before V35 owner provenance. */
  private record PredecessorSnapshot(String originalColumns, String xmin) {}

  private record PriorRuntime(
      String targetNamespace,
      UUID canonicalTenantId,
      String tenantSlug,
      String worldSlug,
      String worldDisplayName,
      UUID realmId,
      String realmSlug,
      String realmDisplayName,
      long gameSessionTenantId,
      long gameInstanceId,
      UUID playableStateNamespaceId,
      UUID gameInstanceUuid,
      UUID canonicalVersionId,
      long sourceGameRowId,
      String sourceGameTenantKey,
      UUID sourceIntakeOperationId,
      UUID sourceIntakeRequestId,
      UUID sourceRegistrationRequestId,
      UUID sourceOperationId,
      UUID tenantAssociationOperationId,
      UUID tenantAssociationRequestId,
      UUID catalogCreationRequestId,
      String launchDescriptorId,
      String generationConfigRevision,
      String controlPlaneRequestId,
      String publishedReleaseBundleRef) {}

  @Test
  void oneConcurrentClaimWinsAndExactReplayReturnsOnlyTheOriginalSnapshot() throws Exception {
    Fixture fixture = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple tuple = tuple("operator-attempt-concurrent");
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<ReservationResult> first =
          executor.submit(() -> contender(fixture, tuple, ready, start));
      Future<ReservationResult> second =
          executor.submit(() -> contender(fixture, tuple, ready, start));
      assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      ReservationResult firstResult = first.get(20, TimeUnit.SECONDS);
      ReservationResult secondResult = second.get(20, TimeUnit.SECONDS);

      assertThat(List.of(firstResult.disposition(), secondResult.disposition()))
          .containsExactlyInAnyOrder(
              ReservationDisposition.CLAIM_CREATED, ReservationDisposition.EXACT_REPLAY);
      ReservationResult created =
          firstResult.disposition() == ReservationDisposition.CLAIM_CREATED
              ? firstResult
              : secondResult;
      ReservationResult replay =
          firstResult.disposition() == ReservationDisposition.EXACT_REPLAY
              ? firstResult
              : secondResult;
      assertThat(created.claim()).isPresent();
      assertThat(replay.claim()).isEmpty();
      assertThat(replay.snapshot().ownerAttemptId()).isEqualTo(created.snapshot().ownerAttemptId());
      assertThat(replay.snapshot().ownerMutationId())
          .isEqualTo(created.snapshot().ownerMutationId());
      assertThat(replay.snapshot().ownerFence()).isEqualTo(created.snapshot().ownerFence());
      assertThat(replay.snapshot().phaseState()).isEqualTo("OWNER_EXECUTION_PENDING");
      assertThat(fixture.attemptCount()).isEqualTo(1);
      assertThat(fixture.dsl.fetchCount(DSL.table(DSL.name("game_instances")))).isZero();
      assertThat(fixture.dsl.fetchCount(DSL.table(DSL.name("gameplay_admission_pointer"))))
          .isZero();
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void unsafeLegacyNumericTuplesDenyExecutionWithoutChangingStoredRows() throws Exception {
    for (long fence : new long[] {9_007_199_254_740_992L, 9_007_199_254_740_994L}) {
      Fixture fixture = fixture(Duration.ofMinutes(5));
      // These numeric values were exactly representable in historical JSON, but are unsafe v1
      // fences.
      StartSessionPostAuthorizationExecutionTuple current =
          tuple(
              "operator-attempt-unsafe-legacy-" + fence,
              "unsafe retained tuple denial",
              RESERVATION_OWNER,
              fence);
      String canonical = new String(current.canonicalBytes(), StandardCharsets.UTF_8);
      String currentFence = "\"reservationClaimFence\":\"" + fence + "\"";
      assertThat(canonical).contains(currentFence);
      assertThat(canonical.indexOf(currentFence)).isEqualTo(canonical.lastIndexOf(currentFence));
      byte[] original =
          canonical
              .replace(currentFence, "\"reservationClaimFence\":" + fence)
              .getBytes(StandardCharsets.UTF_8);
      assertThat(
              Rfc8785CanonicalJson.canonicalizeUtf8(new String(original, StandardCharsets.UTF_8)))
          .containsExactly(original);

      UUID attemptId = UUID.randomUUID();
      UUID mutationId = UUID.randomUUID();
      UUID claimOwner = UUID.randomUUID();
      long ownerFence =
          Objects.requireNonNull(
              fixture
                  .dsl
                  .fetchSingle(
                      "SELECT nextval('game_session_start_session_operator_owner_fence_seq')")
                  .get(0, Long.class));
      // Seed the original opaque carrier through the existing storage guards, without changing SQL,
      // disabling immutability, or inferring a replacement value from historical bytes.
      fixture.dsl.execute(
          "INSERT INTO game_session_start_session_operator_attempt "
              + "(target_namespace, control_plane_request_id, canonical_tenant_id, owner_attempt_id, "
              + "owner_mutation_id, claim_owner_id, owner_fence, post_authorization_execution_tuple, "
              + "mutation_digest, authorization_reference_fingerprint, lease_expires_at) "
              + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, clock_timestamp() + interval '5 minutes')",
          NAMESPACE,
          current.controlPlaneRequestId(),
          TENANT,
          attemptId,
          mutationId,
          claimOwner,
          ownerFence,
          original,
          current.mutationDigest(),
          current.authorizationReferenceFingerprint());
      var claim =
          new AttemptClaim(
              NAMESPACE,
              current.controlPlaneRequestId(),
              attemptId,
              mutationId,
              claimOwner,
              ownerFence);
      java.util.function.Supplier<String> retained =
          () ->
              fixture
                  .dsl
                  .fetchSingle(
                      "SELECT to_jsonb(attempt)::text || ':' || attempt.xmin::text "
                          + "FROM game_session_start_session_operator_attempt attempt "
                          + "WHERE target_namespace = ? AND control_plane_request_id = ?",
                      NAMESPACE,
                      current.controlPlaneRequestId())
                  .get(0, String.class);
      String before = Objects.requireNonNull(retained.get());
      assertThat(
              fixture
                  .dsl
                  .fetchSingle(
                      "SELECT post_authorization_execution_tuple FROM game_session_start_session_operator_attempt "
                          + "WHERE target_namespace = ? AND control_plane_request_id = ?",
                      NAMESPACE,
                      current.controlPlaneRequestId())
                  .get(0, byte[].class))
          .containsExactly(original);
      assertThatThrownBy(() -> StartSessionPostAuthorizationExecutionTuple.decode(original))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(
              "reservationClaimFence numeric value exceeds the safe JSON integer range");
      assertThat(retained.get()).isEqualTo(before);

      // An independently constructed current spelling cannot adopt or rewrite the original row.
      assertThatThrownBy(() -> fixture.reserve(current))
          .isInstanceOf(
              GameSessionStartSessionOperatorAttemptRepository
                  .StartSessionOperatorAttemptConflictException.class)
          .hasMessageContaining("different complete post-authorization tuple");
      assertThat(retained.get()).isEqualTo(before);
      assertThatThrownBy(() -> fixture.attach(claim, projection(current)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(
              "reservationClaimFence numeric value exceeds the safe JSON integer range");
      assertThat(retained.get()).isEqualTo(before);
      assertThatThrownBy(() -> fixture.continueEvidence(current))
          .isInstanceOf(
              GameSessionStartSessionOperatorAttemptRepository
                  .StartSessionOperatorAttemptConflictException.class)
          .hasMessageContaining(
              "Evidence continuation tuple differs from the original complete StartSession attempt");
      assertThat(retained.get()).isEqualTo(before);
      assertThatThrownBy(
              () -> fixture.currentOriginalAttempt(currentAttemptRequest(current, claim)))
          .isInstanceOf(
              GameSessionStartSessionOperatorAttemptRepository
                  .StartSessionOperatorAttemptConflictException.class)
          .hasMessageContaining(
              "Current original-attempt read differs from the complete StartSession tuple");
      assertThat(retained.get()).isEqualTo(before);
      assertThat(fixture.attemptCount()).isEqualTo(1);
      assertThat(fixture.dsl.fetchCount(DSL.table(DSL.name("game_instances")))).isZero();
      assertThat(fixture.dsl.fetchCount(DSL.table(DSL.name("gameplay_admission_pointer"))))
          .isZero();
    }
  }

  @Test
  void exactLargeReservationFencesSurviveOwnerReservationAndProjectionReplay() {
    for (long fence :
        new long[] {
          9_007_199_254_740_991L, 9_007_199_254_740_992L, 9_007_199_254_740_993L, Long.MAX_VALUE
        }) {
      Fixture fixture = fixture(Duration.ofSeconds(30));
      StartSessionPostAuthorizationExecutionTuple tuple =
          tuple(
              "operator-attempt-large-fence-" + fence,
              "exact fence replay",
              RESERVATION_OWNER,
              fence);
      ReservationResult reserved = fixture.reserve(tuple);
      AttemptClaim claim = reserved.claim().orElseThrow();
      byte[] originalBytes = tuple.canonicalBytes();
      AttemptSnapshot attached = fixture.attach(claim, projection(tuple));
      AttemptSnapshot replayed = fixture.attach(claim, projection(tuple));

      assertThat(replayed.postAuthorizationExecutionTuple()).containsExactly(originalBytes);
      assertThat(replayed.accountRedemptionProjection())
          .containsExactly(attached.accountRedemptionProjection());
      assertThat(
              StartSessionPostAuthorizationExecutionTuple.decode(
                      replayed.postAuthorizationExecutionTuple())
                  .reservationClaimFence())
          .isEqualTo(fence);
      assertThat(fixture.reserve(tuple).disposition())
          .isEqualTo(ReservationDisposition.EXACT_REPLAY);
      assertThat(fixture.attemptCount()).isEqualTo(1);
      assertThat(fixture.dsl.fetchCount(DSL.table(DSL.name("game_instances")))).isZero();
      assertThat(fixture.dsl.fetchCount(DSL.table(DSL.name("gameplay_admission_pointer"))))
          .isZero();
    }
  }

  @Test
  void exactAccountProjectionAttachesOnceWhileFingerprintAndSourceSubstitutionsConflict() {
    Fixture fixture = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple tuple = tuple("operator-attempt-projection");
    ReservationResult reservation = fixture.reserve(tuple);
    AttemptClaim claim = reservation.claim().orElseThrow();
    byte[] exactBundle = tuple.authorityEvidenceBundleBytes();
    AccountRedemptionProjection exact =
        projection(FINGERPRINT, exactBundle, ISSUANCE_ID, 23L, tuple);

    fixture.transactions.executeWithoutResult(status -> {
      fixture.repository.attachAccountRedemptionProjection(claim, exact);
      status.setRollbackOnly();
    });
    assertThat(fixture.reserve(tuple).snapshot().accountRedemptionProjection()).isNull();

    AttemptSnapshot attached = fixture.attach(claim, exact);
    AttemptSnapshot replayed = fixture.attach(claim, exact);
    assertThat(attached.accountRedemptionProjection()).isNotEmpty();
    assertThat(replayed.accountRedemptionProjection())
        .containsExactly(attached.accountRedemptionProjection());

    AccountRedemptionProjection changedFingerprint =
        projection(
            "arfp/v1/other-key/" + "c".repeat(64),
            exactBundle,
            ISSUANCE_ID,
            23L,
            tupleWithFingerprint(tuple, "arfp/v1/other-key/" + "c".repeat(64)));
    assertThatThrownBy(() -> fixture.attach(claim, changedFingerprint))
        .isInstanceOf(
            GameSessionStartSessionOperatorAttemptRepository
                .StartSessionOperatorAttemptConflictException.class);

    byte[] changedSourceBundle =
        bundle(tuple.preAuthorizationTuple(), "18", "sha256:" + "c".repeat(64));
    StartSessionPostAuthorizationExecutionTuple changedSourceTuple =
        tupleWithBundle(tuple, changedSourceBundle, "18");
    AccountRedemptionProjection changedSource =
        projection(FINGERPRINT, changedSourceBundle, ISSUANCE_ID, 23L, changedSourceTuple);
    assertThatThrownBy(() -> fixture.attach(claim, changedSource))
        .isInstanceOf(
            GameSessionStartSessionOperatorAttemptRepository
                .StartSessionOperatorAttemptConflictException.class);
    assertThat(
            fixture.dsl.fetchCount(
                DSL.table(DSL.name("game_session_start_session_operator_attempt"))))
        .isEqualTo(1);
  }

  @Test
  void attachmentRejectsSourceFenceAndLinearizationSubstitutionsIndependently() {
    for (String[] referenceChange :
        List.of(
            new String[] {"24", "18446744073709551615"},
            new String[] {"23", "18446744073709551614"})) {
      Fixture fixture = fixture(Duration.ofSeconds(30));
      StartSessionPostAuthorizationExecutionTuple tuple =
          tuple(
              "operator-attempt-reference-substitution-" + referenceChange[0] + referenceChange[1]);
      AttemptClaim claim = fixture.reserve(tuple).claim().orElseThrow();
      StartSessionPostAuthorizationExecutionTuple substituted =
          tupleWithReference(tuple, referenceChange[0], referenceChange[1]);

      assertThatThrownBy(() -> fixture.attach(claim, projection(substituted)))
          .isInstanceOf(
              GameSessionStartSessionOperatorAttemptRepository
                  .StartSessionOperatorAttemptConflictException.class);
      assertThat(fixture.reserve(tuple).snapshot().accountRedemptionProjection()).isNull();
    }
  }

  @Test
  void currentProjectionReadRejectsSourceFenceAndLinearizationSubstitutions() {
    for (String[] referenceChange :
        List.of(
            new String[] {"24", "18446744073709551615"},
            new String[] {"23", "18446744073709551614"})) {
      Fixture fixture = fixture(Duration.ofSeconds(30));
      StartSessionPostAuthorizationExecutionTuple tuple =
          tuple(
              "operator-attempt-current-reference-substitution-"
                  + referenceChange[0]
                  + referenceChange[1]);
      AttemptClaim claim = fixture.reserve(tuple).claim().orElseThrow();
      fixture.attach(claim, projection(tuple));
      StartSessionPostAuthorizationExecutionTuple substituted =
          tupleWithReference(tuple, referenceChange[0], referenceChange[1]);
      replaceAttachedProjectionForFixture(fixture, tuple, projection(substituted).canonicalBytes());

      assertThatThrownBy(() -> fixture.currentOriginalAttempt(currentAttemptRequest(tuple, claim)))
          .isInstanceOf(
              GameSessionStartSessionOperatorAttemptRepository
                  .StartSessionOperatorAttemptConflictException.class);
    }
  }

  @Test
  void historicalReadKeepsLegacyProjectionBytesReadableWithoutGrantingCurrentUse() {
    Fixture fixture = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple tuple =
        tuple("operator-attempt-historical-legacy-projection");
    AttemptClaim claim = fixture.reserve(tuple).claim().orElseThrow();
    fixture.attach(claim, projection(tuple));
    byte[] legacyProjection = legacyProjection(tuple);
    replaceAttachedProjectionForFixture(fixture, tuple, legacyProjection);

    AttemptSnapshot historical =
        fixture.historical(tuple, claim.ownerAttemptId(), claim.ownerFence()).orElseThrow();
    assertThat(historical.accountRedemptionProjection()).containsExactly(legacyProjection);
    assertThat(
            fixture
                .ownerClaimRow(tuple.controlPlaneRequestId())
                .get("account_redemption_projection", byte[].class))
        .containsExactly(legacyProjection);
    assertThatThrownBy(() -> fixture.currentOriginalAttempt(currentAttemptRequest(tuple, claim)))
        .isInstanceOf(
            GameSessionStartSessionOperatorAttemptRepository
                .StartSessionOperatorAttemptConflictException.class);
  }

  @Test
  void currentOriginalAttemptReadReturnsExactAttachedSnapshotWithoutChangingPersistedRow() {
    Fixture fixture = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple tuple = tuple("operator-attempt-current-read");
    AttemptClaim claim = fixture.reserve(tuple).claim().orElseThrow();
    AttemptSnapshot attached =
        fixture.attach(
            claim,
            projection(
                tuple.authorizationReferenceFingerprint(),
                tuple.authorityEvidenceBundleBytes(),
                ISSUANCE_ID,
                23L,
                tuple));
    Request request = currentAttemptRequest(tuple, claim);
    String before = fixture.ownerAttemptRowJson(tuple.controlPlaneRequestId());

    AttemptSnapshot current = fixture.currentOriginalAttempt(request);

    assertThat(current.ownerAttemptId()).isEqualTo(claim.ownerAttemptId());
    assertThat(current.ownerMutationId()).isEqualTo(claim.ownerMutationId());
    assertThat(current.ownerFence()).isEqualTo(claim.ownerFence());
    assertThat(current.phaseState()).isEqualTo("OWNER_EXECUTION_PENDING");
    assertThat(current.leaseExpiresAt()).isEqualTo(attached.leaseExpiresAt());
    assertThat(current.postAuthorizationExecutionTuple()).containsExactly(tuple.canonicalBytes());
    assertThat(current.accountRedemptionProjection())
        .containsExactly(attached.accountRedemptionProjection());
    assertThat(fixture.ownerAttemptRowJson(tuple.controlPlaneRequestId())).isEqualTo(before);
  }

  @Test
  void currentOriginalAttemptReadRejectsExpiredAndUnattachedOrMismatchedEvidenceWithoutMutation()
      throws Exception {
    Fixture unattached = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple unattachedTuple =
        tuple("operator-attempt-current-read-unattached");
    AttemptClaim unattachedClaim = unattached.reserve(unattachedTuple).claim().orElseThrow();
    String unattachedBefore =
        unattached.ownerAttemptRowJson(unattachedTuple.controlPlaneRequestId());
    assertThatThrownBy(() ->
            unattached.currentOriginalAttempt(
                currentAttemptRequest(unattachedTuple, unattachedClaim)))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class)
        .hasMessageContaining("no attached Account projection");
    assertThat(unattached.ownerAttemptRowJson(unattachedTuple.controlPlaneRequestId()))
        .isEqualTo(unattachedBefore);

    Fixture mismatched = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple tuple =
        tuple("operator-attempt-current-read-mismatch");
    AttemptClaim claim = mismatched.reserve(tuple).claim().orElseThrow();
    mismatched.attach(
        claim,
        projection(
            tuple.authorizationReferenceFingerprint(),
            tuple.authorityEvidenceBundleBytes(),
            ISSUANCE_ID,
            23L,
            tuple));
    String before = mismatched.ownerAttemptRowJson(tuple.controlPlaneRequestId());
    assertThatThrownBy(() ->
            mismatched.currentOriginalAttempt(
                currentAttemptRequest(
                    tuple,
                    UUID.fromString("1819a1ce-04d2-4e3f-bb64-4a672d4eb711"),
                    claim.ownerMutationId(),
                    claim.ownerFence())))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class);
    assertThatThrownBy(() ->
            mismatched.currentOriginalAttempt(
                currentAttemptRequest(
                    tuple,
                    claim.ownerAttemptId(),
                    UUID.fromString("2819a1ce-04d2-4e3f-bb64-4a672d4eb711"),
                    claim.ownerFence())))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class);
    assertThatThrownBy(() ->
            mismatched.currentOriginalAttempt(
                currentAttemptRequest(
                    tuple,
                    claim.ownerAttemptId(),
                    claim.ownerMutationId(),
                    claim.ownerFence() + 1L)))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class);
    StartSessionPostAuthorizationExecutionTuple changedTuple =
        tuple(tuple.controlPlaneRequestId(), "different complete action");
    assertThatThrownBy(
            () -> mismatched.currentOriginalAttempt(currentAttemptRequest(changedTuple, claim)))
        .isInstanceOf(
            GameSessionStartSessionOperatorAttemptRepository
                .StartSessionOperatorAttemptConflictException.class);
    assertThat(mismatched.ownerAttemptRowJson(tuple.controlPlaneRequestId())).isEqualTo(before);

    Fixture expired = fixture(Duration.ofMillis(500));
    StartSessionPostAuthorizationExecutionTuple expiredTuple =
        tuple("operator-attempt-current-read-expired");
    AttemptClaim expiredClaim = expired.reserve(expiredTuple).claim().orElseThrow();
    expired.attach(
        expiredClaim,
        projection(
            expiredTuple.authorizationReferenceFingerprint(),
            expiredTuple.authorityEvidenceBundleBytes(),
            ISSUANCE_ID,
            23L,
            expiredTuple));
    Thread.sleep(750L);
    String expiredBefore = expired.ownerAttemptRowJson(expiredTuple.controlPlaneRequestId());
    assertThat(expired.leaseExpired(expiredTuple.controlPlaneRequestId())).isTrue();
    assertThatThrownBy(
            () -> expired.currentOriginalAttempt(currentAttemptRequest(expiredTuple, expiredClaim)))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class)
        .hasMessageContaining("expired");
    assertThat(expired.ownerAttemptRowJson(expiredTuple.controlPlaneRequestId()))
        .isEqualTo(expiredBefore);
  }

  @Test
  void currentOriginalAttemptReadRejectsExpiredAccountReferenceWithLiveClaimWithoutMutation() {
    Fixture fixture = fixture(Duration.ofMinutes(1));
    StartSessionPostAuthorizationExecutionTuple tuple =
        tuple(
            "operator-attempt-current-read-reference-expired",
            "canonical StartSession owner attempt",
            RESERVATION_OWNER,
            19L,
            FINGERPRINT,
            Instant.now().truncatedTo(ChronoUnit.MILLIS).minusSeconds(5));
    AttemptClaim claim = fixture.reserve(tuple).claim().orElseThrow();
    fixture.attach(
        claim,
        projection(
            tuple.authorizationReferenceFingerprint(),
            tuple.authorityEvidenceBundleBytes(),
            ISSUANCE_ID,
            23L,
            tuple));
    String before = fixture.ownerAttemptRowJson(tuple.controlPlaneRequestId());
    assertThat(fixture.leaseExpired(tuple.controlPlaneRequestId())).isFalse();

    assertThatThrownBy(() -> fixture.currentOriginalAttempt(currentAttemptRequest(tuple, claim)))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class)
        .hasMessageContaining("authorization reference expired");

    assertThat(fixture.leaseExpired(tuple.controlPlaneRequestId())).isFalse();
    assertThat(fixture.ownerAttemptRowJson(tuple.controlPlaneRequestId())).isEqualTo(before);
  }

  @Test
  void historicalOwnerReadAcceptsExpiredExactAttemptWithoutChangingOwnerState() throws Exception {
    Fixture fixture = fixture(Duration.ofMillis(500));
    StartSessionPostAuthorizationExecutionTuple tuple =
        tuple(
            "operator-attempt-historical-expired",
            "canonical StartSession owner attempt",
            RESERVATION_OWNER,
            19L,
            FINGERPRINT,
            Instant.parse("2000-01-01T00:05:00Z"));
    AttemptClaim claim = fixture.reserve(tuple).claim().orElseThrow();
    AttemptSnapshot attached =
        fixture.attach(
            claim,
            projection(
                tuple.authorizationReferenceFingerprint(),
                tuple.authorityEvidenceBundleBytes(),
                ISSUANCE_ID,
                23L,
                tuple));
    Thread.sleep(750L);

    var before = fixture.ownerClaimRow(tuple.controlPlaneRequestId());
    assertThat(before.get("lease_expires_at", java.time.OffsetDateTime.class).toInstant())
        .isEqualTo(attached.leaseExpiresAt());
    assertThat(fixture.leaseExpired(tuple.controlPlaneRequestId())).isTrue();
    int attemptsBefore = fixture.attemptCount();
    int instancesBefore = fixture.dsl.fetchCount(DSL.table(DSL.name("game_instances")));
    int pointersBefore = fixture.dsl.fetchCount(DSL.table(DSL.name("gameplay_admission_pointer")));
    int pointerEventsBefore =
        fixture.dsl.fetchCount(DSL.table(DSL.name("gameplay_admission_pointer_event")));

    AttemptSnapshot historical =
        fixture.historical(tuple, claim.ownerAttemptId(), claim.ownerFence()).orElseThrow();

    assertThat(historical.ownerAttemptId()).isEqualTo(attached.ownerAttemptId());
    assertThat(historical.ownerMutationId()).isEqualTo(attached.ownerMutationId());
    assertThat(historical.ownerFence()).isEqualTo(attached.ownerFence());
    assertThat(historical.phaseState()).isEqualTo(attached.phaseState());
    assertThat(historical.leaseExpiresAt()).isEqualTo(attached.leaseExpiresAt());
    assertThat(historical.postAuthorizationExecutionTuple())
        .containsExactly(attached.postAuthorizationExecutionTuple());
    assertThat(historical.accountRedemptionProjection())
        .containsExactly(attached.accountRedemptionProjection());
    var after = fixture.ownerClaimRow(tuple.controlPlaneRequestId());
    assertThat(after.get("claim_owner_id", UUID.class))
        .isEqualTo(before.get("claim_owner_id", UUID.class));
    assertThat(after.get("owner_attempt_id", UUID.class))
        .isEqualTo(before.get("owner_attempt_id", UUID.class));
    assertThat(after.get("owner_mutation_id", UUID.class))
        .isEqualTo(before.get("owner_mutation_id", UUID.class));
    assertThat(after.get("owner_fence", Long.class))
        .isEqualTo(before.get("owner_fence", Long.class));
    assertThat(after.get("phase_state", String.class))
        .isEqualTo(before.get("phase_state", String.class));
    assertThat(after.get("lease_expires_at", java.time.OffsetDateTime.class))
        .isEqualTo(before.get("lease_expires_at", java.time.OffsetDateTime.class));
    assertThat(after.get("account_redemption_projection", byte[].class))
        .containsExactly(before.get("account_redemption_projection", byte[].class));
    assertThat(fixture.attemptCount()).isEqualTo(attemptsBefore);
    assertThat(fixture.dsl.fetchCount(DSL.table(DSL.name("game_instances"))))
        .isEqualTo(instancesBefore);
    assertThat(fixture.dsl.fetchCount(DSL.table(DSL.name("gameplay_admission_pointer"))))
        .isEqualTo(pointersBefore);
    assertThat(fixture.dsl.fetchCount(DSL.table(DSL.name("gameplay_admission_pointer_event"))))
        .isEqualTo(pointerEventsBefore);

    assertThatThrownBy(() -> fixture.validate(claim))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class)
        .hasMessageContaining("expired");
    ReservationResult expiredReplay = fixture.reserve(tuple);
    assertThat(expiredReplay.claim()).isEmpty();
    assertThat(expiredReplay.snapshot().ownerAttemptId()).isEqualTo(claim.ownerAttemptId());
    assertThat(fixture.attemptCount()).isEqualTo(attemptsBefore);
  }

  @Test
  void historicalOwnerReadRejectsWrongTupleTenantAttemptAndFence() {
    Fixture fixture = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple tuple =
        tuple("operator-attempt-historical-mismatch");
    AttemptClaim claim = fixture.reserve(tuple).claim().orElseThrow();
    fixture.attach(
        claim,
        projection(
            tuple.authorizationReferenceFingerprint(),
            tuple.authorityEvidenceBundleBytes(),
            ISSUANCE_ID,
            23L,
            tuple));

    assertThatThrownBy(() ->
            fixture.historical(
                tuple(tuple.controlPlaneRequestId(), "different complete action"),
                claim.ownerAttemptId(),
                claim.ownerFence()))
        .isInstanceOf(
            GameSessionStartSessionOperatorAttemptRepository
                .StartSessionOperatorAttemptConflictException.class);
    assertThatThrownBy(() ->
            fixture.historical(
                tupleWithTenant(
                    tuple.controlPlaneRequestId(),
                    UUID.fromString("4d2cde3b-0834-4e65-84aa-436d88e5f6c5")),
                claim.ownerAttemptId(),
                claim.ownerFence()))
        .isInstanceOf(
            GameSessionStartSessionOperatorAttemptRepository
                .StartSessionOperatorAttemptConflictException.class);
    assertThatThrownBy(() ->
            fixture.historical(
                tuple, UUID.fromString("1819a1ce-04d2-4e3f-bb64-4a672d4eb711"), claim.ownerFence()))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class);
    assertThatThrownBy(
            () -> fixture.historical(tuple, claim.ownerAttemptId(), claim.ownerFence() + 1L))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class);
    assertThatThrownBy(() ->
            fixture.transactions.execute(
                status -> fixture.historical(tuple, claim.ownerAttemptId(), claim.ownerFence())))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("outside the owner transaction");
    assertThat(fixture.attemptCount()).isEqualTo(1);
  }

  @Test
  void historicalOwnerReadRejectsMissingAndCorruptedAttachedProjection() {
    Fixture missing = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple missingTuple =
        tuple("operator-attempt-historical-no-projection");
    AttemptClaim missingClaim = missing.reserve(missingTuple).claim().orElseThrow();
    assertThatThrownBy(() ->
            missing.historical(
                missingTuple, missingClaim.ownerAttemptId(), missingClaim.ownerFence()))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class)
        .hasMessageContaining("no attached Account projection");

    Fixture corrupted = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple corruptedTuple =
        tuple("operator-attempt-historical-corrupt-projection");
    AttemptClaim corruptedClaim = corrupted.reserve(corruptedTuple).claim().orElseThrow();
    corrupted.attach(
        corruptedClaim,
        projection(
            corruptedTuple.authorizationReferenceFingerprint(),
            corruptedTuple.authorityEvidenceBundleBytes(),
            ISSUANCE_ID,
            23L,
            corruptedTuple));
    corrupted.dsl.execute(
        "ALTER TABLE game_session_start_session_operator_attempt "
            + "DISABLE TRIGGER game_session_start_session_operator_attempt_immutable");
    try {
      corrupted.dsl.execute(
          "UPDATE game_session_start_session_operator_attempt "
              + "SET account_redemption_projection = decode('00', 'hex') "
              + "WHERE target_namespace = ? AND control_plane_request_id = ?",
          NAMESPACE,
          corruptedTuple.controlPlaneRequestId());
    } finally {
      corrupted.dsl.execute(
          "ALTER TABLE game_session_start_session_operator_attempt "
              + "ENABLE TRIGGER game_session_start_session_operator_attempt_immutable");
    }
    assertThatThrownBy(() ->
            corrupted.historical(
                corruptedTuple, corruptedClaim.ownerAttemptId(), corruptedClaim.ownerFence()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("projection differs");
    assertThat(corrupted.attemptCount()).isEqualTo(1);
  }

  @Test
  void evidenceContinuationRequiresTheExactAttachedProjectionAndUnexpiredOriginalAttempt()
      throws Exception {
    Fixture fixture = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple tuple =
        tuple("operator-attempt-evidence-continuation");
    AttemptClaim claim = fixture.reserve(tuple).claim().orElseThrow();

    assertThatThrownBy(() -> fixture.continueEvidence(tuple))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class)
        .hasMessageContaining("no attached Account projection");
    fixture.attach(
        claim,
        projection(
            tuple.authorizationReferenceFingerprint(),
            tuple.authorityEvidenceBundleBytes(),
            ISSUANCE_ID,
            23L,
            tuple));

    EvidenceContinuation first = fixture.continueEvidence(tuple);
    EvidenceContinuation afterRestart = fixture.continueEvidence(tuple);
    assertThat(afterRestart).isNotSameAs(first);
    assertThat(fixture.attemptCount()).isEqualTo(1);
    ReservationResult exactReplay = fixture.reserve(tuple);
    assertThat(exactReplay.claim()).isEmpty();
    assertThat(exactReplay.disposition()).isEqualTo(ReservationDisposition.EXACT_REPLAY);
    assertThatThrownBy(() ->
            fixture.continueEvidence(
                tuple(tuple.controlPlaneRequestId(), "changed complete action")))
        .isInstanceOf(
            GameSessionStartSessionOperatorAttemptRepository
                .StartSessionOperatorAttemptConflictException.class)
        .hasMessageContaining("complete StartSession attempt");

    Fixture expiring = fixture(Duration.ofMillis(500));
    StartSessionPostAuthorizationExecutionTuple expiringTuple =
        tuple("operator-attempt-evidence-continuation-expired");
    AttemptClaim expiringClaim = expiring.reserve(expiringTuple).claim().orElseThrow();
    expiring.attach(
        expiringClaim,
        projection(
            expiringTuple.authorizationReferenceFingerprint(),
            expiringTuple.authorityEvidenceBundleBytes(),
            ISSUANCE_ID,
            23L,
            expiringTuple));
    Thread.sleep(750L);

    assertThatThrownBy(() -> expiring.continueEvidence(expiringTuple))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class)
        .hasMessageContaining("expired");
    assertThat(expiring.attemptCount()).isEqualTo(1);
  }

  @Test
  void expiredOriginalReferenceBlocksContinuationWhileTheOwnerClaimRemainsLive() {
    Fixture fixture = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple tuple =
        tuple(
            "operator-attempt-reference-expired",
            "canonical StartSession owner attempt",
            RESERVATION_OWNER,
            19L,
            FINGERPRINT,
            Instant.parse("2000-01-01T00:05:00Z"));
    AttemptClaim claim = fixture.reserve(tuple).claim().orElseThrow();
    fixture.attach(
        claim,
        projection(
            tuple.authorizationReferenceFingerprint(),
            tuple.authorityEvidenceBundleBytes(),
            ISSUANCE_ID,
            23L,
            tuple));

    assertThat(fixture.validate(claim).phaseState()).isEqualTo("OWNER_EXECUTION_PENDING");
    assertThatThrownBy(() -> fixture.continueEvidence(tuple))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class)
        .hasMessageContaining("authorization reference expired");
    assertThat(fixture.reserve(tuple).claim()).isEmpty();
    assertThat(fixture.validate(claim).ownerFence()).isEqualTo(claim.ownerFence());
    assertThat(fixture.attemptCount()).isEqualTo(1);
  }

  @Test
  void descriptorInsertRechecksOriginalReferenceExpiryAfterContinuationPrechecks()
      throws Exception {
    Fixture fixture = fixture(Duration.ofSeconds(30));
    Instant authorityExpiresAt = Instant.now().truncatedTo(ChronoUnit.MILLIS).plusSeconds(15);
    StartSessionPostAuthorizationExecutionTuple tuple =
        tuple(
            "operator-attempt-descriptor-reference-expired",
            "canonical StartSession owner attempt",
            RESERVATION_OWNER,
            19L,
            FINGERPRINT,
            authorityExpiresAt);
    AttemptClaim claim = fixture.reserve(tuple).claim().orElseThrow();
    fixture.attach(
        claim,
        projection(
            tuple.authorizationReferenceFingerprint(),
            tuple.authorityEvidenceBundleBytes(),
            ISSUANCE_ID,
            23L,
            tuple));
    var initialAssociation =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.result(
            tuple,
            claim,
            new net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadEvidence
                .InitialConfigured(),
            UUID.randomUUID());
    fixture.pinAssociation(claim, initialAssociation);
    EvidenceContinuation continuation = fixture.continueEvidence(tuple);
    var descriptor =
        GameSessionStartSessionLaunchDescriptorRepositoryIntegrationTest.descriptorFor(
            initialAssociation, "reference-expiring-descriptor");
    assertThat(fixture.reserve(tuple).claim()).isEmpty();

    ExecutorService executor = Executors.newSingleThreadExecutor();
    AtomicReference<Future<?>> pinAttempt = new AtomicReference<>();
    try {
      fixture.transactions.executeWithoutResult(status -> {
        fixture.dsl.execute(
            "LOCK TABLE game_session_start_session_launch_descriptor_pin IN SHARE MODE");
        pinAttempt.set(executor.submit(() -> fixture.pin(continuation, descriptor)));
        awaitDescriptorPinInsertWait(fixture);
        long remainingMillis =
            Duration.between(Instant.now(), authorityExpiresAt.plusMillis(500)).toMillis();
        if (remainingMillis > 0L) {
          try {
            Thread.sleep(remainingMillis);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                "Interrupted while holding descriptor pin lock", interrupted);
          }
        }
      });

      try {
        pinAttempt.get().get(10, TimeUnit.SECONDS);
        throw new AssertionError("expired original reference must not create a descriptor pin");
      } catch (ExecutionException failure) {
        assertThat(failure.getCause())
            .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class)
            .hasMessageContaining("expired or changed before the descriptor pin statement");
      }
    } finally {
      executor.shutdownNow();
    }

    assertThat(
            fixture.dsl.fetchCount(
                DSL.table(DSL.name("game_session_start_session_launch_descriptor_pin"))))
        .isZero();
    assertThat(fixture.validate(claim).phaseState()).isEqualTo("OWNER_EXECUTION_PENDING");
    assertThat(fixture.reserve(tuple).claim()).isEmpty();
    assertThat(fixture.attemptCount()).isEqualTo(1);
  }

  private static void awaitDescriptorPinInsertWait(Fixture fixture) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Integer waiting =
          fixture
              .dsl
              .fetchSingle(
                  "SELECT count(*) AS waiting FROM pg_locks "
                      + "WHERE relation = to_regclass('game_session_start_session_launch_descriptor_pin') "
                      + "AND NOT granted")
              .get("waiting", Integer.class);
      if (waiting != null && waiting > 0) {
        return;
      }
      try {
        Thread.sleep(10L);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(
            "Interrupted while waiting for descriptor pin insert", interrupted);
      }
    }
    throw new IllegalStateException("Descriptor pin insert did not wait for the owner table lock");
  }

  @Test
  void changedTupleAndExpiredClaimNeverCreateOrTransferAnotherOwnerAttempt() throws Exception {
    Fixture fixture = fixture(Duration.ofMillis(50));
    StartSessionPostAuthorizationExecutionTuple original =
        tuple("operator-attempt-conflict", "original action");
    ReservationResult reservation = fixture.reserve(original);
    StartSessionPostAuthorizationExecutionTuple changed =
        tuple("operator-attempt-conflict", "changed action");
    StartSessionPostAuthorizationExecutionTuple changedReservation =
        tuple(
            "operator-attempt-conflict",
            "original action",
            UUID.fromString("53ced645-bf72-4e55-91ba-c9fef2541a72"),
            20L);

    assertThatThrownBy(() -> fixture.reserve(changed))
        .isInstanceOf(
            GameSessionStartSessionOperatorAttemptRepository
                .StartSessionOperatorAttemptConflictException.class);
    assertThatThrownBy(() -> fixture.reserve(changedReservation))
        .isInstanceOf(
            GameSessionStartSessionOperatorAttemptRepository
                .StartSessionOperatorAttemptConflictException.class);
    assertThat(fixture.attemptCount()).isEqualTo(1);

    Thread.sleep(150L);
    assertThatThrownBy(() -> fixture.validate(reservation.claim().orElseThrow()))
        .isInstanceOf(StaleStartSessionOperatorAttemptClaimException.class)
        .hasMessageContaining("expired");
    ReservationResult expiredReplay = fixture.reserve(original);
    assertThat(expiredReplay.disposition()).isEqualTo(ReservationDisposition.EXACT_REPLAY);
    assertThat(expiredReplay.claim()).isEmpty();
    assertThat(expiredReplay.snapshot().ownerAttemptId())
        .isEqualTo(reservation.snapshot().ownerAttemptId());
    assertThat(fixture.attemptCount()).isEqualTo(1);
  }

  @Test
  void rollbackLeavesNoAttemptRecord() {
    Fixture fixture = fixture(Duration.ofSeconds(30));
    StartSessionPostAuthorizationExecutionTuple tuple = tuple("operator-attempt-rollback");

    fixture.transactions.executeWithoutResult(status -> {
      fixture.repository.reserve(tuple);
      status.setRollbackOnly();
    });

    assertThat(fixture.attemptCount()).isZero();
  }

  @Test
  void persistsTheMaximumCanonicalAuthorizationFingerprintLength() {
    Fixture fixture = fixture(Duration.ofSeconds(30));
    String maximumFingerprint = "arfp/v1/" + "k".repeat(64) + "/" + "d".repeat(64);
    assertThat(maximumFingerprint).hasSize(137);

    ReservationResult reservation =
        fixture.reserve(
            tuple(
                "operator-attempt-max-fingerprint",
                "canonical StartSession owner attempt",
                RESERVATION_OWNER,
                19L,
                maximumFingerprint));

    assertThat(reservation.disposition()).isEqualTo(ReservationDisposition.CLAIM_CREATED);
    assertThat(reservation.snapshot().ownerAttemptId()).isNotNull();
    assertThat(fixture.attemptCount()).isEqualTo(1);
  }

  @Test
  void anUnusedLaunchPermissionIsRefusedForGoodAndBlocksALateLaunch() {
    Fixture fixture = fixture(Duration.ofMinutes(5));
    var launches = fixture.launches();
    var request = launchRequest();
    var refusal = refusal(request, System.currentTimeMillis() - 1L);

    assertThatThrownBy(
            () -> launches.refuseExpired(refusal(request, System.currentTimeMillis() + 60_000L)))
        .hasStackTraceContaining("An unexpired launch permission cannot be refused");
    assertThat(launches.readRefusal(request.operatorOperationId())).isEmpty();

    launches.refuseExpired(refusal);
    launches.refuseExpired(refusal);
    assertThat(launches.readRefusal(request.operatorOperationId())).contains(refusal);
    assertThatThrownBy(
            () -> launches.refuseExpired(refusal(request, refusal.expiredGrantEpochMillis() - 1L)))
        .isInstanceOf(IllegalStateException.class);

    // An authorization that Account issued before expiry arrives only now.
    var late = fixture.redeemedLaunch(request);
    assertThatThrownBy(() -> launches.open(late, request))
        .hasStackTraceContaining("A refused launch can never run");
    assertThat(launches.read(request.operatorOperationId())).isEmpty();
    for (String change :
        List.of(
            "UPDATE game_session_refused_first_walk_launch SET request_digest = grant_digest",
            "DELETE FROM game_session_refused_first_walk_launch",
            "TRUNCATE game_session_refused_first_walk_launch")) {
      assertThatThrownBy(() -> fixture.dsl.execute(change))
          .hasStackTraceContaining("First-walk launch refusal is retained");
    }
  }

  @Test
  void anOpenedLaunchIsRefusedOnlyOnceItCanNoLongerStart() throws Exception {
    Fixture fixture = fixture(Duration.ofSeconds(3));
    var launches = fixture.launches();
    var request = launchRequest();
    var refusal = refusal(request, System.currentTimeMillis() - 1L);
    var claim = fixture.redeemedLaunch(request);
    launches.open(claim, request);

    assertThatThrownBy(() -> launches.refuseExpired(refusal))
        .hasStackTraceContaining("A started launch cannot be refused");
    assertThat(launches.readRefusal(request.operatorOperationId())).isEmpty();

    // Its original attempt ended before an instance existed, so nothing can start it any more.
    Thread.sleep(3_100L);
    launches.refuseExpired(refusal);
    assertThat(launches.readRefusal(request.operatorOperationId())).contains(refusal);
    assertThatThrownBy(() ->
            fixture.dsl.execute(
                "UPDATE game_session_ordinary_first_walk_launch"
                    + " SET activation_input_bytes = '\\x01'::bytea"))
        .hasStackTraceContaining("A refused launch can never run");

    // The same ended attempt with an instance has started and keeps its hold.
    var started = launchRequest();
    launches.open(fixture.redeemedLaunch(started), started);
    fixture.transactions.executeWithoutResult(status -> {
      fixture.dsl.execute("SET LOCAL session_replication_role = replica");
      fixture.dsl.execute(
          """
          DO $$ DECLARE name NAME; BEGIN
            FOR name IN SELECT conname FROM pg_constraint WHERE contype = 'c'
                AND conrelid = 'game_session_canonical_instance_launch'::regclass LOOP
              EXECUTE format('ALTER TABLE game_session_canonical_instance_launch'
                  || ' DROP CONSTRAINT %I', name);
            END LOOP;
          END $$
          """);
      fixture.dsl.execute(
          """
          INSERT INTO game_session_canonical_instance_launch
          SELECT (jsonb_populate_record(NULL::game_session_canonical_instance_launch, ?::jsonb)).*
          """,
          instanceRow(fixture, started.controlPlaneRequestId()));
    });
    Thread.sleep(3_100L);
    assertThatThrownBy(
            () -> launches.refuseExpired(refusal(started, System.currentTimeMillis() - 1L)))
        .hasStackTraceContaining("A started launch cannot be refused");
  }

  @Test
  void aRefusalAndALateLaunchNeverBothCommit() throws Exception {
    Fixture fixture = fixture(Duration.ofMinutes(5));
    var launches = fixture.launches();
    try (var executor = Executors.newFixedThreadPool(2)) {
      for (int round = 0; round < 20; round++) {
        var request = launchRequest();
        var refusal = refusal(request, System.currentTimeMillis() - 1L);
        var claim = fixture.redeemedLaunch(request);
        CountDownLatch start = new CountDownLatch(1);
        Future<?> refused =
            executor.submit(() -> {
              start.await();
              launches.refuseExpired(refusal);
              return null;
            });
        Future<?> opened =
            executor.submit(() -> {
              start.await();
              return launches.open(claim, request);
            });
        start.countDown();
        int failures = 0;
        for (Future<?> contender : List.of(refused, opened)) {
          try {
            contender.get(20, TimeUnit.SECONDS);
          } catch (ExecutionException lost) {
            failures++;
          }
        }
        assertThat(failures).isEqualTo(1);
        assertThat(launches.read(request.operatorOperationId()).isPresent())
            .isNotEqualTo(launches.readRefusal(request.operatorOperationId()).isPresent());
      }
    }
  }

  /** A stipulated instance association: only its key matters to the refusal guard. */
  private static String instanceRow(Fixture fixture, String controlPlaneRequestId) {
    return fixture
        .dsl
        .fetchSingle(
            """
            SELECT (jsonb_object_agg(column_name, CASE
                WHEN column_name = 'target_namespace' THEN to_jsonb('playable-dev'::text)
                WHEN column_name = 'control_plane_request_id' THEN to_jsonb(?::text)
                WHEN data_type = 'uuid' THEN to_jsonb(gen_random_uuid()::text)
                WHEN data_type IN ('bigint', 'integer') THEN to_jsonb(1)
                WHEN data_type = 'boolean' THEN to_jsonb(false)
                WHEN data_type = 'jsonb' THEN '{}'::jsonb
                WHEN data_type LIKE 'timestamp%' THEN to_jsonb(now())
                WHEN data_type = 'bytea' THEN to_jsonb('\\x01'::text)
                ELSE to_jsonb('x'::text) END))::text
              FROM information_schema.columns
             WHERE table_schema = current_schema()
               AND table_name = 'game_session_canonical_instance_launch'
               AND is_nullable = 'NO'
            """,
            controlPlaneRequestId)
        .get(0, String.class);
  }

  private static OrdinaryFirstWalkLaunchRequest launchRequest() {
    String digest = "sha256:" + "a".repeat(64);
    return new OrdinaryFirstWalkLaunchRequest(
        UUID.randomUUID(),
        TENANT,
        ACTOR,
        UUID.randomUUID(),
        91L,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        digest,
        "two-rooms",
        "first-walk",
        "publish-workflow:1",
        digest);
  }

  private static OrdinaryFirstWalkLaunchRefusal refusal(
      OrdinaryFirstWalkLaunchRequest request, long expired) {
    return new OrdinaryFirstWalkLaunchRefusal(
        request.operatorOperationId(), request.digest(), "sha256:" + "c".repeat(64), expired);
  }

  private static ReservationResult contender(
      Fixture fixture,
      StartSessionPostAuthorizationExecutionTuple tuple,
      CountDownLatch ready,
      CountDownLatch start)
      throws InterruptedException {
    ready.countDown();
    if (!start.await(15, TimeUnit.SECONDS)) {
      throw new IllegalStateException("concurrent StartSession contender did not start");
    }
    return fixture.reserve(tuple);
  }

  private static StartSessionPostAuthorizationExecutionTuple tuple(String requestId) {
    return tuple(requestId, "canonical StartSession owner attempt");
  }

  private static StartSessionPostAuthorizationExecutionTuple tuple(
      String requestId, String auditReason) {
    return tuple(requestId, auditReason, RESERVATION_OWNER, 19L);
  }

  private static StartSessionPostAuthorizationExecutionTuple tuple(
      String requestId, String auditReason, UUID reservationOwner, long reservationFence) {
    return tuple(requestId, auditReason, reservationOwner, reservationFence, FINGERPRINT);
  }

  private static StartSessionPostAuthorizationExecutionTuple tuple(
      String requestId,
      String auditReason,
      UUID reservationOwner,
      long reservationFence,
      String fingerprint) {
    return tuple(
        requestId,
        auditReason,
        reservationOwner,
        reservationFence,
        fingerprint,
        Instant.parse("2099-01-01T00:05:00Z"));
  }

  private static StartSessionPostAuthorizationExecutionTuple tuple(
      String requestId,
      String auditReason,
      UUID reservationOwner,
      long reservationFence,
      String fingerprint,
      Instant authorityExpiresAt) {
    return tuple(
        requestId,
        auditReason,
        reservationOwner,
        reservationFence,
        fingerprint,
        authorityExpiresAt,
        TENANT);
  }

  private static StartSessionPostAuthorizationExecutionTuple tupleWithTenant(
      String requestId, UUID tenantId) {
    return tuple(
        requestId,
        "canonical StartSession owner attempt",
        RESERVATION_OWNER,
        19L,
        FINGERPRINT,
        Instant.parse("2099-01-01T00:05:00Z"),
        tenantId);
  }

  private static StartSessionPostAuthorizationExecutionTuple tuple(
      String requestId,
      String auditReason,
      UUID reservationOwner,
      long reservationFence,
      String fingerprint,
      Instant authorityExpiresAt,
      UUID tenantId) {
    StartSessionOperatorAction action =
        new StartSessionOperatorAction(
            StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_ID,
            StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_VERSION,
            new StartSessionOperatorAction.Scope(tenantId, NAMESPACE),
            new StartSessionOperatorAction.Target(91L, TARGET_OWNER),
            StartSessionOperatorAction.ExpectedVersion.ABSENT,
            new StartSessionOperatorAction.Mutation(StartSessionOperatorAction.ClientIp.absent()),
            auditReason);
    StartSessionPreAuthorizationReservationTuple pre =
        StartSessionPreAuthorizationReservationTuple.createHuman(requestId, ACTOR, action);
    return StartSessionPostAuthorizationExecutionTuple.createHuman(
        pre,
        WORKLOAD,
        fingerprint,
        reservationOwner,
        reservationFence,
        bundle(pre, "17", "sha256:" + "a".repeat(64), authorityExpiresAt),
        reference("17"));
  }

  private static AccountRedemptionProjection projection(
      String fingerprint,
      byte[] bundle,
      UUID issuanceOperationId,
      long issuanceFence,
      StartSessionPostAuthorizationExecutionTuple ownerTuple) {
    return new AccountRedemptionProjection(
        fingerprint, bundle, issuanceOperationId, issuanceFence, ownerTuple.canonicalBytes());
  }

  private static AccountRedemptionProjection projection(
      StartSessionPostAuthorizationExecutionTuple ownerTuple) {
    StartSessionAuthorityEvidenceBundle bundle =
        StartSessionAuthorityEvidenceBundle.decode(ownerTuple.authorityEvidenceBundleBytes());
    return projection(
        ownerTuple.authorizationReferenceFingerprint(),
        ownerTuple.authorityEvidenceBundleBytes(),
        bundle.issuanceOperationId(),
        Long.parseLong(ownerTuple.issuanceFence()),
        ownerTuple);
  }

  private static StartSessionPostAuthorizationExecutionTuple tupleWithReference(
      StartSessionPostAuthorizationExecutionTuple tuple, String sourceFence, String linearization) {
    var reference = tuple.bundleReference();
    return StartSessionPostAuthorizationExecutionTuple.createHuman(
        tuple.preAuthorizationTuple(),
        tuple.authenticatedWorkloadIdentity(),
        tuple.authorizationReferenceFingerprint(),
        tuple.reservationOwnerId(),
        tuple.reservationClaimFence(),
        tuple.authorityEvidenceBundleBytes(),
        new StartSessionAuthorityEvidenceBundle.BundleReference(
            reference.bundleVersion(), reference.sourceVersion(), sourceFence, linearization));
  }

  private static byte[] legacyProjection(StartSessionPostAuthorizationExecutionTuple tuple) {
    StartSessionAuthorityEvidenceBundle bundle =
        StartSessionAuthorityEvidenceBundle.decode(tuple.authorityEvidenceBundleBytes());
    Map<String, Object> projection =
        Map.of(
            "projectionSchemaId",
            "accountStartSessionRedemptionProjection",
            "projectionSchemaVersion",
            "1",
            "authorizationReferenceFingerprint",
            tuple.authorizationReferenceFingerprint(),
            "authorityEvidenceBundle",
            bundle.jsonValue(),
            "issuanceOperationId",
            bundle.issuanceOperationId().toString(),
            "issuanceFence",
            Long.parseLong(tuple.issuanceFence()));
    try {
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(projection));
    } catch (IOException malformed) {
      throw new IllegalStateException("could not encode legacy fixture projection", malformed);
    }
  }

  private static void replaceAttachedProjectionForFixture(
      Fixture fixture, StartSessionPostAuthorizationExecutionTuple tuple, byte[] projection) {
    fixture.dsl.execute(
        "ALTER TABLE game_session_start_session_operator_attempt "
            + "DISABLE TRIGGER game_session_start_session_operator_attempt_immutable");
    try {
      fixture.dsl.execute(
          "UPDATE game_session_start_session_operator_attempt "
              + "SET account_redemption_projection = ? "
              + "WHERE target_namespace = ? AND control_plane_request_id = ?",
          projection,
          NAMESPACE,
          tuple.controlPlaneRequestId());
    } finally {
      fixture.dsl.execute(
          "ALTER TABLE game_session_start_session_operator_attempt "
              + "ENABLE TRIGGER game_session_start_session_operator_attempt_immutable");
    }
  }

  private static StartSessionPostAuthorizationExecutionTuple tupleWithFingerprint(
      StartSessionPostAuthorizationExecutionTuple tuple, String fingerprint) {
    return StartSessionPostAuthorizationExecutionTuple.createHuman(
        tuple.preAuthorizationTuple(),
        tuple.authenticatedWorkloadIdentity(),
        fingerprint,
        tuple.reservationOwnerId(),
        tuple.reservationClaimFence(),
        tuple.authorityEvidenceBundleBytes(),
        tuple.bundleReference());
  }

  private static StartSessionPostAuthorizationExecutionTuple tupleWithBundle(
      StartSessionPostAuthorizationExecutionTuple tuple, byte[] bundle, String sourceVersion) {
    var reference = tuple.bundleReference();
    return StartSessionPostAuthorizationExecutionTuple.createHuman(
        tuple.preAuthorizationTuple(),
        tuple.authenticatedWorkloadIdentity(),
        tuple.authorizationReferenceFingerprint(),
        tuple.reservationOwnerId(),
        tuple.reservationClaimFence(),
        bundle,
        new StartSessionAuthorityEvidenceBundle.BundleReference(
            reference.bundleVersion(),
            sourceVersion,
            reference.sourceFence(),
            reference.linearization()));
  }

  private static Request currentAttemptRequest(
      StartSessionPostAuthorizationExecutionTuple tuple, AttemptClaim claim) {
    return currentAttemptRequest(
        tuple, claim.ownerAttemptId(), claim.ownerMutationId(), claim.ownerFence());
  }

  private static Request currentAttemptRequest(
      StartSessionPostAuthorizationExecutionTuple tuple,
      UUID expectedAttemptId,
      UUID expectedMutationId,
      long expectedFence) {
    return new Request(
        UUID.fromString("01111111-1111-4111-8111-111111111111"),
        NAMESPACE,
        tuple.canonicalBytes(),
        expectedAttemptId,
        expectedMutationId,
        expectedFence);
  }

  private static byte[] bundle(
      StartSessionPreAuthorizationReservationTuple tuple, String version, String sourceEvidenceId) {
    return bundle(tuple, version, sourceEvidenceId, Instant.parse("2099-01-01T00:05:00Z"));
  }

  private static byte[] bundle(
      StartSessionPreAuthorizationReservationTuple tuple,
      String version,
      String sourceEvidenceId,
      Instant authorityExpiresAt) {
    String tenantId = tuple.action().scope().tenantId().toString();
    String targetNamespace = tuple.action().scope().targetNamespace();
    Map<String, Object> projection =
        Map.of(
            "sourceType",
            "ACCOUNT",
            "sourceEvidenceId",
            sourceEvidenceId,
            "sourceEvidenceVersion",
            version,
            "projectionStatus",
            "CURRENT",
            "evaluatedAt",
            "1999-01-01T00:00:00Z",
            "expiresAt",
            authorityExpiresAt.toString());
    Map<String, Object> identity =
        Map.of(
            "issuanceOperationId", ISSUANCE_ID.toString(),
            "controlPlaneRequestId", tuple.controlPlaneRequestId(),
            "actionFamilyRequestIdentity",
                Map.of(
                    "requestIdentityKind",
                    "controlPlaneRequestId",
                    "requestId",
                    tuple.controlPlaneRequestId()),
            "mutationDigest", tuple.mutationDigest());
    Map<String, Object> authority =
        Map.of(
            "issuerAuthGeneration", 1L,
            "accountAuthorityGeneration", 2L,
            "tenantAuthorityGeneration", Map.of(tenantId, 3L),
            "membershipAuthorityGeneration", Map.of(tenantId, 4L),
            "privateRealmGrantVersions", List.of());
    Map<String, Object> evidence =
        Map.of(
            "evidenceType",
            StartSessionAuthorityEvidenceBundle.HUMAN_EVIDENCE_TYPE,
            "actorAccountId",
            ACTOR.toString(),
            "controlUiTokenJti",
            TOKEN_JTI.toString(),
            "role",
            "tenantAdmin",
            "accountGeneration",
            "2",
            "tenantGeneration",
            "3");
    Map<String, Object> value =
        Map.of(
            "bundleVersion",
            StartSessionAuthorityEvidenceBundle.BUNDLE_VERSION,
            "authorityScope",
            Map.of(
                "scope", Map.of("tenantId", tenantId, "targetNamespace", targetNamespace),
                "actionFamily", tuple.actionFamily(),
                "applicableAccountId", ACTOR.toString(),
                "applicableTenantId", tenantId),
            "accountProjectionEvidence",
            projection,
            "issuanceOperationIdentity",
            identity,
            "issuanceKind",
            "human_operator",
            "authorityTuple",
            authority,
            "membershipVersion",
            Map.of(tenantId, 5L),
            "issuanceFence",
            "23",
            "issuanceEvidence",
            evidence);
    try {
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value));
    } catch (IOException exception) {
      throw new IllegalStateException(exception);
    }
  }

  private static StartSessionAuthorityEvidenceBundle.BundleReference reference(String version) {
    return new StartSessionAuthorityEvidenceBundle.BundleReference(
        StartSessionAuthorityEvidenceBundle.BUNDLE_VERSION, version, "23", "18446744073709551615");
  }

  private static Fixture fixture(Duration claimLease) {
    String schema = "gs_operator_attempt_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName("org.postgresql.Driver");
    dataSource.setUrl(postgres.getJdbcUrl());
    dataSource.setUsername(postgres.getUsername());
    dataSource.setPassword(postgres.getPassword());
    dataSource.setSchema(schema);
    CanonicalGameplayIssuerTestFixtures.migrateSchema(dataSource, schema, MIGRATION_LOCATION, null);

    DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);
    DSLContext dsl =
        DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    GameSessionStartSessionOperatorAttemptRepository attempts =
        new GameSessionStartSessionOperatorAttemptRepository(dsl, claimLease);
    GameSessionStartSessionTemplateAssociationRepository associations =
        new GameSessionStartSessionTemplateAssociationRepository(dsl, attempts);
    return new Fixture(
        dsl,
        transactions,
        attempts,
        associations,
        new GameSessionStartSessionLaunchDescriptorRepository(dsl, associations));
  }

  private record Fixture(
      DSLContext dsl,
      TransactionTemplate transactions,
      GameSessionStartSessionOperatorAttemptRepository repository,
      GameSessionStartSessionTemplateAssociationRepository associations,
      GameSessionStartSessionLaunchDescriptorRepository descriptors) {
    OrdinaryFirstWalkLaunchRepository launches() {
      return new OrdinaryFirstWalkLaunchRepository(
          dsl, repository, Objects.requireNonNull(transactions.getTransactionManager()));
    }

    /** The original claim of a launch that Account authorized and redeemed. */
    AttemptClaim redeemedLaunch(OrdinaryFirstWalkLaunchRequest request) {
      var pre =
          StartSessionPreAuthorizationReservationTuple.createHuman(
              request.controlPlaneRequestId(), ACTOR, request.startSessionAction());
      var tuple =
          StartSessionPostAuthorizationExecutionTuple.createFirstWalkLaunch(
              pre,
              FINGERPRINT,
              request.operatorOperationId(),
              bundle(pre, "17", "sha256:" + "a".repeat(64)),
              reference("17"));
      var claim = reserve(tuple).claim().orElseThrow();
      attach(claim, projection(tuple));
      return claim;
    }

    ReservationResult reserve(StartSessionPostAuthorizationExecutionTuple tuple) {
      return Objects.requireNonNull(
          transactions.execute(status -> repository.reserve(tuple)),
          "StartSession attempt reservation result");
    }

    AttemptSnapshot attach(AttemptClaim claim, AccountRedemptionProjection projection) {
      return Objects.requireNonNull(
          transactions.execute(
              status -> repository.attachAccountRedemptionProjection(claim, projection)),
          "StartSession attempt projection snapshot");
    }

    AttemptSnapshot validate(AttemptClaim claim) {
      return Objects.requireNonNull(
          transactions.execute(status -> repository.validateCurrentClaim(claim)),
          "StartSession attempt claim snapshot");
    }

    AttemptSnapshot currentOriginalAttempt(Request request) {
      return Objects.requireNonNull(
          transactions.execute(status -> repository.readCurrentOriginalAttempt(request)),
          "Current original StartSession attempt snapshot");
    }

    EvidenceContinuation continueEvidence(StartSessionPostAuthorizationExecutionTuple tuple) {
      return Objects.requireNonNull(
          transactions.execute(status -> repository.beginEvidenceContinuation(tuple)),
          "StartSession owner evidence continuation");
    }

    PinnedAssociationSnapshot pinAssociation(AttemptClaim claim, Result candidate) {
      return Objects.requireNonNull(
          transactions.execute(
              status -> associations.pinInitialOrValidateExactReplay(claim, candidate)),
          "StartSession template association pin");
    }

    PinnedLaunchDescriptorSnapshot pin(EvidenceContinuation continuation, Resolved candidate) {
      return Objects.requireNonNull(
          transactions.execute(status -> descriptors.pin(continuation, candidate)),
          "StartSession launch descriptor pin");
    }

    int attemptCount() {
      return dsl.fetchCount(DSL.table(DSL.name("game_session_start_session_operator_attempt")));
    }

    Optional<AttemptSnapshot> historical(
        StartSessionPostAuthorizationExecutionTuple tuple, UUID ownerAttemptId, long ownerFence) {
      return repository.readHistoricalOwnerAttempt(tuple, ownerAttemptId, ownerFence);
    }

    org.jooq.Record ownerClaimRow(String requestId) {
      return Objects.requireNonNull(
          dsl.fetchOne(
              "SELECT owner_attempt_id, owner_mutation_id, claim_owner_id, owner_fence, "
                  + "phase_state, lease_expires_at, account_redemption_projection "
                  + "FROM game_session_start_session_operator_attempt "
                  + "WHERE target_namespace = ? AND control_plane_request_id = ?",
              NAMESPACE,
              requestId),
          "persisted owner attempt row");
    }

    String ownerAttemptRowJson(String requestId) {
      org.jooq.Record row =
          dsl.fetchOne(
              "SELECT to_jsonb(attempt)::text FROM "
                  + "game_session_start_session_operator_attempt AS attempt "
                  + "WHERE target_namespace = ? AND control_plane_request_id = ?",
              NAMESPACE,
              requestId);
      return Objects.requireNonNull(
          Objects.requireNonNull(row, "persisted owner attempt row").get(0, String.class),
          "persisted owner attempt row JSON");
    }

    boolean leaseExpired(String requestId) {
      var row =
          dsl.fetchOne(
              "SELECT lease_expires_at <= clock_timestamp() AS expired "
                  + "FROM game_session_start_session_operator_attempt "
                  + "WHERE target_namespace = ? AND control_plane_request_id = ?",
              NAMESPACE,
              requestId);
      if (row == null) {
        throw new IllegalStateException("persisted owner attempt row missing while checking lease");
      }
      Boolean expired = row.get("expired", Boolean.class);
      return Boolean.TRUE.equals(expired);
    }
  }
}
