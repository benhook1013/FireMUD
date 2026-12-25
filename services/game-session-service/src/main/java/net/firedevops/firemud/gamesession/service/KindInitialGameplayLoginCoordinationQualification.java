package net.firedevops.firemud.gamesession.service;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClient;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClient.HeldRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Uses the disposable installation owner's continuously held Coordination lease. */
public final class KindInitialGameplayLoginCoordinationQualification
    implements InitialGameplayLoginCoordinationQualification {
  private static final Logger LOG =
      LoggerFactory.getLogger(KindInitialGameplayLoginCoordinationQualification.class);
  private static final int MAX_LEASE_BYTES = 2048;
  // The disposable Coordination owner checks both Kubernetes and native Redis on every exchange.
  private static final Duration OWNER_EXCHANGE_TIMEOUT = Duration.ofSeconds(10);
  private static final String SCHEMA = "firemud-kind-initial-login-coordination-hold/v1";
  private static final Set<String> FIELDS =
      Set.of("schema", "runId", "protectedBindingId", "familyScope", "fence");
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final RunOwnedFixtureOwnerHoldClient owner;
  private final String runId;
  private final String bindingId;

  public KindInitialGameplayLoginCoordinationQualification(
      Path socket, String runId, String bindingId) {
    if (runId == null || !runId.matches("[a-z0-9][a-z0-9-]{0,127}")) {
      throw new IllegalArgumentException("A claimed fixture run is required");
    }
    if (bindingId == null || !bindingId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
      throw new IllegalArgumentException("The exact installed Coordination binding is required");
    }
    this.owner =
        RunOwnedFixtureOwnerHoldClient.withLatePin(socket, MAX_LEASE_BYTES, OWNER_EXCHANGE_TIMEOUT);
    this.runId = runId;
    this.bindingId = bindingId;
  }

  @Override
  public Optional<Lease> acquire(String globalFamilyScope, String protectedBindingId) {
    if (!InitialGameplayLoginContextRedisKeys.FAMILY_SCOPE.equals(globalFamilyScope)
        || !bindingId.equals(protectedBindingId)) {
      LOG.warn("Installed initial LOGIN owner refused the requested scope");
      return Optional.empty();
    }
    String phase = "acquire";
    try {
      HeldRecord held = owner.acquire();
      try {
        phase = "verify-record";
        long fence = verifiedFence(held.exactRecordBytes(), globalFamilyScope);
        phase = "confirm-current";
        held.requireCurrent();
        return Optional.of(new HeldLease(held, globalFamilyScope, bindingId, fence));
      } catch (IOException | RuntimeException refused) {
        try (held) {
          throw refused;
        }
      }
    } catch (IOException | RuntimeException refused) {
      LOG.warn(
          "Installed initial LOGIN owner exchange failed phase={} type={}",
          phase,
          refused.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private long verifiedFence(byte[] exactRecord, String familyScope) throws IOException {
    JsonNode root = JSON.readTree(exactRecord);
    if (root == null
        || !root.isObject()
        || root.size() != FIELDS.size()
        || !root.propertyNames().containsAll(FIELDS)
        || !SCHEMA.equals(text(root, "schema"))
        || !runId.equals(text(root, "runId"))
        || !familyScope.equals(text(root, "familyScope"))
        || !bindingId.equals(text(root, "protectedBindingId"))) {
      throw unavailable();
    }
    JsonNode fence = root.get("fence");
    if (fence == null
        || !fence.isIntegralNumber()
        || !fence.canConvertToLong()
        || fence.longValue() < 1) {
      throw unavailable();
    }
    return fence.longValue();
  }

  private static String text(JsonNode object, String field) {
    JsonNode value = object.get(field);
    return value != null && value.isTextual() ? value.asString() : null;
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Installed Coordination owner lease is unavailable");
  }

  private record HeldLease(HeldRecord hold, String scope, String protectedBindingId, long fence)
      implements Lease {
    private HeldLease {
      Objects.requireNonNull(hold);
    }

    @Override
    public void requireCurrent() {
      try {
        hold.requireCurrent();
      } catch (IOException failure) {
        throw unavailable();
      }
    }

    @Override
    public void close() {
      try {
        hold.close();
      } catch (IOException failure) {
        throw unavailable();
      }
    }
  }
}
