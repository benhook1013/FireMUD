package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.account.v1.AuthorizeFirstWalkLaunchRequest;
import net.firedevops.firemud.account.v1.AuthorizeFirstWalkLaunchResponse;
import net.firedevops.firemud.account.v1.SettleFirstWalkLaunchRequest;
import net.firedevops.firemud.account.v1.SettleFirstWalkLaunchResponse;
import net.firedevops.firemud.common.account.startsession.StartSessionAccountRedemptionProjection;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRefusal;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.common.gamesession.OriginalStartSessionCurrentAttemptEvidence.Result;
import net.firedevops.firemud.common.operator.StartSessionOperatorAction;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.gamesession.v1.ReadFirstWalkLaunchReceiptResponse;
import net.firedevops.firemud.test.TestContainerImages;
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

  @Test
  void theSweepEndsAnUnusedLaunchOnlyByGameSessionsExactRefusalAndASettledOneByItsReceipt()
      throws Exception {
    try (var controlUi = controlUi()) {
      var launch = new Launch(controlUi, NAMESPACE);
      var unused = launch.request();
      launch.claim(unused, 30_000L);
      var grant = launch.grant;
      var sweeper =
          launch.proof.launchAuthority(
              30_000L,
              () -> launch.receipt,
              Clock.offset(Clock.systemUTC(), Duration.ofSeconds(90)));
      var start = new UUID(0L, 0L);

      // No answer, another grant's refusal, or both results at once keeps the hold.
      sweeper.settleExpired(start, 32);
      var exact =
          new OrdinaryFirstWalkLaunchRefusal(
              unused.operatorOperationId(),
              unused.digest(),
              grant.digest(),
              grant.validBeforeEpochMillis());
      launch.receipt =
          refusal(
              new OrdinaryFirstWalkLaunchRefusal(
                  unused.operatorOperationId(), unused.digest(), DIGEST, 1L));
      sweeper.settleExpired(start, 32);
      launch.receipt =
          receipt(unused, unused.digest()).toBuilder()
              .setCanonicalRefusal(ByteString.copyFrom(exact.canonicalBytes()))
              .build();
      sweeper.settleExpired(start, 32);
      assertThat(launch.rows("account_dev_operator_settlements")).isZero();
      assertThatThrownBy(() -> launch.sources.tx(launch.sources::changeRoleToAdmin))
          .hasStackTraceContaining("source custody remains unsettled");

      launch.receipt = refusal(exact);
      sweeper.settleExpired(start, 32);
      assertThat(
              launch
                  .sources
                  .dsl
                  .fetchSingle("SELECT outcome FROM account_dev_operator_settlements")
                  .get(0, String.class))
          .isEqualTo("NOT_APPLIED");
      assertThat(launch.refusal(GAME_SESSION, unused.operatorOperationId()))
          .isEqualTo(Status.Code.UNAVAILABLE);
      assertThatThrownBy(() -> launch.issueUnchecked(unused))
          .hasStackTraceContaining("exact current creator operation");

      // A finished launch whose settlement was lost is settled as committed, never refused.
      var finished = launch.request();
      launch.claim(finished, 30_000L);
      launch.receipt = receipt(finished, finished.digest());
      sweeper.settleExpired(start, 32);
      assertThat(
              launch
                  .sources
                  .dsl
                  .fetchSingle(
                      "SELECT outcome FROM account_dev_operator_settlements"
                          + " WHERE operator_operation_id = ?",
                      finished.operatorOperationId())
                  .get(0, String.class))
          .isEqualTo("COMMITTED");
      assertThat(launch.sources.tx(launch.sources::changeRoleToAdmin).getRole()).isEqualTo("admin");
    }
  }

  private static ReadFirstWalkLaunchReceiptResponse refusal(
      OrdinaryFirstWalkLaunchRefusal refusal) {
    return ReadFirstWalkLaunchReceiptResponse.newBuilder()
        .setSchemaVersion(1)
        .setOperatorOperationId(refusal.operatorOperationId().toString())
        .setCanonicalRefusal(ByteString.copyFrom(refusal.canonicalBytes()))
        .build();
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
      creationReceipt = proof.seedCompletedTenant(creationOperation);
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
      return sources
          .dsl
          .fetchSingle("SELECT count(*)::INTEGER FROM " + table)
          .get(0, Integer.class);
    }

    private AccountDevOperatorAuthority authority(long lifetimeMillis) {
      return proof.launchAuthority(lifetimeMillis, () -> receipt);
    }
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
    @SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "The observer keeps the exact transport failure for assertions.")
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
