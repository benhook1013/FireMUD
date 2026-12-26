package net.firedevops.firemud.gamedesign.draft;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.ProposalRequest;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.RevisionPayload;
import net.firedevops.firemud.common.automation.AutomationAuthoredSourceInventoryDeclaration;
import net.firedevops.firemud.common.entity.EntityAuthoredSourceInventoryDeclaration;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;
import net.firedevops.firemud.gamedesign.publication.RealmPolicySource;
import net.firedevops.firemud.gamedesign.publication.TemplateConfigSource;
import tools.jackson.databind.ObjectMapper;

/**
 * The complete fixed first proposal for the playable-dev World: its rooms, one public realm that
 * accepts only assigned characters, the one game template a launch starts, and explicit
 * declarations that it authors no Entity or Automation content. The same operation over the same
 * initial Draft always yields the same bytes, so a lost reply can be recovered without storing a
 * second copy. Building it grants no authority.
 */
public final class DevReviewedDraftProposal {
  public static final String REALM_SLUG = "main";
  private static final String REALM_DISPLAY_NAME = "Main";
  private static final String REALM_LOGICAL_REVISION = "playable-dev-main-realm";
  private static final String TEMPLATE_NAME = "Playable-dev world";
  private static final String IDENTITY_SCHEMA = "playable-dev-reviewed-draft-identity/v1";
  private static final int WORLD_REVISIONS = 6;
  private static final ObjectMapper JSON = new ObjectMapper();

  private DevReviewedDraftProposal() {}

  /** The caller supplies evidence it has just resolved from the actual Game Design owner. */
  public static DraftCommitBinding build(
      ProposalRequest request, GameDesignReviewedBaseEvidence reviewedBase) {
    var target = request.initial().target();
    UUID commitId = id(request, "commit");
    var revisions = new ArrayList<RevisionPayload>();
    revisions.add(gameDesign(request, revisions.size(), "realm-policy", realmPolicy(request)));
    revisions.add(
        gameDesign(
            request,
            revisions.size(),
            "entity-inventory",
            TemplateConfigSource.ownerInventoryPayload(
                Owner.ENTITY_MANAGEMENT,
                EntityAuthoredSourceInventoryDeclaration.explicitEmpty())));
    revisions.add(
        gameDesign(
            request,
            revisions.size(),
            "automation-inventory",
            TemplateConfigSource.ownerInventoryPayload(
                Owner.AUTOMATION_SCRIPTING,
                AutomationAuthoredSourceInventoryDeclaration.explicitEmpty())));
    revisions.add(gameDesign(request, revisions.size(), "game-template", gameTemplate(request)));
    var world =
        PlayableDevTwoRoomWorldInput.build(
            DevOperatorAction.NAMESPACE,
            target,
            reviewedBase,
            commitId,
            revisions.size(),
            new PlayableDevTwoRoomWorldInput.InputIds(
                id(request, "region"),
                id(request, "zone"),
                id(request, "start-room"),
                id(request, "east-room"),
                id(request, "east-exit"),
                id(request, "west-exit"),
                IntStream.range(0, WORLD_REVISIONS)
                    .mapToObj(index -> id(request, "world-revision-" + index))
                    .toList()));
    revisions.addAll(world.revisions());
    var affected =
        new ArrayList<>(
            List.of(
                gameDesignUnit(request, RealmPolicySource.SCOPE, "effective"),
                gameDesignUnit(
                    request, TemplateConfigSource.SCOPE, TemplateConfigSource.SCOPE_ID)));
    affected.addAll(world.affectedUnits());
    return DraftCommitBinding.create(
        target,
        id(request, "request"),
        commitId,
        reviewedBase.reference().canonicalValue(),
        revisions,
        affected);
  }

  private static String realmPolicy(ProposalRequest request) {
    var source = request.initial().source();
    return JSON.writeValueAsString(
        Map.of(
            "revisionKind",
            RealmEntryPolicy.REVISION_KIND,
            "logicalRevisionId",
            REALM_LOGICAL_REVISION,
            "policy",
            Map.of(
                "schemaVersion",
                RealmEntryPolicy.SCHEMA_VERSION,
                "worldSlug",
                source.worldSlug(),
                "worldDisplayName",
                source.worldDisplayName(),
                "realmSlug",
                REALM_SLUG,
                "realmDisplayName",
                REALM_DISPLAY_NAME,
                "visible",
                true,
                "publicProduction",
                true,
                "stateScope",
                RealmEntryPolicy.StateScope.SHARED.name(),
                "entryPolicy",
                RealmEntryPolicy.EntryPolicy.PRESEEDED_ONLY.name())));
  }

  /** Launch must name a template; this one adds nothing to the published World and rules. */
  private static String gameTemplate(ProposalRequest request) {
    return TemplateConfigSource.createPayload(
        TEMPLATE_NAME,
        new TemplateConfigSource.Config(
            JSON.writeValueAsString(
                Map.of(
                    "schemaVersion",
                    1,
                    "baseVersionId",
                    request.initial().target().canonicalVersionId().toString(),
                    "world",
                    Map.of("regions", List.of(), "rooms", List.of()),
                    "entity",
                    Map.of("items", List.of(), "npcs", List.of()),
                    "gameLogic",
                    Map.of("inputs", List.of()),
                    "automation",
                    Map.of("scripts", List.of(), "scriptPatch", Map.of("presence", "ABSENT")),
                    "supportedSettings",
                    List.of()))));
  }

  private static RevisionPayload gameDesign(
      ProposalRequest request, int order, String label, String payload) {
    return new RevisionPayload(
        Integer.toString(order),
        id(request, label),
        Owner.GAME_DESIGN_CONTROL_PLANE,
        canonical(payload));
  }

  private static AffectedUnit gameDesignUnit(
      ProposalRequest request, String scope, String scopeId) {
    return new AffectedUnit(
        Owner.GAME_DESIGN_CONTROL_PLANE,
        scope,
        request.initial().target().canonicalVersionId().toString(),
        scope,
        scopeId,
        "0");
  }

  /** Object member order must not depend on the JVM, because retries compare exact bytes. */
  private static String canonical(String payload) {
    try {
      return new String(Rfc8785CanonicalJson.canonicalizeUtf8(payload), StandardCharsets.UTF_8);
    } catch (IOException impossible) {
      throw new IllegalStateException("Fixed proposal payload is not canonical JSON", impossible);
    }
  }

  private static UUID id(ProposalRequest request, String label) {
    byte[] identity =
        String.join(
                "\n",
                IDENTITY_SCHEMA,
                label,
                request.commitOperationId().toString(),
                request.initial().digest())
            .getBytes(StandardCharsets.US_ASCII);
    var hash =
        ByteBuffer.wrap(
            HexFormat.of()
                .parseHex(DevOperatorAction.sha256(identity).substring("sha256:".length())));
    return new UUID(
        (hash.getLong() & 0xffffffffffff0fffL) | 0x8000L,
        (hash.getLong() & 0x3fffffffffffffffL) | 0x8000000000000000L);
  }
}
