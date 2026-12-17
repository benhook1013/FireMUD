package net.firedevops.firemud.entitymanagement.runtimecatalog;

import static net.firedevops.firemud.entitymanagement.jooq.Tables.CHARACTERS;
import static net.firedevops.firemud.entitymanagement.jooq.Tables.ENTITY_PLAYABLE_STATE_NAMESPACE_SCOPES;
import static net.firedevops.firemud.entitymanagement.v1.PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Locale;
import java.util.UUID;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Player;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Scope;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockDataProvider;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;

class EntityPlayerHolderRootReaderTest {
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACCOUNT = UUID.randomUUID();
  private static final UUID CHARACTER = UUID.randomUUID();
  private static final UUID NAMESPACE = UUID.randomUUID();

  @Test
  void readsTheStoredCanonicalNamespaceForTheExactPhysicalHolder() {
    assertThat(read(reader(1))).isEqualTo(new Player(NAMESPACE, Scope.ISOLATED, 19L));
  }

  @Test
  void missingOrAmbiguousOwnerRecordsDoNotSupplyNamespaceEvidence() {
    assertThatThrownBy(() -> read(reader(0))).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> read(reader(2))).isInstanceOf(IllegalStateException.class);
  }

  private static Player read(EntityPlayerHolderRootReader reader) {
    return reader.requireCurrentRoot(
        13L, 19L, TENANT, ACCOUNT, CHARACTER, NAMESPACE, PLAYABLE_STATE_SCOPE_ISOLATED);
  }

  private static EntityPlayerHolderRootReader reader(int rowCount) {
    var namespace = ENTITY_PLAYABLE_STATE_NAMESPACE_SCOPES.PLAYABLE_STATE_NAMESPACE_ID;
    var results = DSL.using(SQLDialect.POSTGRES);
    MockDataProvider provider =
        context -> {
          assertThat(context.sql().toLowerCase(Locale.ROOT))
              .startsWith("select ")
              .contains(
                  "join",
                  "entity_playable_state_namespace_scopes",
                  "actor_identity_quarantine_reason");
          assertThat(context.bindings())
              .contains(
                  13L,
                  19L,
                  TENANT,
                  ACCOUNT,
                  CHARACTER,
                  NAMESPACE,
                  PLAYABLE_STATE_SCOPE_ISOLATED.name(),
                  "OWNER_RESOLVED");
          var rows = results.newResult(CHARACTERS.ID, namespace);
          for (int i = 0; i < rowCount; i++) {
            rows.add(results.newRecord(CHARACTERS.ID, namespace).values(19L, NAMESPACE));
          }
          return new MockResult[] {new MockResult(rows.size(), rows)};
        };
    return new EntityPlayerHolderRootReader(
        DSL.using(new MockConnection(provider), SQLDialect.POSTGRES));
  }
}
