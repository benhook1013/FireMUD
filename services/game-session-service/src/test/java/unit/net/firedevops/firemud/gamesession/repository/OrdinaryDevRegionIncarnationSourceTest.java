package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.common.world.FirstWalkIssuerCohortSourceCodec;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionIncarnationSource.RegionScope;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class OrdinaryDevRegionIncarnationSourceTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  void aStoppedAndUpdatedRedisWithItsStorageIntactKeepsTheIncarnation() throws Exception {
    var scope = scope();
    var first = OrdinaryDevRegionIncarnationSource.evidence(scope, registered(1, root -> {}));
    var again =
        OrdinaryDevRegionIncarnationSource.evidence(
            scope,
            registered(
                2,
                root -> {
                  root.withObject("/gameSession").put("podUid", UUID.randomUUID().toString());
                  for (String member : List.of("redis-coord", "redis-coord-replica")) {
                    root.withObject("/redis/" + member)
                        .put("deploymentGeneration", 9)
                        .put("aclDigest", "sha256:" + "8".repeat(64))
                        .put("runId", (member.equals("redis-coord") ? "e" : "f").repeat(40))
                        .put(
                            "containerId",
                            "containerd://" + (member.equals("redis-coord") ? "e" : "f").repeat(64))
                        .put("podUid", UUID.randomUUID().toString())
                        .put("aofDigest", "sha256:" + "9".repeat(64));
                  }
                }));
    assertThat(again.canonicalBytes()).isEqualTo(first.canonicalBytes());
    assertThat(first.timelineInitializationQualification().matches(scope, first.digest())).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "pvUid",
        "pvcUid",
        "storageDirectoryIdentity",
        "aofDirectoryIdentity",
        "configDigest",
        "coordOpsRoAclDigest",
        "imageDigest",
        "deploymentUid",
        "nodeUid"
      })
  void anotherStoreOrSetupChangesTheIncarnation(String field) throws Exception {
    var scope = scope();
    var first = OrdinaryDevRegionIncarnationSource.evidence(scope, registered(1, root -> {}));
    for (String member : List.of("redis-coord", "redis-coord-replica")) {
      var changed =
          OrdinaryDevRegionIncarnationSource.evidence(
              scope,
              registered(
                  2,
                  root ->
                      root.withObject("/redis/" + member)
                          .put(
                              field,
                              field.endsWith("Digest")
                                  ? "sha256:" + "9".repeat(64)
                                  : field.endsWith("Identity")
                                      ? "9:999"
                                      : UUID.randomUUID().toString())));
      assertThat(changed.digest()).as(member).isNotEqualTo(first.digest());
    }
  }

  @Test
  void refusesRevokedRegistrationAndWorkLeftByAnEarlierProcess() {
    var openMove = new AtomicBoolean(true);
    var revoked = new AtomicBoolean();
    var dsl =
        DSL.using(
            new MockConnection(context -> {
              var create = DSL.using(SQLDialect.POSTGRES);
              var field = DSL.field("one", Integer.class);
              var rows = create.newResult(field);
              if (openMove.get()) rows.add(create.newRecord(field).values(1));
              return new MockResult[] {new MockResult(rows.size(), rows)};
            }),
            SQLDialect.POSTGRES);
    var source =
        new OrdinaryDevRegionIncarnationSource(
            deadline -> {
              if (revoked.get()) {
                throw io.grpc.Status.FAILED_PRECONDITION.asRuntimeException();
              }
              return registered(1, root -> {});
            },
            dsl);
    var scope = scope();
    assertThatThrownBy(() -> source.readCurrent(scope)).isInstanceOf(IllegalStateException.class);
    openMove.set(false);
    var first = source.readCurrent(scope);
    // This process's own open MOVE does not change what it already qualified.
    openMove.set(true);
    assertThat(source.readCurrent(scope).canonicalBytes()).isEqualTo(first.canonicalBytes());
    assertThatThrownBy(() -> source.readCurrent(scope())).isInstanceOf(IllegalStateException.class);
    revoked.set(true);
    assertThatThrownBy(() -> source.readCurrent(scope)).isInstanceOf(IllegalStateException.class);
  }

  private static FirstWalkIssuerCohortSourceCodec.Result registered(
      long revision, Consumer<ObjectNode> change) {
    try (var input =
        Files.newInputStream(
            Path.of(
                "../common-platform-core/src/test/resources/controlled-first-walk-issuer-cohort.json"))) {
      var root = (ObjectNode) JSON.readTree(input);
      change.accept(root);
      byte[] bytes =
          Rfc8785CanonicalJson.canonicalizeUtf8(
              new String(JSON.writeValueAsBytes(root), StandardCharsets.UTF_8));
      var scope = root.get("scope");
      return new FirstWalkIssuerCohortSourceCodec.Result(
          new FirstWalkIssuerCohortSourceCodec.Request(
              UUID.randomUUID(),
              new Identity(
                  revision,
                  "sha256:" + "b".repeat(64),
                  UUID.fromString(scope.get("clusterUid").textValue()),
                  UUID.fromString(scope.get("namespaceUid").textValue()),
                  scope.get("generation").textValue())),
          bytes,
          FirstWalkIssuerCohortSourceCodec.digest(bytes));
    } catch (java.io.IOException invalid) {
      throw new java.io.UncheckedIOException(invalid);
    }
  }

  private static RegionScope scope() {
    UUID tenant = UUID.randomUUID();
    UUID game = UUID.randomUUID();
    UUID region = UUID.randomUUID();
    return new RegionScope(
        tenant,
        game,
        region,
        CanonicalGameplayRegionRedisKeys.tenantRegionTag(tenant, game, region));
  }
}
