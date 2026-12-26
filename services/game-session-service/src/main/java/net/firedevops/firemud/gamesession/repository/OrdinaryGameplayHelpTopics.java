package net.firedevops.firemud.gamesession.repository;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import net.firedevops.firemud.common.authoring.WorldContent.Topic;
import net.firedevops.firemud.common.authoring.WorldHelpTopics;
import net.firedevops.firemud.common.publication.GameDesignPublicationOperationBinding;
import net.firedevops.firemud.common.publication.PublishedRealmEntryPolicySetEvidence;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;

/**
 * The HELP topics published with the version a realm runs. The published evidence names them by
 * digest and they never change, so the last version's topics are kept.
 */
final class OrdinaryGameplayHelpTopics implements OrdinaryGameplayCommandOwner.HelpTopics {
  private record Kept(UUID tenantId, UUID versionId, Map<String, Topic> topics) {}

  /** Game Design's read of exactly the topics this digest names. */
  @FunctionalInterface
  interface Source {
    WorldHelpTopics read(UUID canonicalTenantId, UUID canonicalVersionId, String digest);
  }

  private final Function<CanonicalPlayableTarget, PublishedRealmEntryPolicySetEvidence> published;
  private final Source source;
  private final AtomicReference<Kept> last = new AtomicReference<>();

  OrdinaryGameplayHelpTopics(
      Function<CanonicalPlayableTarget, PublishedRealmEntryPolicySetEvidence> published,
      Source source) {
    this.published = Objects.requireNonNull(published);
    this.source = Objects.requireNonNull(source);
  }

  @Override
  public Map<String, Topic> read(CanonicalPlayableTarget target) {
    var tenant = target.canonicalTenantId();
    var version = target.canonicalVersionId();
    var kept = last.get();
    if (kept != null && kept.tenantId().equals(tenant) && kept.versionId().equals(version)) {
      return kept.topics();
    }
    var evidence = published.apply(target);
    if (!evidence.target().canonicalTenantId().equals(tenant)
        || !evidence.target().canonicalVersionId().equals(version)) {
      throw new IllegalStateException("Published HELP topics belong to another version");
    }
    var digest =
        GameDesignPublicationOperationBinding.fromStored(evidence.operationBytes())
            .account()
            .input()
            .selection()
            .helpTopicsDigest();
    var topics = source.read(tenant, version, digest).topics();
    last.set(new Kept(tenant, version, topics));
    return topics;
  }
}
