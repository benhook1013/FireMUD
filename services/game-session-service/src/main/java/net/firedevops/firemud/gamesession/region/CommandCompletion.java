package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.gamesession.region.CommandSql.*;

import com.google.protobuf.InvalidProtocolBufferException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import net.firedevops.firemud.common.command.CommandTransitions.NoticeRecipient;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Notice;
import net.firedevops.firemud.gamesession.region.RegionCommands.RecipientKind;
import net.firedevops.firemud.gamesession.region.RegionCommands.Result;
import net.firedevops.firemud.gamesession.v1.CommandNoticeEntry;
import net.firedevops.firemud.gamesession.v1.TickNoticePayload;
import org.jooq.DSLContext;
import org.jooq.Record;

/** Removes exactly the winning working rows. Results, capacity and delivery commit together. */
final class CommandCompletion {
  private CommandCompletion() {}

  record End(
      String tenant_id,
      String game_instance_id,
      String command_id,
      String batch_id,
      State outcome,
      String reason,
      Long version,
      Long room,
      long broken) {
    static End drop(Record row, State state, String reason, long broken) {
      return new End(
          text(row, "tenant_id"),
          text(row, "game_instance_id"),
          text(row, "command_id"),
          null,
          state,
          reason,
          null,
          null,
          broken);
    }
  }

  private record Destination(
      String tenant_id,
      String game_instance_id,
      String region_id,
      long region_epoch,
      String recipient_kind,
      String recipient) {}

  private record Delivery(Destination destination, String payload) {}

  record BrokenActor(
      String tenant_id, String game_instance_id, String namespace_id, String actor_id) {
    BrokenActor(Record r) {
      this(
          text(r, "tenant_id"),
          text(r, "game_instance_id"),
          text(r, "namespace_id"),
          text(r, "actor_id"));
    }
  }

  static void archive(DSLContext tx, Collection<End> ends, Long tick, boolean release) {
    archive(tx, ends, tick, release, List.of());
  }

  static void archive(
      DSLContext tx,
      Collection<End> ends,
      Long tick,
      boolean release,
      Collection<BrokenActor> refused) {
    if (ends.isEmpty() && refused.isEmpty()) return;
    var rows = ends.isEmpty() ? List.<Record>of() : remove(tx, ends, tick, release);
    var broken = new java.util.LinkedHashSet<>(refused);
    for (var row : rows) if (number(row, "broken") > 0) broken.add(new BrokenActor(row));
    deliver(tx, rows, tick, broken);
  }

  private static List<Record> remove(
      DSLContext tx, Collection<End> ends, Long tick, boolean release) {
    var rows =
        tx.fetch(
            """
            with decisions as (
              select * from jsonb_to_recordset(?::jsonb) as d(tenant_id uuid,game_instance_id uuid,command_id uuid,
                batch_id uuid,outcome text,reason text,version bigint,room bigint,broken bigint)
            ), removed as (
              delete from gs_region_command c using decisions d
              where (c.tenant_id,c.game_instance_id,c.command_id)=(d.tenant_id,d.game_instance_id,d.command_id)
                and c.batch_id is not distinct from d.batch_id
                and ((c.state='WAITING' and d.outcome='NOT_APPLIED')
                  or (c.state='IN_BATCH' and d.outcome in ('APPLIED','REFUSED','NEVER')))
              returning c.*,d.outcome,d.reason,d.version,d.room,d.broken
            ), saved as (
              insert into gs_command_history(tenant_id,game_instance_id,command_id,subject_id,actor_id,
                region_id,region_epoch,tick_id,batch_id,effect_id,result_version,finished_at,ordinal,
                content_fingerprint,state,reason)
              select tenant_id,game_instance_id,command_id,subject_id,actor_id,region_id,region_epoch,
                case when batch_id is not null then ?::bigint end,batch_id,effect_id,version,
                statement_timestamp(),ordinal,content_fingerprint,outcome,reason from removed returning command_id
            ), freed as (
              update gs_command_session s set places_used=s.places_used-r.n
              from (select tenant_id,game_instance_id,namespace_id,actor_id,count(*) as n
                from removed where session_id is not null group by 1,2,3,4) r
              where ? and (s.tenant_id,s.game_instance_id,s.namespace_id,s.actor_id)
                =(r.tenant_id,r.game_instance_id,r.namespace_id,r.actor_id) returning r.n
            )
            select r.*, (select coalesce(sum(n),0) from freed) as released, (select count(session_id) from removed) as charged from removed r
              order by ordinal nulls last,actor_order,command_id
            """,
            json(ends),
            tick,
            release);
    require(
        rows.size() == ends.size()
            && (!release
                || number(rows.getFirst(), "released") == number(rows.getFirst(), "charged")));
    return rows;
  }

  private static void deliver(
      DSLContext tx, List<Record> rows, Long tick, Collection<BrokenActor> broken) {
    var notices = new LinkedHashMap<Destination, TickNoticePayload.Builder>();
    var replies = new java.util.HashMap<Address, CommandNoticeEntry.Builder>();
    for (var r : rows) {
      var dest =
          new Destination(
              text(r, "tenant_id"),
              text(r, "game_instance_id"),
              text(r, "region_id"),
              number(r, "region_epoch"),
              r.get("session_id") == null ? "SERVICE" : "CONNECTION",
              r.get("session_id") == null ? text(r, "source_kind") : text(r, "connection_server"));
      var entry =
          notices
              .computeIfAbsent(dest, ignored -> TickNoticePayload.newBuilder())
              .addEntriesBuilder()
              .setCommandId(text(r, "command_id"))
              .setState(text(r, "outcome"));
      if (r.get("session_id") != null) {
        var holder = address(r);
        entry.setHolder(holder.holder());
        replies.putIfAbsent(holder, entry);
      }
      if (r.get("reason") != null) entry.setReason(text(r, "reason"));
      if (r.get("version") != null) entry.setResultVersion(number(r, "version"));
      if (r.get("room") != null) entry.setRoomInstanceId(number(r, "room"));
      if (number(r, "broken") > 0) {
        entry.setBrokenPath(number(r, "broken"));
      }
    }
    // A transfer can leave all the command replies addressed to the old holder.
    // The current holder still needs the durable path watermark, even on an empty queue.
    if (!broken.isEmpty()) {
      for (var current :
          tx.fetch(
              """
              select s.*,a.region_id,a.region_epoch,a.broken_path from gs_command_session s
              join gs_command_actor a using(tenant_id,game_instance_id,namespace_id,actor_id)
              join jsonb_to_recordset(?::jsonb) k(tenant_id uuid,game_instance_id uuid,namespace_id uuid,actor_id uuid)
                using(tenant_id,game_instance_id,namespace_id,actor_id)
              where a.broken_path>0
              """,
              json(broken))) {
        var holder = address(current);
        long watermark = number(current, "broken_path");
        var reply = replies.get(holder);
        if (reply != null) {
          reply.setBrokenPath(Math.max(reply.getBrokenPath(), watermark));
          continue;
        }
        var dest =
            new Destination(
                text(current, "tenant_id"),
                text(current, "game_instance_id"),
                text(current, "region_id"),
                number(current, "region_epoch"),
                "CONNECTION",
                holder.server());
        notices
            .computeIfAbsent(dest, ignored -> TickNoticePayload.newBuilder())
            .addEntries(
                CommandNoticeEntry.newBuilder()
                    .setHolder(holder.holder())
                    .setBrokenPath(watermark));
      }
    }
    if (notices.isEmpty()) return;
    var deliveries = new ArrayList<Delivery>();
    notices.forEach((destination, payload) ->
        deliveries.add(
            new Delivery(
                destination, Base64.getEncoder().encodeToString(payload.build().toByteArray()))));
    require(
        tx.execute(
                """
                insert into gs_tick_notice(notice_id,tenant_id,game_instance_id,region_id,region_epoch,tick_id,
                     recipient_kind,recipient,created_at,payload)
                select uuidv7(),d.tenant_id,d.game_instance_id,d.region_id,d.region_epoch,?::bigint,
                     d.recipient_kind,d.recipient,statement_timestamp(),decode(n.payload,'base64')
                from jsonb_to_recordset(?::jsonb) as n(destination jsonb,payload text)
                cross join lateral jsonb_to_record(n.destination) as d(tenant_id uuid,game_instance_id uuid,
                   region_id uuid,region_epoch bigint,recipient_kind text,recipient text)
                """,
                tick,
                json(deliveries))
            == deliveries.size());
  }

  static Notice notice(Record row) {
    try {
      var payload = TickNoticePayload.parseFrom(row.get("payload", byte[].class));
      List<Result> results = new ArrayList<>();
      var recipient = NoticeRecipient.valueOf(text(row, "recipient_kind"));
      for (var e : payload.getEntriesList()) {
        require(recipient.accepts(e));
        var address =
            e.hasHolder()
                ? Optional.of(new Address(region(row), text(row, "recipient"), e.getHolder()))
                : Optional.<Address>empty();
        boolean pathOnly = !e.hasCommandId();
        results.add(
            new Result(
                address,
                e.getCommandId(),
                pathOnly ? State.NOT_APPLIED : State.valueOf(e.getState()),
                e.hasBrokenPath() ? Optional.of(e.getBrokenPath()) : Optional.empty(),
                pathOnly ? "PATH_BROKEN" : e.getReason(),
                e.hasResultVersion() ? Optional.of(e.getResultVersion()) : Optional.empty(),
                e.hasRoomInstanceId() ? Optional.of(e.getRoomInstanceId()) : Optional.empty()));
      }
      require(!results.isEmpty());
      return new Notice(
          text(row, "notice_id"),
          RecipientKind.valueOf(text(row, "recipient_kind")),
          text(row, "recipient"),
          results);
    } catch (InvalidProtocolBufferException invalid) {
      throw new IllegalStateException("Invalid command delivery payload", invalid);
    }
  }
}
