package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.gamesession.region.CommandSql.*;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;

/** Invoked at startup and periodically by the installation. All times come from PostgreSQL. */
public final class CommandHistory {
  public static final long PIECE_MS = Duration.ofMinutes(15).toMillis();
  private final DSLContext db;
  private final Duration allowance;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Uses the injected maintenance pool")
  public CommandHistory(DSLContext db, Duration futureAllowance) {
    if (futureAllowance.isNegative()) throw new IllegalArgumentException("Invalid time allowance");
    this.db = db;
    this.allowance = futureAllowance;
  }

  /** Local SQL only. Reference creators must take the same piece lock and check existence. */
  @FunctionalInterface
  public interface Clearance {
    boolean noEffectRecoveryOrHold(DSLContext tx, Instant start, Instant end);
  }

  public record Health(
      Duration cutoffLag, int missingPieces, int eligibleByAge, Instant oldestPiece) {}

  private record Window(long floor, long through, long now, long lag) {}

  private Window window(DSLContext tx) {
    var row =
        tx.fetchSingle(
            """
            select refuse_before,statement_timestamp() as db_now,
              greatest(0,extract(epoch from statement_timestamp()-keep_for-refuse_before)*1000)::bigint as lag
            from gs_command_cutoff where singleton
            """);
    long now = row.get("db_now", OffsetDateTime.class).toInstant().toEpochMilli();
    long first = row.get("refuse_before", OffsetDateTime.class).toInstant().toEpochMilli();
    return new Window(
        first - first % PIECE_MS, now + allowance.toMillis() + PIECE_MS, now, number(row, "lag"));
  }

  public void prepare() {
    Window window = transaction(db, this::window);
    var pieces = transaction(db, CommandHistory::pieces);
    for (long ms = window.floor(); ms <= window.through(); ms += PIECE_MS) {
      if (pieces.contains(ms)) continue;
      long edge = ms;
      transaction(
          db,
          tx -> {
            tx.fetch("select pg_advisory_xact_lock(?::bigint)", edge);
            return tx.fetch("select gs_prepare_command_piece(?::bigint)", edge);
          });
    }
  }

  private static List<Long> pieces(DSLContext tx) {
    return tx.fetch(
            """
            select substring(c.relname from '^gs_history_([0-9]+)$')::bigint as ms
            from pg_inherits i join pg_class c on c.oid=i.inhrelid
            where i.inhparent='gs_command_history'::regclass and not i.inhdetachpending order by ms
            """)
        .getValues("ms", Long.class);
  }

  public Health health() {
    return transaction(
        db,
        tx -> {
          Window w = window(tx);
          var pieces = pieces(tx);
          int missing = 0;
          for (long ms = w.floor(); ms <= w.through(); ms += PIECE_MS)
            if (!pieces.contains(ms)) missing++;
          return new Health(
              Duration.ofMillis(w.lag()),
              missing,
              (int) pieces.stream().filter(edge -> edge < w.floor()).count(),
              pieces.isEmpty() ? null : Instant.ofEpochMilli(pieces.getFirst()));
        });
  }

  private static boolean restorePending(DSLContext tx) {
    return tx.fetchSingle(
            "select restore_pending from gs_command_cutoff where singleton for update")
        .get(0, Boolean.class);
  }

  /**
   * Run periodically. An unreconciled restore blocks both cutoff advancement and removal. Each
   * eligible piece gets its own transaction and a busy piece can wait for the next pass.
   */
  public List<Instant> clean(Clearance clearance) {
    boolean enabled =
        transaction(
            db,
            tx -> {
              if (restorePending(tx)) return false;
              require(
                  tx.execute(
                          """
                          update gs_command_cutoff set refuse_before=greatest(refuse_before,clock_timestamp()-keep_for)
                          where singleton
                          """)
                      == 1);
              return true;
            });
    if (!enabled) return List.of();
    // A new transaction after committing the cutoff prevents a concurrent admission
    // from entering the range while its last visible row disappears.
    List<Long> candidates =
        transaction(
            db,
            tx -> {
              if (restorePending(tx)) return List.of();
              long floor = window(tx).floor();
              return pieces(tx).stream().filter(start -> start < floor).toList();
            });
    var removed = new ArrayList<Instant>();
    for (long ms : candidates) {
      var start = Instant.ofEpochMilli(ms);
      try {
        if (transaction(
            db,
            tx -> {
              if (!tx.fetchSingle("select pg_try_advisory_xact_lock(?::bigint)", ms)
                      .get(0, Boolean.class)
                  || restorePending(tx)
                  || !clearance.noEffectRecoveryOrHold(tx, start, start.plusMillis(PIECE_MS)))
                return false;
              if (!pieces(tx).contains(ms)) return false;
              return tx.fetchSingle("select gs_drop_command_piece(?::bigint)", ms)
                  .get(0, Boolean.class);
            })) removed.add(start);
      } catch (DataAccessException busy) {
        if (!"55P03".equals(busy.sqlState())) throw busy;
      }
    }
    return List.copyOf(removed);
  }
}
