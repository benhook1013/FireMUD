package net.firedevops.firemud.entitymanagement.service.impl;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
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
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundResponse;
import net.firedevops.firemud.entitymanagement.v1.RunOwnedFixtureLookEntityServiceGrpc;
import org.jooq.DSLContext;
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
  private final DSLContext dsl;
  private final TransactionTemplate transaction;
  private final String namespace;
  private final String runId;
  private final String composeProject;
  private final Path capabilityPath;
  private final Path receiptPath;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Reads fixture ground state through the shared jOOQ context.")
  public RunOwnedFixtureLookEntityGrpcService(
      DSLContext dsl,
      @Qualifier("transactionManager") PlatformTransactionManager transactions,
      Environment environment,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId,
      @Value("${FIREMUD_SMOKE_COMPOSE_PROJECT_NAME:}") String composeProject,
      @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH:}") String capabilityPath,
      @Value("${FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_PATH:}") String receiptPath) {
    this(dsl, transactions, namespace, runId, composeProject, capabilityPath, receiptPath, null);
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
      String gameLogicLeaf) {
    if (!"dev".equals(namespace) || !gameLogicLeaf.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException("Installed Entity LOOK requires the exact dev peer");
    }
    return new RunOwnedFixtureLookEntityGrpcService(
        dsl, transactions, namespace, runId, runId, capabilityPath, receiptPath, gameLogicLeaf);
  }

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Reads fixture ground state through the shared jOOQ context.")
  private RunOwnedFixtureLookEntityGrpcService(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      String namespace,
      String runId,
      String composeProject,
      String capabilityPath,
      String receiptPath,
      String installedGameLogicLeaf) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)
        || runId.isBlank()
        || composeProject.isBlank()) {
      throw new IllegalArgumentException("A run-owned fixture Entity scope is required");
    }
    this.installedGameLogicLeaf = installedGameLogicLeaf;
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
                : (Boolean) dsl.fetchValue(GROUND_SOURCE_EXISTS, game, game, game, game);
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
