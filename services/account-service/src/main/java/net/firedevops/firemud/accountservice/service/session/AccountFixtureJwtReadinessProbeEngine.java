package net.firedevops.firemud.accountservice.service.session;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding.Binding;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.OwnerProbeEvidence;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.TrustFence;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessProbeOwnerSelector.LocalIdentity;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ReceiverUnavailableException;
import net.firedevops.firemud.common.security.AccountPublicJwksCache.SourceIdentity;

/** Unregistered fixture-only Account verifier. Transport must authenticate the caller first. */
final class AccountFixtureJwtReadinessProbeEngine {
  private static final String ACCOUNT = "account-service";

  private final AccountJwtReadinessProbeService owner;
  private final AccountJwtSignerMaterializerTrustBinding binding;
  private final Supplier<ProtectedObservation> localIdentity;
  private final AccountFixtureJwtReadinessProbeCrypto crypto;
  private final Clock clock;

  AccountFixtureJwtReadinessProbeEngine(
      AccountJwtReadinessProbeService owner,
      AccountJwtSignerMaterializerTrustBinding binding,
      Supplier<ProtectedObservation> localIdentity,
      AccountFixtureJwtReadinessProbeCrypto crypto,
      Clock clock) {
    this.owner = Objects.requireNonNull(owner);
    this.binding = Objects.requireNonNull(binding);
    this.localIdentity = Objects.requireNonNull(localIdentity);
    this.crypto = Objects.requireNonNull(crypto);
    this.clock = Objects.requireNonNull(clock);
  }

  Observation verify(
      AccountJwtReadinessProbeOwnerSelector selector,
      String compactJwt,
      net.firedevops.firemud.account.v1.ReadinessReceiverLocalIdentity wireIdentity) {
    if (!ACCOUNT.equals(selector.validatorId())
        || compactJwt == null
        || compactJwt.length() > 16384
        || !selector.compactTokenSha256().equals(sha256(compactJwt))) {
      throw new ReceiverUnavailableException();
    }
    ProtectedObservation before = Objects.requireNonNull(localIdentity.get());
    Binding trust = binding.current().orElseThrow(ReceiverUnavailableException::new);
    if (!sameJwksSource(before, wireIdentity)
        || !before.identity().equals(selector.localIdentity())
        || !ACCOUNT.equals(before.identity().validatorId())
        || !before
            .identity()
            .canonicalServiceUri()
            .equals("spiffe://firemud/ns/" + trust.namespace() + "/sa/" + ACCOUNT)
        || !before.source().namespace().equals(trust.namespace())
        || !before.source().namespaceUid().equals(trust.expectedNamespaceUid())
        || !before.source().clusterIncarnationUid().equals(trust.expectedClusterIncarnationUid())) {
      throw new ReceiverUnavailableException();
    }

    TrustFence fence =
        new TrustFence(
            trust.expectedClusterIncarnationUid(), trust.expectedNamespaceUid(),
            trust.bindingDigest(), trust.configRevision());
    var ownerBefore =
        owner.readCurrentProbeOwner(trust.accountBinding(), fence, selector, trust.namespace());
    String verifiedKid = crypto.verify(selector, compactJwt, before.source(), before.jwksSha256());
    var ownerAfter =
        owner.readCurrentProbeOwner(trust.accountBinding(), fence, selector, trust.namespace());
    if (!ownerBefore.equals(ownerAfter)
        || !before.equals(localIdentity.get())
        || !binding.current().filter(trust::equals).isPresent()) {
      throw new ReceiverUnavailableException();
    }
    long now = clock.instant().getEpochSecond();
    if (now < selector.issuedAtEpochSecond() || now >= selector.expiresAtEpochSecond()) {
      throw new ReceiverUnavailableException();
    }
    // This is point-in-time receiver evidence, not a reservation of owner state.
    // Receipt storage rechecks the exact current operation and ISSUED entry under lock.
    return new Observation(ownerAfter, verifiedKid, now);
  }

  private static boolean sameJwksSource(
      ProtectedObservation local,
      net.firedevops.firemud.account.v1.ReadinessReceiverLocalIdentity wire) {
    if (wire == null || !wire.hasAccountJwksSourceIdentity()) {
      return false;
    }
    var source = wire.getAccountJwksSourceIdentity();
    return local
            .source()
            .equals(
                new SourceIdentity(
                    source.getEnvironmentId(),
                    source.getClusterId(),
                    source.getClusterIncarnationUid(),
                    source.getNamespace(),
                    source.getNamespaceUid(),
                    source.getConfigMapUid(),
                    source.getBindingRevision(),
                    source.getApiServerOrigin(),
                    source.getServingCaSha256()))
        && local.source().bindingRevision().equals(wire.getAccountJwksTrustBindingRevision())
        && local.jwksSha256().equals(wire.getAccountPublicJwksSha256());
  }

  private static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException(unavailable);
    }
  }

  record ProtectedObservation(LocalIdentity identity, SourceIdentity source, String jwksSha256) {
    ProtectedObservation {
      Objects.requireNonNull(identity);
      Objects.requireNonNull(source);
      if (jwksSha256 == null || !jwksSha256.matches("[0-9a-f]{64}")) {
        throw new ReceiverUnavailableException();
      }
    }
  }

  record Observation(OwnerProbeEvidence owner, String verifiedKid, long observedAtEpochSecond) {}
}
