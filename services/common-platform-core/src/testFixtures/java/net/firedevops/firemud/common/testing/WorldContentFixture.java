package net.firedevops.firemud.common.testing;

import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.authoring.WorldContent.InvalidWorldContentException;

/** Small made-up worlds. The words of a real game never belong in this repository. */
public final class WorldContentFixture {
  private WorldContentFixture() {}

  /** Small, made-up population with an object in each family. */
  public static String villageJson() {
    return twoRoomsJson().replace("\"start\":", POPULATION + "\"start\":");
  }

  private static final String POPULATION =
      """
      "things":{
        "tag":{"name":"a tag","names":["tag"],"carry":true,"examine":[{"say":"It is round."}]},
        "dial":{"names":["dial"],"room":"garden","look":[{"say":"A dial stands here."}],
          "present":["player:ready"],"examine":[{"say":"It has a needle."}]}
      },
      "people":{"attendant":{"name":"An attendant","names":["attendant"],"room":"hall",
        "look":[{"when":["has:tag"],"say":"A nod."},{"say":"An attendant waits."}],
        "examine":[{"say":"A neat uniform."}],"talk":[{"say":"Good day."}],
        "asks":["work"],"topics":{"work":{"names":["work"],"lines":[{"say":"I work here.","give":{"tag":1}}]}},
        "accepts":{"tag":[{"say":"Thanks.","remember":["player:ready"],"keep":true}]}}},
      "defaults":{"unknown_topic":"No answer.","unwanted_gift":"No thanks."},
      """;

  /** Two rooms, one step apart, and one HELP topic with another name. */
  public static WorldContent twoRooms() {
    return WorldContent.parse(twoRoomsJson());
  }

  public static String twoRoomsJson() {
    return """
    {
      "start": "hall",
      "zones": {"house": "Test House"},
      "rooms": {
        "hall": {
          "zone": "house",
          "name": "Test Hall",
          "description": "A plain hall. A door leads east.",
          "exits": {"east": "garden"}
        },
        "garden": {
          "zone": "house",
          "name": "Test Garden",
          "description": "A plain garden. The door is west.",
          "exits": {"west": "hall"}
        }
      },
      "topics": {
        "garden": {
          "title": "The test garden",
          "aliases": ["lawn"],
          "body": "It lies east of the hall.\\nThat is all."
        }
      }
    }
    """;
  }

  /** What starts in the hall: a lamp, ten coins, a bag that holds five things and a cloak. */
  private static final String THINGS =
      """
      {
        "lamp": {"name": "a brass lamp", "names": ["lamp"], "carry": true, "starts": {"ROOM": 1}},
        "coin": {
          "name": "a copper coin",
          "plural": "copper coins",
          "names": ["coin"],
          "carry": true,
          "stacks": true,
          "starts": {"ROOM": 10}
        },
        "bag": {
          "name": "a canvas bag",
          "names": ["bag"],
          "carry": true,
          "holds": 5,
          "starts": {"ROOM": 1}
        },
        "cloak": {
          "name": "a wool cloak",
          "names": ["cloak"],
          "carry": true,
          "worn": "back",
          "starts": {"ROOM": 1}
        }
      }
      """;

  public static WorldContent twoRoomsWithThings() {
    return WorldContent.parse(twoRoomsWithThingsJson());
  }

  public static String twoRoomsWithThingsJson() {
    return twoRoomsJson()
        .replaceFirst("\\{", "{\"things\": " + THINGS.replace("ROOM", "hall") + ",");
  }

  /** The regional world with the same things in its first room. */
  public static WorldContent regionalWithThings(int count) {
    return WorldContent.parse(
        regional(count)
            .canonicalJson()
            .replaceFirst("\\{", "{\"things\": " + THINGS.replace("ROOM", "r-0") + ","));
  }

  /** A grid of this many rooms, with as much of this text as a world that size may hold. */
  public static WorldContent largest(int count, String text) {
    int width = 4;
    var rooms = new StringBuilder();
    for (int room = 0; room < count; room++) {
      var ways = new StringBuilder();
      if (room % width > 0) way(ways, "west", room - 1);
      if (room % width < width - 1 && room + 1 < count) way(ways, "east", room + 1);
      if (room >= width) way(ways, "north", room - width);
      if (room + width < count) way(ways, "south", room + width);
      if (room > 0) rooms.append(',');
      rooms
          .append("\"room-")
          .append(room)
          .append("\":{\"zone\":\"zone\",\"name\":\"Room ")
          .append(room)
          .append("\",\"description\":\"TEXT\",\"exits\":{")
          .append(ways)
          .append("}}");
    }
    String json =
        "{\"start\":\"room-0\",\"zones\":{\"zone\":\"Zone\"},\"rooms\":{"
            + rooms
            + "},\"topics\":{}}";
    int low = 1;
    int high = 4001;
    String first = text.equals("\\n") ? "x" : text;
    while (low + 1 < high) {
      int length = (low + high) / 2;
      try {
        WorldContent.parse(json.replace("TEXT", first + text.repeat(length - 1)));
        low = length;
      } catch (InvalidWorldContentException tooMuch) {
        high = length;
      }
    }
    return WorldContent.parse(json.replace("TEXT", first + text.repeat(low - 1)));
  }

  /**
   * One oversized zone and many small ones. The first step changes zones, the next changes regions.
   */
  public static WorldContent regional(int count) {
    var rooms = new java.util.TreeMap<String, Object>();
    var zones = new java.util.TreeMap<String, String>();
    var north = new java.util.ArrayList<String>();
    var south = new java.util.ArrayList<String>();
    for (int i = 0; i < 40; i++) {
      zones.put("z-" + i, "Zone " + i);
      if (i < 2 || i >= 3 && i < 13) north.add("z-" + i);
      else if (i == 2 || i >= 13 && i < 26) south.add("z-" + i);
    }
    for (int i = 0; i < count; i++) {
      var exits = new java.util.TreeMap<String, String>();
      if (i > 0) exits.put("west", "r-" + (i - 1));
      if (i + 1 < count) exits.put("east", "r-" + (i + 1));
      if (i >= 50) exits.put("north", "r-" + (i - 50));
      if (i + 50 < count) exits.put("south", "r-" + (i + 50));
      int zone = i >= 40 && i < count / 5 ? 0 : i % 40;
      String name = i == 0 ? "Selected start" : i == 1 ? "Selected destination" : "Room " + i;
      rooms.put(
          "r-" + i,
          java.util.Map.of(
              "name",
              name,
              "zone",
              "z-" + zone,
              "description",
              "Meadows ".repeat(100),
              "exits",
              exits));
    }
    return WorldContent.parse(
        new tools.jackson.databind.ObjectMapper()
            .writeValueAsString(
                java.util.Map.of(
                    "regions",
                    java.util.Map.of(
                        "north", java.util.Map.of("name", "North", "zones", north),
                        "south", java.util.Map.of("name", "South", "zones", south)),
                    "zones",
                    zones,
                    "rooms",
                    rooms,
                    "topics",
                    java.util.Map.of(),
                    "start",
                    "r-0")));
  }

  /** Sample the test JVM only. The high-water mark includes all owners in the process. */
  public static final class Sample implements AutoCloseable {
    private final String phase;
    private final int rooms;
    private final long started;
    private final java.lang.management.MemoryMXBean memory =
        java.lang.management.ManagementFactory.getMemoryMXBean();
    private final java.util.concurrent.atomic.AtomicLong peak =
        new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.ScheduledExecutorService sampler;

    public Sample(String phase, WorldContent content) {
      this.phase = phase;
      this.rooms = content.rooms().size();
      this.sampler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
      observe();
      sampler.scheduleAtFixedRate(this::observe, 5, 5, java.util.concurrent.TimeUnit.MILLISECONDS);
      started = System.nanoTime();
    }

    private void observe() {
      peak.accumulateAndGet(memory.getHeapMemoryUsage().getUsed(), Math::max);
    }

    @Override
    public void close() {
      long elapsed = (System.nanoTime() - started) / 1_000_000;
      sampler.shutdownNow();
      observe();
      System.out.printf(
          "WORLD_SAMPLE rooms=%d phase=%s ms=%d peakHeapBytes=%d%n",
          rooms, phase, elapsed, peak.get());
    }
  }

  private static void way(StringBuilder ways, String direction, int room) {
    if (!ways.isEmpty()) ways.append(',');
    ways.append('"').append(direction).append("\":\"room-").append(room).append('"');
  }
}
