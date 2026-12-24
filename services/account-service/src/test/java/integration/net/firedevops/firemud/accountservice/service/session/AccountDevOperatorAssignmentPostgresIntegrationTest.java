package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiOriginalOrderFixture.IssuedCreator;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DevOperatorTerminal;
import net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire;
import net.firedevops.firemud.common.authoring.PreseededAssignmentOperationCodec;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentOutcome;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentRefusal;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real creator token, Account source order and settlement. The completed dev tenant row and the
 * Entity readback are controlled inputs.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class AccountDevOperatorAssignmentPostgresIntegrationTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final Network NETWORK = Network.newNetwork();

  @Container
  static final PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static final GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .withNetworkAliases("operator-primary")
          .withExposedPorts(6379)
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--protected-mode",
              "no",
              "--appendonly",
              "yes",
              "--appendfsync",
              "always");

  @Container
  static final GenericContainer<?> replica =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .dependsOn(redis)
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--protected-mode",
              "no",
              "--appendonly",
              "yes",
              "--appendfsync",
              "always",
              "--replicaof",
              "operator-primary",
              "6379");

  @TempDir Path temporary;

  @Test
  void anExpiredAssignmentHoldIsReleasedOnlyByEntitysRetainedRefusal() throws Exception {
    try (var fixture = fixture()) {
      var issued = fixture.issueCreator();
      var f = issued.sources();
      var assignment = assignment(issued);
      var action = assignment.action();
      var entity = new EntityStandIn(assignment.request());
      var owner = owner(issued, entity);
      var held =
          owner.claim(
              issued.compact(),
              issued.environment(),
              action,
              assignment.canonical(),
              assignment.request().toByteArray());
      assertThat(held.outcome()).isEqualTo(DevOperatorCustody.Outcome.HELD);

      // A current order is never sent for a decision.
      settleExpired(owner, action);
      assertThat(entity.decisions).isZero();
      while (System.currentTimeMillis() <= held.grant().validBeforeEpochMillis()) Thread.sleep(50);

      // Neither expiry nor an unreachable, undecided or mismatched Entity releases the hold.
      assertThatThrownBy(() -> settleExpired(owner, action)).hasMessageContaining("unreachable");
      entity.reachable = true;
      assertThatThrownBy(() -> settleExpired(owner, action)).hasMessageContaining("not decided");
      entity.recorded = refusal(assignment.request(), held.grant()).toBuilder();
      entity.recorded.getRefusedBuilder().setExpiredGrantEpochMillis(1L);
      assertThatThrownBy(() -> settleExpired(owner, action))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> f.tx(f::changeRoleToAdmin))
          .hasStackTraceContaining("source custody remains unsettled");
      assertThat(find(owner, action).outcome())
          .isEqualTo(DevOperatorCustody.Outcome.HELD);

      entity.recorded = refusal(assignment.request(), held.grant()).toBuilder();
      settleExpired(owner, action);
      assertThat(
              f.dsl.fetchValue(
                  "SELECT outcome FROM account_dev_operator_settlements"
                      + " WHERE operator_operation_id = ?",
                  action.operatorOperationId()))
          .isEqualTo("NOT_APPLIED");
      int decisions = entity.decisions;
      entity.reachable = false;
      settleExpired(owner, action);
      assertThat(entity.decisions).isEqualTo(decisions);
      assertThatThrownBy(() -> find(owner, action))
          .isInstanceOf(AccountDevOperatorAuthority.AssignmentNotApplied.class);
      assertThat(f.tx(f::changeRoleToAdmin).getRole()).isEqualTo("admin");
    }
  }

  private static PreseededAssignmentOperationCodec.Result find(
      AccountDevOperatorAuthority owner, DevOperatorAction action) {
    return DevOperatorInvocationFixture.asOperator(() ->
        owner.findFirstWalkAssignment(action.operatorOperationId()).orElseThrow());
  }

  private static void settleExpired(AccountDevOperatorAuthority owner, DevOperatorAction action) {
    DevOperatorInvocationFixture.asOperator(() -> {
      owner.settleExpiredAssignment(action);
      return null;
    });
  }

  private static OrdinaryDevPreseededActorAssignmentOutcome refusal(
      AssignPreseededActorRequest request, DevOperatorGrant grant) {
    return OrdinaryDevPreseededActorAssignmentOutcome.newBuilder()
        .setSchemaVersion(1)
        .setRefused(
            OrdinaryDevPreseededActorAssignmentRefusal.newBuilder()
                .setSchemaVersion(1)
                .setIntent(request)
                .setOriginalGrantDigest(grant.digest())
                .setExpiredGrantEpochMillis(grant.validBeforeEpochMillis()))
        .build();
  }

  /** Entity's recorded answer is controlled; the exact shared wire checks are real. */
  private static final class EntityStandIn implements AccountDevOperatorAuthority.TargetReadback {
    private final AssignPreseededActorRequest request;
    private OrdinaryDevPreseededActorAssignmentOutcome.Builder recorded;
    private boolean reachable;
    private int decisions;

    private EntityStandIn(AssignPreseededActorRequest request) {
      this.request = request;
    }

    @Override
    public void requireExactRequest(
        DevOperatorAction action, byte[] canonicalRequest, byte[] ownerRequest) {
      OrdinaryDevPreseededAssignmentWire.requireAction(action, canonicalRequest, request);
    }

    @Override
    public void resolveExpiredAssignment(
        DevOperatorGrant grant, byte[] canonicalRequest, byte[] ownerRequest) {
      if (!reachable) throw new IllegalStateException("Entity unreachable");
      decisions++;
    }

    @Override
    public DevOperatorTerminal readOriginal(
        DevOperatorGrant grant, byte[] canonicalRequest, byte[] ownerRequest) {
      if (recorded == null) throw new IllegalStateException("Entity outcome not decided");
      return OrdinaryDevPreseededAssignmentWire.terminal(
          grant, canonicalRequest, request, recorded.build());
    }
  }

  private static AccountDevOperatorAuthority owner(IssuedCreator issued, EntityStandIn entity) {
    var f = issued.sources();
    return new AccountDevOperatorAuthority(
        true,
        "playable-dev",
        f.dsl,
        issued.actors(),
        f.fences,
        entity,
        f.manager,
        Clock.systemUTC(),
        2_500L);
  }

  private record Assignment(
      DevOperatorAction action, AssignPreseededActorRequest request, byte[] canonical) {}

  /** The tenant completion owner has its own proof; only its retained rows are needed here. */
  private static Assignment assignment(IssuedCreator issued) {
    var f = issued.sources();
    UUID account = f.account.getAccountUuid();
    UUID intent = UUID.randomUUID(), creation = UUID.randomUUID();
    byte[] result = "completed dev tenant".getBytes(StandardCharsets.UTF_8);
    String completed = DevOperatorAction.sha256(result);
    f.tx(() -> {
      f.dsl.execute("SET LOCAL session_replication_role = replica");
      f.dsl.execute(
          """
          INSERT INTO account_tenant_creation_original_intents (
              request_id, creation_operation_id, game_design_creation_request_id,
              initiating_account_uuid, target_namespace, source_game_tenant_key, name,
              recent_reauthentication_evidence_id, creator_party_id, consent_operation_id,
              consent_statement_version, affirmative_consent, game_design_request_digest,
              request_payload, request_digest)
          VALUES (?, ?, ?, ?, 'playable-dev', 'dev-tenant', 'Dev', gen_random_uuid(),
              gen_random_uuid(), gen_random_uuid(), 1, TRUE, ?, ?, ?)
          """,
          intent,
          creation,
          UUID.randomUUID(),
          account,
          DIGEST,
          result,
          completed);
      f.dsl.execute(
          """
          INSERT INTO account_dev_nonpaid_tenant_creation_completions (
              creation_operation_id, intent_request_id, tenant_uuid, policy_operation_id,
              policy_version, max_active_sessions, max_concurrent_game_instances,
              max_storage_bytes, maximum_refusals, terminal_payload, terminal_digest,
              result_payload, result_digest, audit_event_id, valid_before)
          VALUES (?, ?, ?, gen_random_uuid(), 'dev-nonpaid-tenant/v1', 2, 1, 1024, 2, ?, ?, ?, ?,
              gen_random_uuid(), clock_timestamp() + interval '1 hour')
          """,
          creation,
          intent,
          f.tenant,
          result,
          completed,
          result,
          completed);
      return null;
    });
    UUID version = UUID.randomUUID();
    var request =
        OrdinaryDevPreseededAssignmentWire.bindIntent(
            AssignPreseededActorRequest.newBuilder()
                .setSchemaVersion(1)
                .setAssignmentUuid(UUID.randomUUID().toString())
                .setCanonicalAccountUuid(account.toString())
                .setExpectedTarget(
                    PreseededActorAssignmentExpectedTarget.newBuilder()
                        .setCanonicalTenantUuid(f.tenant.toString())
                        .setRealmUuid(UUID.randomUUID().toString())
                        .setWorldSlug("world")
                        .setRealmSlug("realm")
                        .setGameInstanceId(UUID.randomUUID().toString())
                        .setCatalogRevision(1L)
                        .setCanonicalVersionUuid(version.toString())
                        .setFrozenPolicyDigest("2".repeat(64))
                        .setPlayableStateNamespaceUuid(UUID.randomUUID().toString())
                        .setPublishedReleaseBundleRef("release-bundle/test")
                        .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED))
                .setCorePayload(
                    PreseededActorAssignmentCorePayload.newBuilder()
                        .setActorKind(
                            CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                        .setDisplayName("First Walker"))
                .build());
    return new Assignment(
        new DevOperatorAction(
            DevOperatorAction.Kind.ASSIGN_PRESEEDED,
            UUID.randomUUID(),
            UUID.fromString(request.getAssignmentUuid()),
            creation,
            f.tenant,
            account,
            account,
            version,
            completed,
            "sha256:" + request.getMutationIntentDigest()),
        request,
        OrdinaryDevPreseededAssignmentWire.canonicalIntent(request));
  }

  private AccountControlUiOriginalOrderFixture fixture() throws Exception {
    return new AccountControlUiOriginalOrderFixture(
        postgres.getJdbcUrl(),
        postgres.getUsername(),
        postgres.getPassword(),
        redis.getHost(),
        redis.getMappedPort(6379),
        temporary);
  }
}
