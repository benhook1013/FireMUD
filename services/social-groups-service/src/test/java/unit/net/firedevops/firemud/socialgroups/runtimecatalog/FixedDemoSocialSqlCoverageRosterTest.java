package net.firedevops.firemud.socialgroups.runtimecatalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.Request;
import org.jooq.Field;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class FixedDemoSocialSqlCoverageRosterTest {
  private static final List<String> EXPECTED_ROSTER =
      List.of(
          "guilds",
          "guild_members",
          "guild_alliances",
          "friend_links",
          "account_friend_links",
          "guild_storage_items",
          "chat_messages",
          "mail_messages",
          "saga_instance",
          "saga_step",
          "social_faction_standings",
          "social_factions");
  private static final String SCHEMA = "social_fixture";

  static List<String> roster() {
    return EXPECTED_ROSTER;
  }

  @Test
  void checksEveryEmptyRelationBeforeReturningEvidence() {
    var fixture = fixture(null);
    assertThat(fixture.coverage().observe(fixture.request()).request())
        .isEqualTo(fixture.request());
    assertThat(fixture.visited()).containsExactlyInAnyOrderElementsOf(EXPECTED_ROSTER);
  }

  @ParameterizedTest
  @MethodSource("roster")
  void refusesWhenTheExactOptionalOccupancyRowIsPresent(String populated) {
    var fixture = fixture(populated);
    assertThatThrownBy(() -> fixture.coverage().observe(fixture.request()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("installed relation contains rows: " + populated);
    assertThat(fixture.visited()).contains(populated);
  }

  private static Fixture fixture(String populated) {
    Map<String, Long> ids = new LinkedHashMap<>();
    EXPECTED_ROSTER.forEach(relation -> ids.put(relation, 100L + ids.size()));
    List<String> visited = new ArrayList<>();
    var connection =
        new MockConnection(query -> {
          String sql = query.sql().strip().toLowerCase(Locale.ROOT);
          if (sql.startsWith("set transaction ") || sql.startsWith("set local ")) {
            return new MockResult[] {new MockResult(0)};
          }
          if (sql.contains("from pg_database d")) {
            return row(
                new Field<?>[] {
                  id("database_id"),
                  id("schema_id"),
                  id("schema_owner_id"),
                  id("login_id"),
                  flag("isolated"),
                  flag("limited"),
                  flag("read_only_schema")
                },
                1L,
                2L,
                3L,
                4L,
                true,
                true,
                true);
          }
          if (sql.contains("from pg_class c")) {
            String relation = (String) query.bindings()[2];
            return row(
                new Field<?>[] {
                  id("relation_id"),
                  flag("ordinary"),
                  flag("row_security"),
                  flag("readable"),
                  flag("writable")
                },
                ids.get(relation),
                true,
                false,
                true,
                false);
          }
          if (sql.startsWith("select exists (select 1 from only ")) {
            for (String relation : EXPECTED_ROSTER) {
              if (sql.endsWith("\"" + SCHEMA + "\".\"" + relation + "\")")) {
                visited.add(relation);
                return row(new Field<?>[] {flag("exists")}, relation.equals(populated));
              }
            }
          }
          throw new AssertionError("Unexpected Social fixture query: " + sql);
        });
    var installation =
        new FixedDemoSocialSqlCoverage.Installation(
            "fixture", "fixture_db", 1L, SCHEMA, 2L, 3L, "fixture_login", 4L, ids);
    return new Fixture(
        new FixedDemoSocialSqlCoverage(DSL.using(connection, SQLDialect.POSTGRES), installation),
        new Request(UUID.randomUUID(), installation.namespace()),
        visited);
  }

  private static Field<Long> id(String name) {
    return DSL.field(DSL.name(name), Long.class);
  }

  private static Field<Boolean> flag(String name) {
    return DSL.field(DSL.name(name), Boolean.class);
  }

  private static MockResult[] row(Field<?>[] fields, Object... values) {
    var dsl = DSL.using(SQLDialect.POSTGRES);
    var result = dsl.newResult(fields);
    var record = dsl.newRecord(fields);
    record.fromArray(values);
    result.add(record);
    return new MockResult[] {new MockResult(1, result)};
  }

  private record Fixture(
      FixedDemoSocialSqlCoverage coverage, Request request, List<String> visited) {}
}
