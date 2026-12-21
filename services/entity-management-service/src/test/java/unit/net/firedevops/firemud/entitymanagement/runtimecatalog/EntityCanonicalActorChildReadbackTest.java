package net.firedevops.firemud.entitymanagement.runtimecatalog;

import static net.firedevops.firemud.entitymanagement.v1.PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
import static net.firedevops.firemud.entitymanagement.v1.PlayableStateScope.PLAYABLE_STATE_SCOPE_UNSPECIFIED;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import java.util.UUID;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityCanonicalActorChildReadback.Attached;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityCanonicalActorChildReadback.Hold;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;

class EntityCanonicalActorChildReadbackTest {
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACCOUNT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID NAMESPACE = UUID.randomUUID();

  @Test
  void reportsEitherPhysicallyAttachedFamilyForTheBoundCanonicalActor() {
    assertThat(read(reader(1, true, false))).isEqualTo(new Attached(true, false));
    assertThat(read(reader(1, false, true))).isEqualTo(new Attached(false, true));
  }

  @Test
  void holdsMissingAmbiguousNullAndEmptyObservation() {
    assertThat(read(reader(0, false, false))).isSameAs(Hold.UNPROVEN);
    assertThat(read(reader(2, true, true))).isSameAs(Hold.UNPROVEN);
    assertThat(read(reader(1, null, true))).isSameAs(Hold.UNPROVEN);
    assertThat(read(reader(1, false, false))).isSameAs(Hold.UNPROVEN);
  }

  @Test
  void rejectsUnspecifiedScopeBeforeReading() {
    var dsl =
        DSL.using(
            new MockConnection(context -> {
              throw new AssertionError("Unqualified scope must not reach storage");
            }),
            SQLDialect.POSTGRES);
    assertThat(
            new EntityCanonicalActorChildReadback(dsl)
                .read(73, 19, TENANT, ACCOUNT, ACTOR, NAMESPACE, PLAYABLE_STATE_SCOPE_UNSPECIFIED))
        .isSameAs(Hold.UNPROVEN);
  }

  private static EntityCanonicalActorChildReadback.Result read(
      EntityCanonicalActorChildReadback reader) {
    return reader.read(73, 19, TENANT, ACCOUNT, ACTOR, NAMESPACE, PLAYABLE_STATE_SCOPE_SHARED);
  }

  private static EntityCanonicalActorChildReadback reader(
      int count, Boolean hasResource, Boolean hasCondition) {
    var records = DSL.using(SQLDialect.POSTGRES);
    var resource = DSL.field(DSL.name("has_resource"), Boolean.class);
    var condition = DSL.field(DSL.name("has_condition"), Boolean.class);
    var dsl =
        DSL.using(
            new MockConnection(context -> {
              assertThat(context.sql().toLowerCase(Locale.ROOT))
                  .startsWith("select ")
                  .contains(
                      "actor_resource_states",
                      "actor_active_conditions",
                      "entity_tenant_identities",
                      "entity_playable_state_namespace_scopes",
                      "actor_identity_quarantine_reason")
                  .doesNotContain("playable_state_key");
              assertThat(context.bindings())
                  .contains(
                      73L,
                      19L,
                      TENANT,
                      ACCOUNT,
                      ACTOR,
                      NAMESPACE,
                      PLAYABLE_STATE_SCOPE_SHARED.name(),
                      "OWNER_RESOLVED");
              var rows = records.newResult(resource, condition);
              for (int i = 0; i < count; i++) {
                rows.add(records.newRecord(resource, condition).values(hasResource, hasCondition));
              }
              return new MockResult[] {new MockResult(rows.size(), rows)};
            }),
            SQLDialect.POSTGRES);
    return new EntityCanonicalActorChildReadback(dsl);
  }
}
