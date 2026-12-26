package net.firedevops.firemud.entitymanagement.items;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.jooq.DSLContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Purge the oldest changes in bounded independent transactions. Never touches batch answers. */
public final class ItemHistory {
  private final DSLContext dsl;
  private final TransactionTemplate transaction;
  private final int days;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The injected DSLContext is a shared service dependency")
  public ItemHistory(DSLContext dsl, PlatformTransactionManager transactions, int days) {
    if (days < 1) throw new IllegalArgumentException("Invalid item audit retention");
    this.dsl = dsl;
    this.transaction = new TransactionTemplate(transactions);
    this.days = days;
  }

  @Scheduled(fixedDelay = 1000, initialDelay = 1000)
  public void clean() {
    transaction.executeWithoutResult(status -> {
      dsl.execute("SET LOCAL lock_timeout = '50ms'");
      dsl.execute(
          """
          DELETE FROM entity_item_change WHERE ctid=ANY(ARRAY(
            SELECT ctid FROM entity_item_change WHERE changed_at < statement_timestamp() - ? * interval '1 day'
            ORDER BY changed_at LIMIT 1000 FOR UPDATE SKIP LOCKED
          ))
          """,
          days);
    });
  }
}
