package net.firedevops.firemud.common.authoring;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import net.firedevops.firemud.common.authoring.WorldContent.Topic;
import net.firedevops.firemud.common.gamedesign.CommandSource;
import net.firedevops.firemud.common.gamedesign.TemplateConfigSourceValues;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import tools.jackson.databind.ObjectMapper;

/**
 * The HELP topics of one published version, apart from its rooms. A publication names them by
 * digest, so the game reads them once and never carries them with a player's entry.
 */
public final class WorldHelpTopics {
  private static final ObjectMapper JSON = new ObjectMapper();

  private final Map<String, Topic> topics;
  private final byte[] canonicalBytes;
  private final String digest;

  private WorldHelpTopics(Map<String, Topic> topics) {
    this.topics = topics;
    try {
      canonicalBytes =
          Rfc8785CanonicalJson.canonicalizeStrictUtf8(
              JSON.writeValueAsString(Map.of("topics", objects(topics))));
    } catch (IOException impossible) {
      throw new IllegalStateException("Checked HELP topics are not canonical JSON", impossible);
    }
    digest = CommandSource.sha256(canonicalBytes);
  }

  /** A commit that authors no world content has no topics. */
  public static WorldHelpTopics of(DraftCommitBinding commit) {
    return TemplateConfigSourceValues.content(commit)
        .map(WorldHelpTopics::of)
        .orElseGet(() -> new WorldHelpTopics(Map.of()));
  }

  public static WorldHelpTopics of(WorldContent source) {
    return new WorldHelpTopics(source.topics());
  }

  public static WorldHelpTopics fromStored(byte[] stored) {
    try {
      var result =
          new WorldHelpTopics(
              WorldContent.topics(JSON.readTree(new String(stored, StandardCharsets.UTF_8))));
      if (Arrays.equals(result.canonicalBytes, stored)) return result;
    } catch (RuntimeException invalid) {
      // The cause may quote the topics' text.
      throw new IllegalArgumentException("Stored HELP topics are invalid");
    }
    throw new IllegalArgumentException("Stored HELP topics are not canonical");
  }

  static Map<String, Object> objects(Map<String, Topic> topics) {
    var objects = new TreeMap<String, Object>();
    topics.forEach((key, topic) ->
        objects.put(
            key, Map.of("title", topic.title(), "aliases", topic.aliases(), "body", topic.body())));
    return objects;
  }

  /** Every topic by key, in key order. */
  public Map<String, Topic> topics() {
    return java.util.Collections.unmodifiableMap(topics);
  }

  public byte[] canonicalBytes() {
    return canonicalBytes.clone();
  }

  public String digest() {
    return digest;
  }
}
