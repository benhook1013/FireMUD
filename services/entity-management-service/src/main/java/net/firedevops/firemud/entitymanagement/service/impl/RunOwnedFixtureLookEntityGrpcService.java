package net.firedevops.firemud.entitymanagement.service.impl;

import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.GrpcWorkloadOnlyGuard;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureImmutableFileReader;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptService;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureActorReceiptRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureActorReceiptResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundResponse;
import net.firedevops.firemud.entitymanagement.v1.RunOwnedFixtureLookEntityServiceGrpc;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.service.GrpcService;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Entity-owned ground absence for the exact fresh fixture. Populated scopes require canonical
 * Entity ownership and are held. The receipt and fixed run capability qualify the scope, and the
 * actual holder tables establish absence.
 */
@GrpcService
@ConditionalOnExpression(
    "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:false}"
        + " and ${firemud.pre-v1.gate-waivers.enabled:false}")
public final class RunOwnedFixtureLookEntityGrpcService
    extends RunOwnedFixtureLookEntityServiceGrpc.RunOwnedFixtureLookEntityServiceImplBase {
  private static final int MAX_FIXTURE_FILE_BYTES = 16 * 1024;
  private static final String GROUND_SOURCE_EXISTS =
      "SELECT EXISTS (SELECT 1 FROM room_ground_inventory WHERE game_instance_id = ?"
          + " UNION ALL SELECT 1 FROM container_instances WHERE game_instance_id = ?"
          + " UNION ALL SELECT 1 FROM item_instances WHERE game_instance_id = ?"
          + " UNION ALL SELECT 1 FROM item_stacks WHERE game_instance_id = ?)";

  // The dedicated installed database has no other fixture. Rows with unresolved or
  // indirect holder identities also prevent an empty-ground result.
  private static final String INSTALLED_GROUND_SOURCE_EXISTS =
      "SELECT EXISTS (SELECT 1 FROM room_ground_inventory"
          + " UNION ALL SELECT 1 FROM container_instances"
          + " UNION ALL SELECT 1 FROM item_instances"
          + " UNION ALL SELECT 1 FROM item_stacks)";

  private final String installedGameLogicLeaf;
  private final PreseededActorAssignmentReceiptService installedReceipts;
  private final DSLContext dsl;
  private final TransactionTemplate transaction;
  private final String namespace;
  private final String runId;
  private final String composeProject;
  private final Path capabilityPath;
  private final Path receiptPath;

  @Autowired
  public RunOwnedFixtureLookEntityGrpcService(
      DSLContext dsl,
      @Qualifier("transactionManager") PlatformTransactionManager transactions,
      Environment environment,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId,
      @Value("${FIREMUD_SMOKE_COMPOSE_PROJECT_NAME:}") String composeProject,
      @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH:}") String capabilityPath,
      @Value("${FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_PATH:}") String receiptPath) {
    this(
        dsl,
        transactions,
        namespace,
        runId,
        composeProject,
        capabilityPath,
        receiptPath,
        null,
        null);
    if (!PreV1GateWaivers.from(environment).enabled()) {
      throw new IllegalArgumentException("Pre-v1 waiver is required for Compose fixture LOOK");
    }
  }

  public static RunOwnedFixtureLookEntityGrpcService installed(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      String namespace,
      String runId,
      String capabilityPath,
      String receiptPath,
      String gameLogicLeaf,
      PreseededActorAssignmentReceiptService receipts) {
    if (!"dev".equals(namespace) || !gameLogicLeaf.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException("Installed Entity LOOK requires the exact dev peer");
    }
    return new RunOwnedFixtureLookEntityGrpcService(
        dsl,
        transactions,
        namespace,
        runId,
        runId,
        capabilityPath,
        receiptPath,
        gameLogicLeaf,
        java.util.Objects.requireNonNull(receipts));
  }

  private RunOwnedFixtureLookEntityGrpcService(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      String namespace,
      String runId,
      String composeProject,
      String capabilityPath,
      String receiptPath,
      String installedGameLogicLeaf,
      PreseededActorAssignmentReceiptService installedReceipts) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)
        || runId.isBlank()
        || composeProject.isBlank()) {
      throw new IllegalArgumentException("A run-owned fixture Entity scope is required");
    }
    this.installedGameLogicLeaf = installedGameLogicLeaf;
    this.installedReceipts = installedReceipts;
    this.dsl = dsl;
    transaction = new TransactionTemplate(transactions);
    transaction.setReadOnly(true);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    transaction.setTimeout(2);
    this.namespace = namespace;
    this.runId = runId;
    this.composeProject = composeProject;
    this.capabilityPath = Path.of(capabilityPath);
    this.receiptPath = Path.of(receiptPath);
  }

  @Override
  public void readRunOwnedFixtureGround(
      ReadRunOwnedFixtureGroundRequest request,
      StreamObserver<ReadRunOwnedFixtureGroundResponse> observer) {
    var refusal =
        GrpcWorkloadOnlyGuard.refusal(GrpcPeerIdentity.current(), "game-logic-service", namespace);
    if (refusal.isPresent()) {
      observer.onError(refusal.get().asRuntimeException());
      return;
    }
    var peerCertificate = GrpcPeerCertificateEvidence.current();
    if (installedGameLogicLeaf != null
        && (peerCertificate == null
            || !installedGameLogicLeaf.equals(peerCertificate.leafSha256()))) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    final WorldRunOwnedFixtureLifecycleEvidence world;
    var room = request.getRoom();
    try {
      if (!request.hasRoom()
          || !request.getUnknownFields().asMap().isEmpty()
          || !room.getUnknownFields().asMap().isEmpty()
          || !room.getRoomInstanceId().matches("R-[1-9][0-9]{0,18}")) {
        throw new IllegalArgumentException("An exact fixture room is required");
      }
      world =
          WorldRunOwnedFixtureLifecycleEvidence.fromStored(
              request.getWorldFixtureLifecycle().toByteArray());
      if (!world.request().canonicalTenantId().toString().equals(room.getTenantId())
          || !world.request().canonicalGameInstanceId().toString().equals(room.getGameInstanceId())
          || !world.request().targetNamespace().equals(namespace)
          || !"ACTIVE".equals(world.lifecycleStatus())) {
        throw new IllegalArgumentException("The fixture room differs from the current World scope");
      }
    } catch (IllegalArgumentException invalid) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    }
    try {
      boolean installed = installedGameLogicLeaf != null;
      byte[] capability = readFixtureFile(capabilityPath);
      byte[] receipt = readFixtureFile(receiptPath);
      var verified = readFixture(capability, receipt);
      if (!verified
              .creationEvidence()
              .canonicalTenantId()
              .equals(world.request().canonicalTenantId())
          || !verified
              .fixturePolicySeal()
              .evidenceDigest()
              .equals(world.fixtureProvenanceDigest())) {
        observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
        return;
      }
      // The instance UUID is globally unique. Inspect every actual holder family at that UUID
      // without adopting a numeric tenant or guessing the ownership of any populated row.
      String game = room.getGameInstanceId();
      Boolean populated =
          transaction.execute(status -> {
            dsl.execute("SET LOCAL statement_timeout = '1000ms'");
            return installed
                ? (Boolean) dsl.fetchValue(INSTALLED_GROUND_SOURCE_EXISTS)
                : groundSourceExists(dsl, game);
          });
      if (!Boolean.FALSE.equals(populated)
          || (installed
              ? !Arrays.equals(capability, readFixtureFile(capabilityPath))
                  || !Arrays.equals(receipt, readFixtureFile(receiptPath))
              : !verified
                  .fixturePolicySeal()
                  .equals(
                      readFixture(readFixtureFile(capabilityPath), readFixtureFile(receiptPath))
                          .fixturePolicySeal()))) {
        observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());
        return;
      }
    } catch (IOException | RuntimeException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }
    observer.onNext(
        ReadRunOwnedFixtureGroundResponse.newBuilder()
            .setRoom(room)
            .setEntitySnapshotId(
                room.getTenantId()
                    + ":"
                    + room.getGameInstanceId()
                    + ":"
                    + room.getRoomInstanceId())
            .setEmptyGroundVerified(true)
            .build());
    observer.onCompleted();
  }

  @Override
  public void readRunOwnedFixtureActorReceipt(
      ReadRunOwnedFixtureActorReceiptRequest wire,
      StreamObserver<ReadRunOwnedFixtureActorReceiptResponse> observer) {
    var refusal =
        GrpcWorkloadOnlyGuard.refusal(GrpcPeerIdentity.current(), "game-logic-service", namespace);
    if (refusal.isPresent()) {
      observer.onError(refusal.get().asRuntimeException());
      return;
    }
    var certificate = GrpcPeerCertificateEvidence.current();
    if (installedReceipts == null
        || certificate == null
        || !installedGameLogicLeaf.equals(certificate.leafSha256())) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    final PreseededActorAssignmentGrpcCodec.ReceiptReadRequest selector;
    final ReadPreseededActorAssignmentReceiptRequest request;
    try {
      if (wire.getSerializedSize() > 2048 || !wire.getUnknownFields().asMap().isEmpty()) {
        throw new IllegalArgumentException("An exact installed fixture receipt is required");
      }
      request =
          ReadPreseededActorAssignmentReceiptRequest.parseFrom(wire.getCanonicalReceiptSelector());
      if (!request.toByteString().equals(wire.getCanonicalReceiptSelector())
          || request.getSchemaVersion() != 2
          || !request.hasExpectedTarget()
          || !request.getExpectedTarget().hasFixturePolicySeal()) {
        throw new IllegalArgumentException("An exact installed fixture receipt is required");
      }
      selector = PreseededActorAssignmentGrpcCodec.fromReceiptReadRequest(request);
    } catch (IllegalArgumentException | InvalidProtocolBufferException invalid) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    }
    final ReadPreseededActorAssignmentReceiptResponse response;
    try {
      byte[] capability = readFixtureFile(capabilityPath);
      byte[] source = readFixtureFile(receiptPath);
      var fixture = readFixture(capability, source);
      var target = request.getExpectedTarget();
      if (!fixture
              .creationEvidence()
              .canonicalTenantId()
              .toString()
              .equals(target.getCanonicalTenantUuid())
          || !fixture
              .fixturePolicySeal()
              .operationId()
              .toString()
              .equals(target.getFixturePolicySeal().getOperationUuid())
          || !fixture
              .fixturePolicySeal()
              .evidenceDigest()
              .equals(target.getFixturePolicySeal().getEvidenceDigest())) {
        observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
        return;
      }
      // The original receipt owner checks the committed assignment and live
      // actor identity, including OWNER_RESOLVED and no quarantine reason.
      var retained = installedReceipts.read(selector.receiptRequest());
      if (retained.isEmpty()
          || !Arrays.equals(capability, readFixtureFile(capabilityPath))
          || !Arrays.equals(source, readFixtureFile(receiptPath))) {
        observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());
        return;
      }
      response =
          PreseededActorAssignmentGrpcCodec.toReceiptReadResponse(selector, retained.orElseThrow());
    } catch (IOException | RuntimeException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }
    observer.onNext(
        ReadRunOwnedFixtureActorReceiptResponse.newBuilder()
            .setCanonicalReceipt(response.toByteString())
            .build());
    observer.onCompleted();
  }

  /** Whether any item, stack or container exists in one game instance, whoever owns it. */
  static Boolean groundSourceExists(DSLContext dsl, String gameInstanceId) {
    return (Boolean)
        dsl.fetchValue(
            GROUND_SOURCE_EXISTS, gameInstanceId, gameInstanceId, gameInstanceId, gameInstanceId);
  }

  private RunOwnedInitialAdmissionFixtureWireCodec.SourceReceipt readFixture(
      byte[] capabilityBytes, byte[] receiptBytes) {
    var capability = RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(capabilityBytes);
    if (!runId.equals(capability.runId())
        || !composeProject.equals(capability.composeProjectName())) {
      throw new IllegalStateException("Fixture capability does not belong to this run");
    }
    return RunOwnedInitialAdmissionFixtureWireCodec.parseSourceReceipt(receiptBytes, capability);
  }

  private byte[] readFixtureFile(Path path) throws IOException {
    if (installedGameLogicLeaf != null) {
      return RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
          path,
          MAX_FIXTURE_FILE_BYTES,
          () -> new IllegalStateException("Installed fixture source is unavailable"));
    }
    try (var input = Files.newInputStream(path)) {
      byte[] bytes = input.readNBytes(MAX_FIXTURE_FILE_BYTES + 1);
      if (bytes.length > MAX_FIXTURE_FILE_BYTES) {
        throw new IllegalStateException("Fixture source exceeds its wire bound");
      }
      return bytes;
    }
  }
}
