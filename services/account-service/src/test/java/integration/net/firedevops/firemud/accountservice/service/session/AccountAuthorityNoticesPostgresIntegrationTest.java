package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import integration.net.firedevops.firemud.accountservice.repository.AccountPostgresIntegrationFixture;
import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import java.sql.Connection;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import net.firedevops.firemud.account.v1.WatchAuthorityChangesResponse;
import net.firedevops.firemud.account.v1.WatchAuthorityChangesResponse.Kind;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.postgresql.PGConnection;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionTemplate;

final class AccountAuthorityNoticesPostgresIntegrationTest {
  @RegisterExtension
  final AccountPostgresIntegrationFixture.ForkDatabaseCases databases =
      new AccountPostgresIntegrationFixture.ForkDatabaseCases();

  @Test
  void onlyCommittedInsertsReachBothWatchersAndTheySeeReadyAgainAfterConnectionLoss()
      throws Exception {
    var source = databases.checkout();
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
    var outbox = new AccountAuthorityOutboxRepository(dsl);
    var first = new Watcher(true);
    var second = new Watcher(true);
    var key = "account:auth-authority:v1:test/" + UUID.randomUUID();
    try (var notices = new AccountAuthorityNotices(source)) {
      notices.watch(first.stream);
      notices.start();
      first.ready();
      notices.watch(second.stream);
      second.ready();
      transactions.executeWithoutResult(status -> {
        append(outbox, key, "rollback");
        status.setRollbackOnly();
      });
      transactions.executeWithoutResult(status -> {
        append(outbox, key, "one");
        assertThat(first.received).isEmpty();
        assertThat(second.received).isEmpty();
      });
      transactions.executeWithoutResult(status -> append(outbox, key, "one"));
      // The next commit is a delivery barrier for a duplicate from the preceding transaction.
      transactions.executeWithoutResult(status -> append(outbox, key, "two"));
      for (var watcher : new Watcher[] {first, second}) {
        watcher.change(key, 1);
        watcher.change(key, 2);
      }
      assertThat(
              dsl.fetchSingle(
                      "SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                          + " WHERE datname = current_database() AND application_name = 'account-authority-notices'")
                  .get(0, Boolean.class))
          .isTrue();
      first.ready();
      second.ready();
      transactions.executeWithoutResult(status -> append(outbox, key, "three"));
      first.change(key, 3);
      second.change(key, 3);
    }
    verify(first.stream).onCompleted();
    verify(second.stream).onCompleted();
  }

  @Test
  @SuppressFBWarnings(
      value = {"OBL_UNSATISFIED_OBLIGATION", "ODR_OPEN_DATABASE_RESOURCE"},
      justification = "Mockito verifies close on a mock. The listener closes the real connection.")
  void aReadTimeoutClosesTheConnectionBeforeListeningAgain() throws Exception {
    var database = databases.checkout();
    var source = mock(DataSource.class);
    var first = mock(Connection.class);
    var postgres = mock(PGConnection.class);
    when(first.createStatement()).thenReturn(mock(Statement.class));
    when(first.unwrap(PGConnection.class)).thenReturn(postgres);
    when(postgres.getNotifications(1000)).thenThrow(new SQLTimeoutException());
    when(source.getConnection()).thenReturn(first).thenAnswer(call -> database.getConnection());
    var watcher = new Watcher(true);
    try (var notices = new AccountAuthorityNotices(source)) {
      notices.watch(watcher.stream);
      notices.start();
      watcher.ready();
      watcher.ready();
      var order = inOrder(source, first);
      order.verify(first).close();
      order.verify(source).getConnection();
    }
    verify(watcher.stream).onCompleted();
  }

  @Test
  void aFullBufferEndsOnlyTheSlowStream() throws Exception {
    var source = databases.checkout();
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
    var outbox = new AccountAuthorityOutboxRepository(dsl);
    var slow = new Watcher(false);
    var fast = new Watcher(true);
    var key = "account:auth-authority:v1:test/" + UUID.randomUUID();
    try (var notices = new AccountAuthorityNotices(source)) {
      notices.watch(slow.stream);
      notices.watch(fast.stream);
      notices.start();
      fast.ready();
      for (int group = 0; group < 5; group++) {
        int start = group * 64;
        transactions.executeWithoutResult(status -> {
          for (int i = 1; i <= 64; i++) append(outbox, key, Integer.toString(start + i));
        });
        for (int i = 1; i <= 64; i++) fast.change(key, start + i);
      }
      assertThat(slow.failed.poll(5, TimeUnit.SECONDS)).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
      assertThat(fast.failed).isEmpty();
    }
  }

  private static void append(AccountAuthorityOutboxRepository outbox, String key, String id) {
    outbox.append(key, id, id, "digest", new byte[] {'{', '}'});
  }

  private static final class Watcher {
    private final LinkedBlockingQueue<WatchAuthorityChangesResponse> received =
        new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<Status.Code> failed = new LinkedBlockingQueue<>();

    @SuppressWarnings("unchecked")
    private final ServerCallStreamObserver<WatchAuthorityChangesResponse> stream =
        mock(ServerCallStreamObserver.class);

    private Watcher(boolean ready) {
      when(stream.isReady()).thenReturn(ready);
      doAnswer(
              call -> {
                received.add(call.getArgument(0));
                return null;
              })
          .when(stream)
          .onNext(any());
      doAnswer(
              call -> {
                failed.add(Status.fromThrowable(call.getArgument(0)).getCode());
                return null;
              })
          .when(stream)
          .onError(any());
    }

    private void ready() throws InterruptedException {
      assertThat(received.poll(10, TimeUnit.SECONDS))
          .isEqualTo(WatchAuthorityChangesResponse.newBuilder().setKind(Kind.KIND_READY).build());
    }

    private void change(String key, int sequence) throws InterruptedException {
      assertThat(received.poll(5, TimeUnit.SECONDS))
          .isEqualTo(
              WatchAuthorityChangesResponse.newBuilder()
                  .setKind(Kind.KIND_CHANGE)
                  .setOutboxStreamKey(key)
                  .setOutboxSequence(Integer.toString(sequence))
                  .build());
    }
  }
}
