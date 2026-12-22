package net.firedevops.firemud.common.world;

import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedGrpcMtlsPolicy;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureStartRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureStartRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadWorldCanonicalInstanceLifecycleResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInstanceLifecycleReadServiceGrpc;

/** Explicit mTLS client for the exact World canonical instance lifecycle read. */
public final class WorldCanonicalInstanceLifecycleClient
    extends AbstractReloadingBlockingGrpcClient<
        WorldCanonicalInstanceLifecycleReadServiceGrpc
            .WorldCanonicalInstanceLifecycleReadServiceBlockingStub> {
  private static final long CALL_DEADLINE_SECONDS = 5L;
  private static final UUID NIL_UUID = new UUID(0, 0);

  private final String workloadNamespace;
  private static final String UNAVAILABLE =
      "World canonical lifecycle client is not initialized and available";

  public WorldCanonicalInstanceLifecycleClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProperties,
      GrpcChannelFactory channelFactory,
      String workloadNamespace) {
    super(
        endpoints,
        requireFileBackedMtls(tlsProperties),
        channelFactory,
        WorldCanonicalInstanceLifecycleClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(workloadNamespace)) {
      throw new IllegalArgumentException("Workload namespace must be one canonical DNS label");
    }
    this.workloadNamespace = workloadNamespace;
  }

  /** Initializes only when the owning Game Session service explicitly starts this client. */
  public void init() throws SSLException, IOException {
    initOnce("World canonical lifecycle client is closed", UNAVAILABLE);
  }

  /** Reads and validates World-owned lifecycle evidence for this exact canonical request. */
  public WorldCanonicalInstanceLifecycleEvidence read(
      WorldCanonicalInstanceLifecycleEvidence.Request request) {
    return read(request, null);
  }

  /** Reads the exact lifecycle owner evidence within the receiving operation's deadline. */
  public WorldCanonicalInstanceLifecycleEvidence read(
      WorldCanonicalInstanceLifecycleEvidence.Request request, Deadline operationDeadline) {
    var response = readWireResponse(request, operationDeadline);
    try {
      return WorldCanonicalInstanceLifecycleGrpcCodec.fromResponse(request, response);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalStateException(
          "World returned invalid canonical instance lifecycle evidence", invalid);
    }
  }

  /** Reads the exact run-owned fixture lifecycle, whose request carries its provenance digest. */
  public WorldRunOwnedFixtureLifecycleEvidence readRunOwnedFixture(
      WorldCanonicalInstanceLifecycleEvidence.Request request, Deadline operationDeadline) {
    var response = readWireResponse(request, operationDeadline);
    try {
      return WorldCanonicalInstanceLifecycleGrpcCodec.fromFixtureResponse(request, response);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalStateException(
          "World returned invalid run-owned fixture lifecycle evidence", invalid);
    }
  }

  private ReadWorldCanonicalInstanceLifecycleResponse readWireResponse(
      WorldCanonicalInstanceLifecycleEvidence.Request request, Deadline operationDeadline) {
    Objects.requireNonNull(request, "request");
    if (!workloadNamespace.equals(request.targetNamespace())) {
      throw new IllegalArgumentException(
          "World canonical lifecycle request must use the configured workload namespace");
    }
    var wireRequest = WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(request);
    return withPublishedInitializedStub(
        UNAVAILABLE,
        stub -> {
          var timedStub =
              operationDeadline == null
                  ? stub.withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
                  : stub.withDeadline(
                      operationDeadline.minimum(
                          Deadline.after(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)));
          return timedStub.readWorldCanonicalInstanceLifecycle(wireRequest);
        });
  }

  /** Reads the World-owned first room and same-snapshot lifecycle of an exact ACTIVE fixture. */
  public FixtureStartRoom readRunOwnedFixtureStartRoom(
      WorldCanonicalInstanceLifecycleEvidence.Request request) {
    var response = readFixtureStartRoomWire(request, null, null);
    try {
      if (response.hasRegion()) {
        throw new IllegalArgumentException(
            "World fixture start room returned an unsolicited region");
      }
      return fixtureStartRoom(request, response);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalStateException(
          "World returned invalid fixture start room evidence", invalid);
    }
  }

  /** Independently reads the actual starter-room region at the exact ACTIVE fixture epoch. */
  public FixtureStartRegion readRunOwnedFixtureStartRegion(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      long expectedLifecycleEpoch,
      Deadline operationDeadline) {
    if (expectedLifecycleEpoch <= 0) {
      throw new IllegalArgumentException("Expected fixture lifecycle epoch must be positive");
    }
    var response = readFixtureStartRoomWire(request, expectedLifecycleEpoch, operationDeadline);
    try {
      var room = fixtureStartRoom(request, response);
      var region = response.getRegion();
      if (room.lifecycle().lifecycleEpoch() != expectedLifecycleEpoch
          || !response.hasRegion()
          || !region.getUnknownFields().asMap().isEmpty()) {
        throw new IllegalArgumentException("World fixture starter region is stale or incomplete");
      }
      return new FixtureStartRegion(
          room.lifecycle(),
          region.getPrivateWorldInstanceKey(),
          Long.parseLong(room.roomKey().substring(2)),
          canonicalUuid(region.getRoomTemplateUuid()),
          canonicalUuid(region.getCanonicalRegionInstanceUuid()),
          canonicalUuid(region.getOperationalRegionUuid()));
    } catch (IllegalArgumentException invalid) {
      throw new IllegalStateException(
          "World returned invalid fixture starter region evidence", invalid);
    }
  }

  private ReadRunOwnedFixtureStartRoomResponse readFixtureStartRoomWire(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      Long expectedLifecycleEpoch,
      Deadline operationDeadline) {
    Objects.requireNonNull(request, "request");
    if (!workloadNamespace.equals(request.targetNamespace())) {
      throw new IllegalArgumentException(
          "World canonical lifecycle request must use the configured workload namespace");
    }
    var wire =
        ReadRunOwnedFixtureStartRoomRequest.newBuilder()
            .setLifecycle(WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(request));
    if (expectedLifecycleEpoch != null) {
      wire.setExpectedRegionLifecycleEpoch(expectedLifecycleEpoch);
    }
    return withPublishedInitializedStub(
        UNAVAILABLE,
        stub -> {
          var callDeadline = Deadline.after(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS);
          return stub.withDeadline(
                  operationDeadline == null
                      ? callDeadline
                      : operationDeadline.minimum(callDeadline))
              .readRunOwnedFixtureStartRoom(wire.build());
        });
  }

  private static FixtureStartRoom fixtureStartRoom(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      ReadRunOwnedFixtureStartRoomResponse response) {
    if (!response.hasLifecycle() || !response.getUnknownFields().asMap().isEmpty()) {
      throw new IllegalArgumentException("World fixture start room has no exact lifecycle");
    }
    return new FixtureStartRoom(
        WorldCanonicalInstanceLifecycleGrpcCodec.fromFixtureResponse(
            request, response.getLifecycle()),
        response.getRoomInstanceKey());
  }

  private static UUID canonicalUuid(String value) {
    UUID parsed = UUID.fromString(value);
    if (!parsed.toString().equals(value) || parsed.equals(NIL_UUID)) {
      throw new IllegalArgumentException(
          "World fixture starter region requires canonical nonnil UUIDs");
    }
    return parsed;
  }

  public record FixtureStartRegion(
      WorldRunOwnedFixtureLifecycleEvidence lifecycle,
      long worldInstanceId,
      long runtimeRoomInstanceId,
      UUID roomTemplateId,
      UUID canonicalRegionId,
      UUID operationalRegionId) {
    public FixtureStartRegion {
      Objects.requireNonNull(lifecycle, "lifecycle");
      Objects.requireNonNull(roomTemplateId, "roomTemplateId");
      Objects.requireNonNull(canonicalRegionId, "canonicalRegionId");
      Objects.requireNonNull(operationalRegionId, "operationalRegionId");
      if (!"ACTIVE".equals(lifecycle.lifecycleStatus())
          || worldInstanceId <= 0
          || runtimeRoomInstanceId <= 0
          || NIL_UUID.equals(roomTemplateId)
          || NIL_UUID.equals(canonicalRegionId)
          || NIL_UUID.equals(operationalRegionId)
          || canonicalRegionId.equals(operationalRegionId)) {
        throw new IllegalArgumentException(
            "World fixture starter region has invalid owner identities");
      }
    }
  }

  public record FixtureStartRoom(WorldRunOwnedFixtureLifecycleEvidence lifecycle, String roomKey) {
    public FixtureStartRoom {
      Objects.requireNonNull(lifecycle, "lifecycle");
      if (!"ACTIVE".equals(lifecycle.lifecycleStatus())
          || roomKey == null
          || !roomKey.matches("R-[1-9][0-9]{0,18}")) {
        throw new IllegalArgumentException("World fixture start room evidence is unavailable");
      }
    }
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getWorldManagementService();
  }

  @Override
  protected String defaultTarget() {
    return "world-management-service:6565";
  }

  @Override
  protected WorldCanonicalInstanceLifecycleReadServiceGrpc
          .WorldCanonicalInstanceLifecycleReadServiceBlockingStub
      buildStub(ManagedChannel channel) {
    String expectedPeerUri =
        "spiffe://firemud/ns/" + workloadNamespace + "/sa/world-management-service";
    return WorldCanonicalInstanceLifecycleReadServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(expectedPeerUri))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(expectedPeerUri))
        .withCompression("gzip");
  }

  private static CommonGrpcClientProperties requireFileBackedMtls(
      CommonGrpcClientProperties tlsProperties) {
    return FileBackedGrpcMtlsPolicy.require(
        tlsProperties,
        "World canonical lifecycle read",
        "World canonical lifecycle read requires workload mTLS",
        "World canonical lifecycle read requires workload mTLS");
  }
}
