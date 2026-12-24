package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import net.firedevops.firemud.account.v1.AuthorizeFirstWalkLaunchRequest;
import net.firedevops.firemud.account.v1.AuthorizeFirstWalkLaunchResponse;
import net.firedevops.firemud.account.v1.SettleFirstWalkLaunchRequest;
import net.firedevops.firemud.account.v1.SettleFirstWalkLaunchResponse;
import net.firedevops.firemud.common.account.startsession.StartSessionAccountRedemptionProjection;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DevOperatorTerminal;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.common.gamesession.OriginalStartSessionCurrentAttemptEvidence.Result;
import net.firedevops.firemud.common.operator.StartSessionOperatorAction;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.gamesession.v1.ReadFirstWalkLaunchReceiptResponse;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real Account issuer, custody, source capture, redemption and PostgreSQL guards for a creator's
 * held launch. The completed tenant creation row and Game Session's receipt are stipulated.
 */
@Testcontainers(disabledWithoutDocker = true)
class AccountFirstWalkLaunchAuthorizationPostgresIntegrationTest {
  private static final String NAMESPACE = "playable-dev";
  private static final String WORKLOADS = "spiffe://firemud/ns/playable-dev/sa/";
  private static final String GAME_SESSION = WORKLOADS + "game-session-service";
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Network NETWORK = Network.newNetwork();

  @Container
  static final PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container static final GenericContainer<?> redis = redis().withNetworkAliases("launch-primary");

  @Container
  static final GenericContainer<?> replica =
      redis("--replicaof", "launch-primary", "6379").dependsOn(redis);

  @TempDir Path temporary;

  @Test
  void heldLaunchIsIssuedOnceRedeemedAndSettledWhileLoggingIssuanceStaysUnchanged()
      throws Exception {
    try (var controlUi = controlUi()) {
      var launch = new Launch(controlUi, NAMESPACE);
      var request = launch.request();
      launch.claim(request, 30_000L);

      var first = launch.authorize(GAME_SESSION, request.operatorOperationId());
      var retry = launch.authorize(GAME_SESSION, request.operatorOperationId());

      assertThat(retry).isEqualTo(first);
      assertThat(launch.rows("account_start_session_operator_authorizations")).isEqualTo(1);
      assertThat(first.getCanonicalLaunchRequest().toByteArray())
          .containsExactly(request.canonicalBytes());
      var tuple =
          StartSessionPostAuthorizationExecutionTuple.decode(
              first.getOriginalAccountPostAuthorizationTuple().toByteArray());
      assertThat(tuple.authenticatedWorkloadIdentity()).isEqualTo(GAME_SESSION);
      assertThat(tuple.controlPlaneRequestId()).isEqualTo(request.controlPlaneRequestId());
      assertThat(tuple.reservationOwnerId()).isEqualTo(request.operatorOperationId());
      assertThat(tuple.canonicalJson()).contains("\"tupleSchemaVersion\":\"2\"");

      // Logging may not adopt the launch row, and Game Session redeems it exactly once.
      assertThatThrownBy(() ->
              peer(
                  WORKLOADS + "logging-admin-service",
                  () ->
                      launch
                          .proof
                          .authorizationService()
                          .issue(launch.loggingIssue(tuple, request))))
          .isInstanceOf(RuntimeException.class);
      UUID attempt = UUID.randomUUID();
      var redeem = redemption(tuple, first.getOperatorAuthorizationReference(), attempt);
      var redeemed = peer(GAME_SESSION, () -> launch.proof.authorizationService().redeem(redeem));
      assertThat(redeemed.replay()).isFalse();
      assertThat(redeemed.originalAccountPostAuthorizationTuple())
          .containsExactly(tuple.canonicalBytes());
      assertThatThrownBy(() ->
              peer(
                  GAME_SESSION,
                  () ->
                      launch
                          .proof
                          .authorizationService()
                          .redeem(
                              redemption(
                                  tuple,
                                  first.getOperatorAuthorizationReference(),
                                  UUID.randomUUID()))))
          .isInstanceOf(RuntimeException.class);

      launch.acquireWorldParticipation(tuple, attempt);
      launch.assertOnlyLaunchVersionsAccepted(tuple);

      // Nothing settles without the exact committed receipt; the same receipt settles once.
      var settle = SettleFirstWalkLaunchRequest.newBuilder().setSchemaVersion(1);
      settle.setOperatorOperationId(request.operatorOperationId().toString());
      assertThat(launch.settle(settle.build()).refused()).isEqualTo(Status.Code.UNAVAILABLE);
      launch.receipt = receipt(request, DIGEST);
      assertThat(launch.settle(settle.build()).refused()).isEqualTo(Status.Code.UNAVAILABLE);
      launch.receipt = receipt(request, request.digest());
      var settled = launch.settle(settle.build()).value();
      assertThat(settled.getReceiptDigest())
          .isEqualTo(
              OrdinaryFirstWalkLaunchResult.decode(
                      launch.receipt.getCanonicalLaunchReceipt().toByteArray())
                  .digest());
      assertThat(launch.settle(settle.build()).value()).isEqualTo(settled);
      assertThat(launch.refusal(GAME_SESSION, request.operatorOperationId()))
          .isEqualTo(Status.Code.UNAVAILABLE);

      // The original Logging path still issues and redeems version 1 in the same database.
      var original =
          launch.proof.issueAndRedeemOriginal(
              "logging-" + UUID.randomUUID(),
              loggingAction(request),
              UUID.randomUUID(),
              31L,
              UUID.randomUUID(),
              47L);
      assertThat(original.originalTuple().canonicalJson()).contains("\"tupleSchemaVersion\":\"1\"");
      assertThat(original.originalTuple().authenticatedWorkloadIdentity())
          .isEqualTo(WORKLOADS + "logging-admin-service");
    }
  }

  @Test
  void refusesOtherWorkloadsNamespacesAndEveryOperationWithoutACurrentHold() throws Exception {
    try (var controlUi = controlUi()) {
      var launch = new Launch(controlUi, NAMESPACE);
      var request = launch.request();
      launch.claim(request, 30_000L);
      UUID operation = request.operatorOperationId();
      for (String other :
          new String[] {
            WORKLOADS + "logging-admin-service",
            WORKLOADS + "game-design-service",
            "spiffe://firemud/ns/dev/sa/game-session-service"
          }) {
        assertThat(launch.refusal(other, operation)).isEqualTo(Status.Code.PERMISSION_DENIED);
      }
      assertThat(launch.refusal(GAME_SESSION, UUID.randomUUID()))
          .isEqualTo(Status.Code.UNAVAILABLE);
      var elsewhere =
          new AccountOriginalStartSessionAuthorizationProofFixture(
              controlUi, temporary, "control-ui-owner-proof");
      assertThatThrownBy(() ->
              peer(
                  "spiffe://firemud/ns/control-ui-owner-proof/sa/game-session-service",
                  () ->
                      elsewhere
                          .authorizationService()
                          .issueFirstWalkLaunch(request, launch.grant.tokenJti(), () -> {})))
          .hasMessageContaining("exists only in playable-dev");

      // PostgreSQL itself refuses a row without the hold, even when the Java check is skipped.
      var unheld = launch.request();
      assertThatThrownBy(() -> launch.issueUnchecked(unheld))
          .hasStackTraceContaining("exact current creator operation");
      var expired = launch.request();
      launch.claim(expired, 1_500L);
      while (System.currentTimeMillis() <= launch.grant.validBeforeEpochMillis()) {
        Thread.sleep(50L);
      }
      assertThat(launch.refusal(GAME_SESSION, expired.operatorOperationId()))
          .isEqualTo(Status.Code.UNAVAILABLE);
      assertThatThrownBy(() -> launch.issueUnchecked(expired))
          .hasStackTraceContaining("exact current creator operation");
      assertThat(launch.rows("account_start_session_operator_authorizations")).isZero();
    }
  }

  private final class Launch {
    final AccountOriginalStartSessionAuthorizationProofFixture proof;
    final AccountControlUiOriginalOrderFixture.IssuedCreator creator;
    final AccountControlUiOwnerSourcesFixture sources;
    final UUID creationOperation = UUID.randomUUID();
    final String creationReceipt;
    DevOperatorGrant grant;
    ReadFirstWalkLaunchReceiptResponse receipt;

    Launch(AccountControlUiOriginalOrderFixture controlUi, String namespace) throws Exception {
      proof =
          new AccountOriginalStartSessionAuthorizationProofFixture(controlUi, temporary, namespace);
      creator = controlUi.preparedOriginalCreator();
      sources = creator.sources();
      creationReceipt = seedCompletedTenant();
    }

    OrdinaryFirstWalkLaunchRequest request() {
      return new OrdinaryFirstWalkLaunchRequest(
          UUID.randomUUID(),
          sources.tenant,
          sources.account.getAccountUuid(),
          UUID.randomUUID(),
          42L,
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          DIGEST,
          "two-rooms",
          "first-walk",
          "publish-workflow:1",
          DIGEST);
    }

    void claim(OrdinaryFirstWalkLaunchRequest request, long lifetimeMillis) {
      byte[] bytes = request.canonicalBytes();
      var custody =
          authority(lifetimeMillis)
              .claim(
                  creator.compact(),
                  creator.environment(),
                  request.operatorAction(creationOperation, creationReceipt),
                  bytes,
                  bytes);
      assertThat(custody.outcome()).isEqualTo(DevOperatorCustody.Outcome.HELD);
      grant = custody.grant();
    }

    AuthorizeFirstWalkLaunchResponse authorize(String peer, UUID operation) {
      return authorizeCall(peer, operation).value();
    }

    Status.Code refusal(String peer, UUID operation) {
      return authorizeCall(peer, operation).refused();
    }

    private Answer<AuthorizeFirstWalkLaunchResponse> authorizeCall(String peer, UUID operation) {
      return call(
          peer,
          (AccountFirstWalkLaunchAuthorizationGrpcService service,
              StreamObserver<AuthorizeFirstWalkLaunchResponse> observer) ->
              service.authorizeFirstWalkLaunch(
                  AuthorizeFirstWalkLaunchRequest.newBuilder()
                      .setSchemaVersion(1)
                      .setOperatorOperationId(operation.toString())
                      .build(),
                  observer));
    }

    Answer<SettleFirstWalkLaunchResponse> settle(SettleFirstWalkLaunchRequest wire) {
      return call(
          GAME_SESSION, (service, observer) -> service.settleFirstWalkLaunch(wire, observer));
    }

    private <T> Answer<T> call(
        String peer,
        java.util.function.BiConsumer<
                AccountFirstWalkLaunchAuthorizationGrpcService, StreamObserver<T>>
            rpc) {
      var answer = new Answer<T>();
      var service =
          new AccountFirstWalkLaunchAuthorizationGrpcService(
              authority(30_000L), proof.authorizationService(), sources.terms);
      peer(
          peer,
          () -> {
            rpc.accept(service, answer);
            return null;
          });
      return answer;
    }

    void issueUnchecked(OrdinaryFirstWalkLaunchRequest request) {
      peer(
          GAME_SESSION,
          () ->
              proof
                  .authorizationService()
                  .issueFirstWalkLaunch(request, grant.tokenJti(), () -> {}));
    }

    AccountStartSessionOperatorAuthorizationService.IssueRequest loggingIssue(
        StartSessionPostAuthorizationExecutionTuple tuple, OrdinaryFirstWalkLaunchRequest request) {
      return new AccountStartSessionOperatorAuthorizationService.IssueRequest(
          creator.compact(),
          tuple.preAuthorizationTuple().canonicalJson().getBytes(StandardCharsets.UTF_8),
          request.operatorOperationId(),
          1L,
          request.operatorOperationId(),
          1L);
    }

    void acquireWorldParticipation(
        StartSessionPostAuthorizationExecutionTuple tuple, UUID attempt) {
      UUID instance = UUID.randomUUID();
      String input = preparationInput(tuple, instance);
      var acquisition =
          proof.worldParticipationAcquisitionService(request ->
              new Result(
                  request,
                  Instant.ofEpochMilli(System.currentTimeMillis()).plusSeconds(10L),
                  StartSessionAccountRedemptionProjection.fromOriginalTuple(tuple)));
      peer(
          WORKLOADS + "world-management-service",
          () ->
              acquisition.acquire(
                  new AccountStartSessionWorldParticipationAcquisitionService.AcquisitionRequest(
                      tuple.canonicalBytes(),
                      UUID.randomUUID(),
                      attempt,
                      7L,
                      instance,
                      input,
                      DevOperatorAction.sha256(input.getBytes(StandardCharsets.UTF_8)))));
      assertThat(rows("account_start_session_world_participations")).isEqualTo(1);
    }

    void assertOnlyLaunchVersionsAccepted(StartSessionPostAuthorizationExecutionTuple tuple) {
      validateInput(tuple, tuple.canonicalJson());
      for (String changed :
          new String[] {
            tuple
                .canonicalJson()
                .replace("\"tupleSchemaVersion\":\"2\"", "\"tupleSchemaVersion\":\"3\""),
            tuple.canonicalJson().replace(GAME_SESSION, WORKLOADS + "logging-admin-service")
          }) {
        assertThat(changed).isNotEqualTo(tuple.canonicalJson());
        assertThatThrownBy(() -> validateInput(tuple, changed)).isInstanceOf(Exception.class);
      }
    }

    private void validateInput(StartSessionPostAuthorizationExecutionTuple tuple, String bytes) {
      UUID instance = UUID.randomUUID();
      String input = preparationInput(tuple, instance);
      sources.tx(() ->
          sources.dsl.fetch(
              "SELECT account_start_session_world_participation_validate_input"
                  + "(?, ?, ?, ?, ?, ?, ?)",
              input,
              DevOperatorAction.sha256(input.getBytes(StandardCharsets.UTF_8)),
              bytes.getBytes(StandardCharsets.UTF_8),
              NAMESPACE,
              sources.tenant,
              tuple.controlPlaneRequestId(),
              instance));
    }

    int rows(String table) {
      return sources.dsl.fetchOne("SELECT count(*)::INTEGER FROM " + table).get(0, Integer.class);
    }

    private AccountDevOperatorAuthority authority(long lifetimeMillis) {
      // Only the static exact-request codec of the real readback runs; no channel is ever used.
      ManagedChannel unused = NettyChannelBuilder.forAddress("127.0.0.1", 1).usePlaintext().build();
      unused.shutdownNow();
      var codec = new AccountDevOperatorTargetReadback(unused, unused, unused);
      return new AccountDevOperatorAuthority(
          true,
          NAMESPACE,
          sources.dsl,
          creator.actors(),
          sources.fences,
          new AccountDevOperatorAuthority.TargetReadback() {
            @Override
            public void requireExactRequest(
                DevOperatorAction action, byte[] canonicalRequest, byte[] ownerRequest) {
              codec.requireExactRequest(action, canonicalRequest, ownerRequest);
            }

            @Override
            public DevOperatorTerminal readOriginal(
                DevOperatorGrant held, byte[] canonicalRequest, byte[] ownerRequest) {
              if (receipt == null) throw new IllegalStateException("receipt unavailable");
              return new DevOperatorTerminal(
                  held.action(),
                  DevOperatorCustody.Outcome.COMMITTED,
                  AccountDevOperatorTargetReadback.launchReceipt(
                      OrdinaryFirstWalkLaunchRequest.decode(ownerRequest), receipt));
            }
          },
          sources.manager,
          Clock.systemUTC(),
          lifetimeMillis);
    }

    /** Stipulates only the already completed creation; every later guard reads it for real. */
    private String seedCompletedTenant() {
      byte[] payload = "stipulated".getBytes(StandardCharsets.UTF_8);
      String digest = DevOperatorAction.sha256(payload);
      UUID intent = UUID.randomUUID();
      sources.tx(() -> {
        DSLContext dsl = sources.dsl;
        dsl.execute("SET LOCAL session_replication_role = replica");
        insert(
            dsl,
            "account_tenant_creation_original_intents",
            row -> {
              row.put("request_id", intent);
              row.put("creation_operation_id", creationOperation);
              row.put("game_design_creation_request_id", UUID.randomUUID());
              row.put("initiating_account_uuid", sources.account.getAccountUuid());
              row.put("target_namespace", NAMESPACE);
              row.put("source_game_tenant_key", UUID.randomUUID().toString());
              row.put("name", "Two rooms");
              row.put("recent_reauthentication_evidence_id", UUID.randomUUID());
              row.put("creator_party_id", UUID.randomUUID());
              row.put("consent_operation_id", UUID.randomUUID());
              row.put("consent_statement_version", 1);
              row.put("affirmative_consent", true);
              row.put("game_design_request_digest", digest);
              row.put("request_payload", payload);
              row.put("request_digest", digest);
            });
        insert(
            dsl,
            "account_dev_nonpaid_tenant_creation_completions",
            row -> {
              row.put("creation_operation_id", creationOperation);
              row.put("intent_request_id", intent);
              row.put("tenant_uuid", sources.tenant);
              row.put("policy_operation_id", UUID.randomUUID());
              row.put("policy_version", "dev-nonpaid-tenant/v1");
              row.put("max_active_sessions", 2L);
              row.put("max_concurrent_game_instances", 1L);
              row.put("max_storage_bytes", 1_048_576L);
              row.put("maximum_refusals", 2);
              row.put("terminal_payload", payload);
              row.put("terminal_digest", digest);
              row.put("result_payload", payload);
              row.put("result_digest", digest);
              row.put("audit_event_id", UUID.randomUUID());
              row.put("valid_before", java.sql.Timestamp.from(Instant.now().plusSeconds(300L)));
            });
        return null;
      });
      return digest;
    }
  }

  private static void insert(DSLContext dsl, String table, Consumer<Map<String, Object>> populate) {
    var row = new java.util.LinkedHashMap<String, Object>();
    populate.accept(row);
    dsl.execute(
        "INSERT INTO "
            + table
            + " ("
            + String.join(", ", row.keySet())
            + ") VALUES ("
            + "?, ".repeat(row.size() - 1)
            + "?)",
        row.values().toArray());
  }

  private static ReadFirstWalkLaunchReceiptResponse receipt(
      OrdinaryFirstWalkLaunchRequest request, String requestDigest) {
    var result =
        new OrdinaryFirstWalkLaunchResult(
            request.operatorOperationId(),
            request.controlPlaneRequestId(),
            requestDigest,
            DIGEST,
            UUID.randomUUID(),
            UUID.randomUUID(),
            1L,
            DIGEST,
            UUID.randomUUID(),
            DIGEST,
            UUID.randomUUID(),
            DIGEST);
    return ReadFirstWalkLaunchReceiptResponse.newBuilder()
        .setSchemaVersion(1)
        .setOperatorOperationId(request.operatorOperationId().toString())
        .setCanonicalLaunchReceipt(ByteString.copyFrom(result.canonicalBytes()))
        .build();
  }

  private static AccountStartSessionOperatorAuthorizationService.RedeemRequest redemption(
      StartSessionPostAuthorizationExecutionTuple tuple, String reference, UUID attempt) {
    return new AccountStartSessionOperatorAuthorizationService.RedeemRequest(
        tuple.preAuthorizationTuple().canonicalJson().getBytes(StandardCharsets.UTF_8),
        reference,
        tuple.authorizationReferenceFingerprint(),
        tuple.reservationOwnerId(),
        tuple.reservationClaimFence(),
        attempt,
        7L);
  }

  private static StartSessionOperatorAction loggingAction(OrdinaryFirstWalkLaunchRequest request) {
    var launch = request.startSessionAction();
    return new StartSessionOperatorAction(
        StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_ID,
        StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_VERSION,
        launch.scope(),
        launch.target(),
        StartSessionOperatorAction.ExpectedVersion.ABSENT,
        new StartSessionOperatorAction.Mutation(StartSessionOperatorAction.ClientIp.absent()),
        "ordinary Logging issuance beside a launch");
  }

  private static String preparationInput(
      StartSessionPostAuthorizationExecutionTuple tuple, UUID instance) {
    var identity = new HashMap<String, Object>();
    identity.put("targetNamespace", NAMESPACE);
    identity.put(
        "canonicalTenantId", tuple.preAuthorizationTuple().action().scope().tenantId().toString());
    identity.put("controlPlaneRequestId", tuple.controlPlaneRequestId());
    identity.put("worldSlug", "two-rooms");
    var binding = Map.copyOf(identity);
    identity.put("canonicalGameInstanceId", instance.toString());
    var evidence = new HashMap<>(identity);
    evidence.put("descriptorJson", "{\"gameTemplateId\":42}");
    return JSON.writeValueAsString(
        Map.of(
            "schemaVersion",
            1,
            "identity",
            identity,
            "gameSessionReadRequest",
            identity,
            "gameSessionReadEvidence",
            evidence,
            "launchBinding",
            binding));
  }

  private AccountControlUiOriginalOrderFixture controlUi() throws Exception {
    return new AccountControlUiOriginalOrderFixture(
        postgres.getJdbcUrl(),
        postgres.getUsername(),
        postgres.getPassword(),
        redis.getHost(),
        redis.getMappedPort(6379),
        temporary);
  }

  private static <T> T peer(String uri, java.util.concurrent.Callable<T> action) {
    try (var ignored = AccountControlUiOwnerSourcesFixture.withPeer(uri)) {
      return action.call();
    } catch (RuntimeException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static GenericContainer<?> redis(String... extra) {
    var command = new java.util.ArrayList<String>();
    command.addAll(
        java.util.List.of(
            "redis-server",
            "--bind",
            "0.0.0.0",
            "--protected-mode",
            "no",
            "--appendonly",
            "yes",
            "--appendfsync",
            "always"));
    command.addAll(java.util.List.of(extra));
    return new GenericContainer<>(TestContainerImages.redis())
        .withNetwork(NETWORK)
        .withExposedPorts(6379)
        .withCommand(command.toArray(String[]::new));
  }

  private static final class Answer<T> implements StreamObserver<T> {
    private T value;
    private Throwable error;

    @Override
    public void onNext(T next) {
      value = next;
    }

    @Override
    public void onError(Throwable failure) {
      error = failure;
    }

    @Override
    public void onCompleted() {
      // The value is already retained.
    }

    T value() {
      if (error != null) throw new AssertionError("unexpected refusal", error);
      return value;
    }

    Status.Code refused() {
      assertThat(value).isNull();
      return Status.fromThrowable(error).getCode();
    }
  }
}
