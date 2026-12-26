package net.firedevops.firemud.gamesession.repository;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.authoring.WorldContent.Topic;
import net.firedevops.firemud.common.gamedesign.TemplateConfigSourceValues;
import net.firedevops.firemud.common.publication.GameDesignPublicationOperationBinding;
import net.firedevops.firemud.common.publication.PublishedRealmEntryPolicySetEvidence;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;

/**
 * The HELP topics published with the version a realm runs. They come from Game Design's published
 * evidence, which never changes, so the last version's topics are kept.
 */
final class OrdinaryGameplayHelpTopics implements OrdinaryGameplayCommandOwner.HelpTopics {
  private record Kept(UUID tenantId, UUID versionId, Map<String, Topic> topics) {}

  private final Function<CanonicalPlayableTarget, PublishedRealmEntryPolicySetEvidence> published;
  private final AtomicReference<Kept> last = new AtomicReference<>();

  OrdinaryGameplayHelpTopics(
      Function<CanonicalPlayableTarget, PublishedRealmEntryPolicySetEvidence> published) {
    this.published = Objects.requireNonNull(published);
  }

  @Override
  public Map<String, Topic> read(CanonicalPlayableTarget target) {
    var kept = last.get();
    if (kept != null
        && kept.tenantId().equals(target.canonicalTenantId())
        && kept.versionId().equals(target.canonicalVersionId())) return kept.topics();
    var source = published.apply(target);
    if (!source.target().canonicalTenantId().equals(target.canonicalTenantId())
        || !source.target().canonicalVersionId().equals(target.canonicalVersionId())) {
      throw new IllegalStateException("Published HELP topics belong to another version");
    }
    var commit =
        GameDesignPublicationOperationBinding.fromStored(source.operationBytes())
            .account()
            .input()
            .selection()
            .selectedCommit();
    var topics =
        TemplateConfigSourceValues.content(commit).map(WorldContent::topics).orElseGet(Map::of);
    last.set(new Kept(target.canonicalTenantId(), target.canonicalVersionId(), topics));
    return topics;
  }
}
