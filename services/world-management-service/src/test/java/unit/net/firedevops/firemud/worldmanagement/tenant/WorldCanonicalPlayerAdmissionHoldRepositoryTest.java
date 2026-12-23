package unit.net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.testing.AuthoringFixtures;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalPlayerAdmissionHoldEvidence;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceAssociation;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceAssociationRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceLifecycleReadRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalPlayerAdmissionHoldRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCompleteLaunchBindingReceipt;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class WorldCanonicalPlayerAdmissionHoldRepositoryTest {
  private final DSLContext dsl = mock(DSLContext.class);
  private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
  private final WorldCanonicalInstanceAssociationRepository associations =
      mock(WorldCanonicalInstanceAssociationRepository.class);
  private final WorldCanonicalInstanceLifecycleReadRepository lifecycle =
      mock(WorldCanonicalInstanceLifecycleReadRepository.class);
  private final WorldCanonicalPlayerAdmissionHoldRepository repository =
      new WorldCanonicalPlayerAdmissionHoldRepository(
          dsl, manager, "firemud", associations, lifecycle);

  @AfterEach
  void clearAmbientTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void directRepositoryAccessStillRequiresTheAuthenticatedAccountPeer() {
    assertThatThrownBy(() -> repository.acquire(request())).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> repository.read(request())).isInstanceOf(SecurityException.class);
    verifyNoInteractions(dsl, manager, associations, lifecycle);
  }

  @Test
  void accountWorkloadWithAuthenticatedEndUserContextCannotReachOwnerTransactionOrSql() {
    SessionContext.setContext(
        WorldCanonicalPlayerAdmissionHoldTest.ACCOUNT, java.util.List.of(), java.util.Map.of());
    try {
      account()
          .run(() -> {
            assertThatThrownBy(() -> repository.acquire(request()))
                .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> repository.read(request()))
                .isInstanceOf(SecurityException.class);
          });
      verifyNoInteractions(dsl, manager, associations, lifecycle);
    } finally {
      SessionContext.clear();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void authenticatedCallerCannotJoinAnAmbientTransactionForAcquireOrRead(
      boolean synchronizationOnly) {
    if (synchronizationOnly) {
      TransactionSynchronizationManager.initSynchronization();
    } else {
      TransactionSynchronizationManager.setActualTransactionActive(true);
    }
    account()
        .run(() -> {
          assertThatThrownBy(() -> repository.acquire(request()))
              .isInstanceOf(IllegalStateException.class)
              .hasMessageContaining("no ambient");
          assertThatThrownBy(() -> repository.read(request()))
              .isInstanceOf(IllegalStateException.class)
              .hasMessageContaining("no ambient");
        });
    verifyNoInteractions(dsl, manager, associations, lifecycle);
  }

  @Test
  void substitutedNamespaceDeniesBeforeOpeningSqlTransaction() {
    var carrier = WorldCanonicalPlayerAdmissionHoldTest.carrier();
    carrier.put("targetNamespace", "other");
    carrier.put("callerWorkload", "spiffe://firemud/ns/other/sa/game-session-service");
    var changed =
        new WorldCanonicalPlayerAdmissionHoldEvidence.Request(
            net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence
                .fromCarrier(carrier),
            7L,
            8L);
    account()
        .run(() ->
            assertThatThrownBy(() -> repository.acquire(changed))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("namespace"));
    verifyNoInteractions(dsl, manager, associations, lifecycle);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @SuppressWarnings("unchecked")
  void freshHoldMustSerializeBeforeInsertAndNormalRetryKeepsExactRetainedIdentity(boolean oversized)
      throws Exception {
    // The ordinary lifecycle codec genuinely supports all distinct exact operational assignments.
    // Test-only synthetic owner snapshot; this is not native SQL/materialization evidence.
    var fixture = AuthoringFixtures.lifecycleEvidence("ACTIVE", 3L);
    var carrier = WorldCanonicalPlayerAdmissionHoldTest.carrier();
    carrier.put("targetNamespace", "test");
    carrier.put("callerWorkload", "spiffe://firemud/ns/test/sa/game-session-service");
    var scope = new LinkedHashMap<>(WorldCanonicalPlayerAdmissionHoldTest.scope(carrier));
    scope.put("worldSlug", fixture.request().worldSlug());
    scope.put("playableStateNamespaceId", fixture.request().playableStateNamespaceId().toString());
    carrier.put("bindingScope", scope);
    var request =
        new WorldCanonicalPlayerAdmissionHoldEvidence.Request(
            AccountGameplayAdmissionLeaseEvidence.fromCarrier(carrier),
            fixture.lifecycleEpoch(),
            fixture.rowVersion());
    var original = fixture.request();
    var selector =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            1,
            request.attemptId(),
            original.targetNamespace(),
            original.canonicalTenantId(),
            original.worldSlug(),
            original.canonicalGameInstanceId(),
            original.playableStateNamespaceId(),
            original.playableStateScope(),
            original.publicProduction(),
            original.controlPlaneRequestId(),
            original.canonicalVersionId(),
            original.expectedDescriptorRequestDigest(),
            original.expectedDescriptorResultDigest(),
            original.expectedReleaseAttestationDigest());
    var assignments = new LinkedHashMap<>(fixture.operationalRegionAssignments());
    if (oversized) {
      for (long index = 1; index <= 7_000; index++) {
        assignments.put(new UUID(100L, index), new UUID(200L, index));
      }
    }
    var current =
        new WorldCanonicalInstanceLifecycleEvidence(
            selector,
            fixture.launchBinding(),
            fixture.startLocation(),
            fixture.runtimeRoomInstanceId(),
            fixture.lifecycleStatus(),
            fixture.lifecycleEpoch(),
            fixture.rowVersion(),
            fixture.captureId(),
            fixture.graphSha256(),
            fixture.preparationInputDigest(),
            assignments);
    var exactWorldBytes = current.canonicalBytes();
    if (oversized) {
      assertThat(exactWorldBytes.length)
          .isGreaterThan(WorldCanonicalPlayerAdmissionHoldEvidence.MAX_LIFECYCLE_BYTES);
    } else {
      assertThat(exactWorldBytes.length)
          .isLessThan(WorldCanonicalPlayerAdmissionHoldEvidence.MAX_LIFECYCLE_BYTES);
    }
    assertThat(WorldCanonicalInstanceLifecycleEvidence.fromStored(exactWorldBytes))
        .isEqualTo(current);

    var ownedRepository =
        new WorldCanonicalPlayerAdmissionHoldRepository(
            dsl, manager, "test", associations, lifecycle);
    var transaction = new SimpleTransactionStatus();
    when(manager.getTransaction(any()))
        .thenAnswer(invocation -> {
          TransactionSynchronizationManager.setActualTransactionActive(true);
          return transaction;
        });
    doAnswer(
            invocation -> {
              TransactionSynchronizationManager.setActualTransactionActive(false);
              return null;
            })
        .when(manager)
        .commit(transaction);
    doAnswer(
            invocation -> {
              TransactionSynchronizationManager.setActualTransactionActive(false);
              return null;
            })
        .when(manager)
        .rollback(transaction);
    Record txState = mock(Record.class);
    when(txState.get("isolation", String.class)).thenReturn("read committed");
    when(txState.get("read_only", String.class)).thenReturn("off");
    when(dsl.fetchOne(
            "SELECT current_setting('transaction_isolation') AS isolation, "
                + "current_setting('transaction_read_only') AS read_only"))
        .thenReturn(txState);

    var association = mock(WorldCanonicalInstanceAssociation.class);
    var binding = mock(WorldCompleteLaunchBindingReceipt.class);
    when(association.identity())
        .thenReturn(
            new WorldCanonicalInstanceAssociation.CanonicalIdentity(
                selector.canonicalGameInstanceId(),
                selector.targetNamespace(),
                selector.canonicalTenantId(),
                selector.worldSlug(),
                selector.playableStateNamespaceId(),
                selector.playableStateScope(),
                true,
                UUID.fromString(WorldCanonicalPlayerAdmissionHoldTest.ID),
                1L,
                selector.controlPlaneRequestId()));
    when(association.worldInstanceId()).thenReturn(9L);
    when(association.canonicalVersionId()).thenReturn(selector.canonicalVersionId());
    when(association.completeLaunchBinding()).thenReturn(binding);
    when(binding.descriptor()).thenReturn(current.launchBinding().descriptor());
    when(binding.evidence()).thenReturn(current.launchBinding());
    // The owner-transaction methods are deliberately package private. Invoke only to
    // configure exact Mockito seams, not to widen the production repository interface.
    var ownerAssociation =
        WorldCanonicalInstanceAssociationRepository.class.getDeclaredMethod(
            "readOwnerAssociationInActivationTransaction", UUID.class);
    ownerAssociation.setAccessible(true);
    when((Optional<WorldCanonicalInstanceAssociation>)
            ownerAssociation.invoke(associations, request.canonicalGameInstanceId()))
        .thenReturn(Optional.of(association));
    var ownerRead =
        WorldCanonicalInstanceLifecycleReadRepository.class.getDeclaredMethod(
            "readForActivationInOwnerTransaction",
            WorldCanonicalInstanceLifecycleEvidence.Request.class);
    ownerRead.setAccessible(true);
    when((Optional<WorldCanonicalInstanceLifecycleEvidence>) ownerRead.invoke(lifecycle, selector))
        .thenReturn(Optional.of(current));

    var retained = new AtomicReference<Record>();
    when(dsl.fetchOne(
            "SELECT * FROM world_canonical_player_admission_hold WHERE lease_id=? OR attempt_id=?",
            request.leaseId(),
            request.attemptId()))
        .thenAnswer(invocation -> retained.get());
    String insert =
        "INSERT INTO world_canonical_player_admission_hold "
            + "(hold_id,hold_fence,lease_id,attempt_id,lease_sha256,lease_bytes,"
            + "canonical_game_instance_id,world_instance_id,active_lifecycle_epoch,"
            + "active_row_version,world_evidence_bytes,diagnostic_expires_at_millis) "
            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)";
    when(dsl.execute(eq(insert), any(Object[].class)))
        .thenAnswer(invocation -> {
          Object[] values = (Object[]) invocation.getRawArguments()[1];
          Record row = mock(Record.class);
          when(row.get("hold_id", UUID.class)).thenReturn((UUID) values[0]);
          when(row.get("hold_fence", UUID.class)).thenReturn((UUID) values[1]);
          when(row.get("lease_id", UUID.class)).thenReturn((UUID) values[2]);
          when(row.get("attempt_id", UUID.class)).thenReturn((UUID) values[3]);
          when(row.get("lease_sha256", String.class)).thenReturn((String) values[4]);
          when(row.get("lease_bytes", byte[].class)).thenReturn((byte[]) values[5]);
          when(row.get("canonical_game_instance_id", UUID.class)).thenReturn((UUID) values[6]);
          when(row.get("active_lifecycle_epoch", Long.class)).thenReturn((Long) values[8]);
          when(row.get("active_row_version", Long.class)).thenReturn((Long) values[9]);
          when(row.get("world_evidence_bytes", byte[].class)).thenReturn((byte[]) values[10]);
          when(row.get("diagnostic_expires_at_millis", Long.class)).thenReturn((Long) values[11]);
          when(row.get("hold_state", String.class)).thenReturn("HELD");
          retained.set(row);
          return 1;
        });
    Context.current()
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            GrpcPeerIdentity.parseUri("spiffe://firemud/ns/test/sa/account-service").orElseThrow())
        .run(() -> {
          if (oversized) {
            assertThatThrownBy(() -> ownedRepository.acquire(request))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot encode bounded owner evidence");
            assertThat(retained.get()).isNull();
            verify(dsl, never()).execute(eq(insert), any(Object[].class));
            verify(manager).rollback(transaction);
            verify(manager, never()).commit(transaction);
          } else {
            var first = ownedRepository.acquire(request);
            var retry = ownedRepository.acquire(request);
            assertThat(first.canonicalBytes()).containsExactly(retry.canonicalBytes());
            assertThat(first.sha256()).isEqualTo(retry.sha256());
            assertThat(first.worldEvidence().canonicalBytes()).containsExactly(exactWorldBytes);
            verify(dsl, times(1)).execute(eq(insert), any(Object[].class));
            verify(manager, times(2)).commit(transaction);
            verify(manager, never()).rollback(transaction);
          }
        });
  }

  private static WorldCanonicalPlayerAdmissionHoldEvidence.Request request() {
    return new WorldCanonicalPlayerAdmissionHoldEvidence.Request(
        WorldCanonicalPlayerAdmissionHoldTest.lease(), 7L, 8L);
  }

  private static Context account() {
    return Context.current()
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            GrpcPeerIdentity.parseUri("spiffe://firemud/ns/firemud/sa/account-service")
                .orElseThrow());
  }
}
