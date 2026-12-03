package integration.net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.util.PSQLException;

class AccountFirstInvoiceCheckoutCustodyPostgresIntegrationTest {
  private static final AccountPostgresIntegrationFixture POSTGRES =
      new AccountPostgresIntegrationFixture();

  @BeforeAll
  static void startPostgres() {
    POSTGRES.start();
  }

  @AfterAll
  static void stopPostgres() {
    POSTGRES.stop();
  }

  @Test
  void awaitingPaymentWithoutInvoiceRollsBack() {
    var fixture = fixture();
    var requestId = fixture.creation().requestId();
    fixture
        .transaction()
        .executeWithoutResult(
            status -> fixture.lifecycleRepository().claim(requestId, 1, UUID.randomUUID()));

    assertThatThrownBy(
            () ->
                fixture
                    .transaction()
                    .executeWithoutResult(
                        status ->
                            assertThat(
                                    fixture
                                        .jdbc()
                                        .update(
                                            "UPDATE subscription_provisioning_work SET phase = 'AWAITING_PAYMENT', row_version = row_version + 1 WHERE request_id = ? AND phase = 'CLAIMED'",
                                            requestId))
                                .isEqualTo(1)))
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getMessage())
                  .contains("First invoice and exact awaiting-payment custody must commit together");
            });
    assertClaimedWithoutInvoice(fixture);
  }

  @Test
  void invoiceWithoutAwaitingPaymentRollsBack(@TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    // Simulate an acknowledged write that leaves the work row unchanged.
    fixture
        .jdbc()
        .execute(
            """
            CREATE FUNCTION preserve_claimed_work() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN
                RETURN OLD;
            END;
            $$;
            """);
    fixture
        .jdbc()
        .execute(
            """
            CREATE TRIGGER zz_preserve_claimed_work BEFORE UPDATE ON subscription_provisioning_work
            FOR EACH ROW WHEN (NEW.phase = 'AWAITING_PAYMENT')
            EXECUTE FUNCTION preserve_claimed_work();
            """);

    assertThatThrownBy(fixture::awaitFirstInvoice)
        .rootCause()
        .isInstanceOfSatisfying(
            PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getMessage())
                  .contains("First invoice and exact awaiting-payment custody must commit together");
            });
    assertClaimedWithoutInvoice(fixture);
    assertThat(
            fixture
                .jdbc()
                .queryForObject("SELECT count(*) FROM subscription_provider_history", Integer.class))
        .isZero();
  }

  @Test
  void exactInvoiceAndAwaitingPaymentCommitTogether(@TempDir Path custodyRoot) {
    var fixture = fixture(custodyRoot);
    var invoice = fixture.awaitFirstInvoice().invoice();
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    """
                    SELECT work.phase = 'AWAITING_PAYMENT'
                        AND invoice.checkout_transaction_id = work.checkout_transaction_id
                    FROM subscription_first_invoices invoice
                    JOIN subscription_provisioning_work work ON work.request_id = invoice.creation_request_id
                    WHERE invoice.subscription_id = ?
                    """,
                    Boolean.class,
                    invoice.subscriptionId()))
        .isTrue();
  }

  private static void assertClaimedWithoutInvoice(
      CanonicalHostingSubscriptionTestFixture.Fixture fixture) {
    assertThat(
            fixture
                .jdbc()
                .queryForObject(
                    "SELECT phase FROM subscription_provisioning_work WHERE request_id = ?",
                    String.class,
                    fixture.creation().requestId()))
        .isEqualTo("CLAIMED");
    assertThat(
            fixture
                .jdbc()
                .queryForObject("SELECT count(*) FROM subscription_first_invoices", Integer.class))
        .isZero();
  }

  private static CanonicalHostingSubscriptionTestFixture.Fixture fixture() {
    return CanonicalHostingSubscriptionTestFixture.create(newSchema());
  }

  private static CanonicalHostingSubscriptionTestFixture.Fixture fixture(Path custodyRoot) {
    return CanonicalHostingSubscriptionTestFixture.create(newSchema(), custodyRoot);
  }

  private static DataSource newSchema() {
    String schema = "first_invoice_custody_" + UUID.randomUUID().toString().replace("-", "");
    var source = POSTGRES.dataSource(schema);
    Flyway.configure()
        .dataSource(source)
        .schemas(schema)
        .defaultSchema(schema)
        .placeholders(Map.of("serviceSchema", schema))
        .locations("classpath:db/migration", "classpath:db/migration/saga")
        .load()
        .migrate();
    return source;
  }
}
