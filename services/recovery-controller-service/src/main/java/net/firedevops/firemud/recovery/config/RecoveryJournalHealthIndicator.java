package net.firedevops.firemud.recovery.config;

import jakarta.annotation.PreDestroy;
import java.sql.SQLException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import javax.sql.DataSource;
import net.firedevops.firemud.recovery.journal.JooqInitialGameplayReleaseJournal;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.stereotype.Component;

@Component
@DependsOnDatabaseInitialization
final class RecoveryJournalHealthIndicator implements HealthIndicator {
  private static final int PROBE_TIMEOUT_SECONDS = 2;
  private static final long PROBE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(PROBE_TIMEOUT_SECONDS);
  private static final String CANONICAL_DEPARSE = "SET LOCAL quote_all_identifiers = 'off'";
  private static final String CHECK =
      """
      SELECT
        current_setting('transaction_read_only') = 'off'
        AND current_setting('fsync') = 'on'
        AND current_setting('server_encoding') = 'UTF8'
        AND current_setting('synchronous_commit') IN ('on', 'local', 'remote_write', 'remote_apply')
        AND current_setting('log_error_verbosity') = 'terse'
        AND current_setting('log_parameter_max_length_on_error') = '0'
        AND current_setting('log_parameter_max_length') = '0'
        AND
      """
          + JooqInitialGameplayReleaseJournal.DURABLE_JOURNAL_RELATIONS
          + """
            AND (SELECT count(*) = 11 AND count(DISTINCT version) FILTER (WHERE success AND (
               (version = '1' AND script = 'V1__initial_gameplay_release_journal.sql')
               OR (version = '2' AND script = 'V2__retain_initial_gameplay_release_attempt_closure.sql')
               OR (version = '3'
                   AND script = 'V3__require_dispatch_attempt_for_non_pending_effects.sql')
               OR (version = '4'
                   AND script = 'V4__retain_typed_retry_provenance.sql')
               OR (version = '5'
                   AND script = 'V5__retain_local_dispatch_uncertainty.sql')
               OR (version = '6'
                   AND script = 'V6__retain_latest_preparation_observation.sql')
               OR (version = '7'
                   AND script = 'V7__retain_preparation_receipt_identities.sql')
               OR (version = '8'
                   AND script = 'V8__require_pending_effect_without_dispatch_timestamp.sql')
               OR (version = '9'
                   AND script = 'V9__require_pristine_pending_attempt.sql')
               OR (version = '10'
                   AND script = 'V10__refuse_pending_effects_with_retained_attempts.sql')
               OR (version = '11'
                   AND script = 'V11__retain_owner_rejection_refresh_floor.sql'))) = 11
             FROM recovery_control.flyway_schema_history_recovery_control
             WHERE version IS NOT NULL OR type <> 'SCHEMA')
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_class
              WHERE oid = 'recovery_control.flyway_schema_history_recovery_control'::regclass
                AND relpersistence = 'p')
            AND has_table_privilege(
              'recovery_control.initial_gameplay_release_attempt_local_no_send', 'INSERT')
            AND has_table_privilege(
              'recovery_control.initial_gameplay_release_operation', 'INSERT')
            AND has_table_privilege(
              'recovery_control.initial_gameplay_release_operation', 'UPDATE')
            AND has_table_privilege(
              'recovery_control.initial_gameplay_release_transition', 'INSERT')
            AND has_table_privilege(
              'recovery_control.initial_gameplay_release_outbox', 'INSERT')
            AND has_table_privilege(
              'recovery_control.initial_gameplay_release_outbox', 'UPDATE')
            AND has_table_privilege(
              'recovery_control.initial_gameplay_release_attempt_closure', 'INSERT')
            AND has_table_privilege(
              'recovery_control.initial_gameplay_release_attempt_rejection', 'INSERT')
            AND has_table_privilege(
              'recovery_control.initial_gameplay_release_preparation_receipt', 'INSERT')
            AND EXISTS (
              SELECT 1
              FROM pg_catalog.pg_constraint c
              JOIN pg_catalog.pg_index i ON i.indexrelid = c.conindid
              WHERE c.conrelid = 'recovery_control.initial_gameplay_release_preparation_receipt'::regclass
                AND c.contype = 'p' AND c.convalidated AND NOT c.condeferrable
                AND i.indisvalid AND i.indisready AND i.indislive AND i.indimmediate
                AND cardinality(c.conkey) = 2
                AND c.conkey = ARRAY(
                  SELECT a.attnum
                  FROM pg_catalog.pg_attribute a
                  WHERE a.attrelid = c.conrelid AND NOT a.attisdropped
                    AND ((a.attname = 'outbox_id' AND a.atttypid = 'pg_catalog.uuid'::regtype)
                      OR (a.attname = 'identity_digest'
                        AND a.atttypid = 'pg_catalog.bpchar'::regtype AND a.atttypmod = 68))
                  ORDER BY CASE a.attname WHEN 'outbox_id' THEN 0 ELSE 1 END))
            AND EXISTS (
              SELECT 1
              FROM pg_catalog.pg_constraint c
              JOIN pg_catalog.pg_attribute child ON child.attrelid = c.conrelid
                AND child.attname = 'outbox_id' AND NOT child.attisdropped
              JOIN pg_catalog.pg_attribute parent ON parent.attrelid = c.confrelid
                AND parent.attname = 'outbox_id' AND NOT parent.attisdropped
              WHERE c.conrelid = 'recovery_control.initial_gameplay_release_preparation_receipt'::regclass
                AND c.confrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND c.conname = 'initial_gameplay_release_preparation_receipt_outbox_id_fkey'
                AND c.contype = 'f' AND c.convalidated AND c.conenforced
                AND NOT c.condeferrable AND NOT c.condeferred
                -- V7 uses MATCH SIMPLE with NO ACTION for both parent changes.
                AND c.confmatchtype = 's' AND c.confupdtype = 'a' AND c.confdeltype = 'a'
                AND c.conkey = ARRAY[child.attnum] AND c.confkey = ARRAY[parent.attnum])
            AND NOT EXISTS (
              SELECT 1
              FROM pg_catalog.pg_index i
              JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid
                 AND a.attnum = i.indkey[0] AND NOT a.attisdropped
              WHERE i.indrelid = 'recovery_control.initial_gameplay_release_preparation_receipt'::regclass
                AND i.indisunique AND i.indisready AND i.indislive AND i.indnkeyatts = 1
                AND a.attname IN ('outbox_id', 'identity_digest'))
            AND EXISTS (
              SELECT 1
              FROM pg_catalog.pg_constraint c
              JOIN pg_catalog.pg_index i ON i.indexrelid = c.conindid
              WHERE c.conrelid = 'recovery_control.initial_gameplay_release_attempt_rejection'::regclass
                AND c.contype = 'p' AND c.convalidated AND NOT c.condeferrable
                AND i.indisvalid AND i.indisready AND i.indislive AND i.indimmediate
                AND c.conkey = ARRAY(
                  SELECT a.attnum
                  FROM pg_catalog.pg_attribute a
                  WHERE a.attrelid = c.conrelid AND NOT a.attisdropped
                    AND ((a.attname = 'outbox_id' AND a.atttypid = 'pg_catalog.uuid'::regtype)
                      OR (a.attname = 'attempt_id' AND a.atttypid = 'pg_catalog.uuid'::regtype))
                  ORDER BY CASE a.attname WHEN 'outbox_id' THEN 0 ELSE 1 END))
            AND NOT EXISTS (
              SELECT 1
              FROM pg_catalog.pg_index i
              JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid
                 AND a.attnum = i.indkey[0] AND NOT a.attisdropped
              WHERE i.indrelid = 'recovery_control.initial_gameplay_release_attempt_rejection'::regclass
                AND i.indisunique AND i.indisready AND i.indislive AND i.indnkeyatts = 1
                AND a.attname = 'outbox_id')
            AND EXISTS (
              SELECT 1
              FROM pg_catalog.pg_constraint c
              JOIN pg_catalog.pg_index i ON i.indexrelid = c.conindid
              WHERE c.conrelid = 'recovery_control.initial_gameplay_release_attempt_local_no_send'::regclass
                AND c.contype = 'p' AND c.convalidated AND NOT c.condeferrable
                AND i.indisvalid AND i.indisready AND i.indislive AND i.indimmediate
                AND c.conkey = ARRAY(
                  SELECT a.attnum
                  FROM pg_catalog.pg_attribute a
                  WHERE a.attrelid = c.conrelid AND NOT a.attisdropped
                    AND a.attname IN ('outbox_id', 'attempt_id', 'attempt_ordinal')
                  ORDER BY CASE a.attname WHEN 'outbox_id' THEN 0 WHEN 'attempt_id' THEN 1 ELSE 2 END))
            AND (SELECT count(*) = 3
              FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_attempt_local_no_send'::regclass
                AND NOT attisdropped AND attnotnull
                AND ((attname = 'outbox_id' AND atttypid = 'pg_catalog.uuid'::regtype)
                  OR (attname = 'attempt_id' AND atttypid = 'pg_catalog.uuid'::regtype)
                  OR (attname = 'attempt_ordinal' AND atttypid = 'pg_catalog.int4'::regtype)))
            AND NOT EXISTS (
              SELECT 1
              FROM pg_catalog.pg_index i
              JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid
                AND a.attnum = i.indkey[0] AND NOT a.attisdropped
              LEFT JOIN pg_catalog.pg_attribute b ON b.attrelid = i.indrelid
                AND b.attnum = i.indkey[1] AND NOT b.attisdropped
              WHERE i.indrelid = 'recovery_control.initial_gameplay_release_attempt_local_no_send'::regclass
                AND i.indisunique AND i.indisready AND i.indislive
                AND ((i.indnkeyatts = 1
                    AND a.attname IN ('outbox_id', 'attempt_id', 'attempt_ordinal'))
                  OR (i.indnkeyatts = 2 AND a.attname IN ('outbox_id', 'attempt_id')
                    AND b.attname IN ('outbox_id', 'attempt_id'))))
            AND NOT EXISTS (
              SELECT 1
              FROM (VALUES
                ('operation_id', 'pg_catalog.uuid'::regtype, -1, true),
                ('operation_kind', 'pg_catalog.varchar'::regtype, 44, true),
                ('target_namespace', 'pg_catalog.varchar'::regtype, 257, true),
                ('playable_state_namespace_id', 'pg_catalog.uuid'::regtype, -1, true),
                ('peer_storage_binding', 'pg_catalog.jsonb'::regtype, -1, true),
                ('scope_payload', 'pg_catalog.jsonb'::regtype, -1, true),
                ('evidence_ref', 'pg_catalog.text'::regtype, -1, true),
                ('scope_digest', 'pg_catalog.bpchar'::regtype, 68, true),
                ('maintenance_lock_identity', 'pg_catalog.uuid'::regtype, -1, true),
                ('phase', 'pg_catalog.varchar'::regtype, 36, true),
                ('evidence_snapshot', 'pg_catalog.jsonb'::regtype, -1, false),
                ('evidence_identity', 'pg_catalog.text'::regtype, -1, false),
                ('evidence_digest', 'pg_catalog.bpchar'::regtype, 68, false),
                ('revision', 'pg_catalog.int8'::regtype, -1, true),
                ('created_at', 'pg_catalog.timestamptz'::regtype, -1, true),
                ('updated_at', 'pg_catalog.timestamptz'::regtype, -1, true),
                ('finalized_at', 'pg_catalog.timestamptz'::regtype, -1, false)
              ) AS required(column_name, column_type, type_modifier, required_not_null)
              LEFT JOIN pg_catalog.pg_attribute a
                ON a.attrelid = 'recovery_control.initial_gameplay_release_operation'::regclass
                AND a.attname = required.column_name AND NOT a.attisdropped
                AND a.atttypid = required.column_type AND a.atttypmod = required.type_modifier
                AND a.attnotnull = required.required_not_null
                AND (a.attname NOT IN ('evidence_snapshot', 'evidence_identity', 'evidence_digest', 'finalized_at')
                     OR NOT a.atthasdef)
              WHERE a.attnum IS NULL)
            AND NOT EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute a
              WHERE a.attrelid = 'recovery_control.initial_gameplay_release_operation'::regclass
                AND a.attnum > 0 AND NOT a.attisdropped AND a.attnotnull
                AND NOT a.atthasdef AND a.attidentity = '' AND a.attgenerated = ''
                -- These are the columns supplied explicitly by create.
                AND a.attname NOT IN ('operation_id', 'operation_kind', 'target_namespace',
                  'playable_state_namespace_id', 'peer_storage_binding', 'scope_payload',
                  'evidence_ref', 'scope_digest', 'maintenance_lock_identity', 'phase', 'revision',
                  'created_at', 'updated_at'))
            AND (SELECT count(DISTINCT pg_catalog.pg_get_expr(c.conbin, c.conrelid)) = 3
              FROM pg_catalog.pg_constraint c
              WHERE c.conrelid = 'recovery_control.initial_gameplay_release_operation'::regclass
                AND c.contype = 'c' AND c.convalidated AND c.conenforced
                AND pg_catalog.pg_get_expr(c.conbin, c.conrelid) IN (
                  '(revision > 0)',
                  '(((phase)::text = ''finalized''::text) = (finalized_at IS NOT NULL))',
                  '(((evidence_snapshot IS NULL) AND (evidence_identity IS NULL)'
                  || ' AND (evidence_digest IS NULL)) OR ((evidence_snapshot IS NOT NULL)'
                  || ' AND (evidence_identity IS NOT NULL) AND (evidence_digest IS NOT NULL)))'))
            AND (SELECT count(DISTINCT a.attname) = 2
              FROM pg_catalog.pg_index i
              JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid
                 AND a.attnum = i.indkey[0] AND NOT a.attisdropped
              WHERE i.indrelid = 'recovery_control.initial_gameplay_release_operation'::regclass
                AND i.indisunique AND i.indisvalid AND i.indisready AND i.indislive AND i.indimmediate
                AND i.indpred IS NULL AND i.indnkeyatts = 1
                AND a.atttypid = 'pg_catalog.uuid'::regtype AND a.attnotnull
                AND a.attname IN ('operation_id', 'maintenance_lock_identity'))
            AND NOT EXISTS (
              -- Targetless ON CONFLICT DO NOTHING requires immediate arbiters on both tables.
              SELECT 1 FROM pg_catalog.pg_index i
              WHERE i.indrelid IN (
                'recovery_control.initial_gameplay_release_operation'::regclass,
                'recovery_control.initial_gameplay_release_preparation_receipt'::regclass)
                AND (i.indisunique OR i.indisexclusion)
                AND i.indisvalid AND i.indisready AND i.indislive AND NOT i.indimmediate)
            AND EXISTS (
              SELECT 1
              FROM pg_catalog.pg_index i
              JOIN pg_catalog.pg_attribute first_key ON first_key.attrelid = i.indrelid
                 AND first_key.attnum = i.indkey[0] AND NOT first_key.attisdropped
              JOIN pg_catalog.pg_attribute second_key ON second_key.attrelid = i.indrelid
                 AND second_key.attnum = i.indkey[1] AND NOT second_key.attisdropped
              WHERE i.indrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND i.indisunique AND i.indisvalid AND i.indisready AND i.indislive AND i.indimmediate
                AND i.indpred IS NULL AND i.indnkeyatts = 2
                AND first_key.attnotnull AND second_key.attnotnull
                AND first_key.attname = 'operation_id'
                AND first_key.atttypid = 'pg_catalog.uuid'::regtype
                AND second_key.attname = 'effect_kind'
                AND second_key.atttypid = 'pg_catalog.varchar'::regtype
                AND second_key.atttypmod = 52)
            AND EXISTS (
              SELECT 1
              FROM pg_catalog.pg_index i
              JOIN pg_catalog.pg_attribute first_key ON first_key.attrelid = i.indrelid
                 AND first_key.attnum = i.indkey[0] AND NOT first_key.attisdropped
              JOIN pg_catalog.pg_attribute second_key ON second_key.attrelid = i.indrelid
                 AND second_key.attnum = i.indkey[1] AND NOT second_key.attisdropped
              WHERE i.indrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND i.indisunique AND i.indisvalid AND i.indisready AND i.indislive AND i.indimmediate
                AND i.indpred IS NULL AND i.indnkeyatts = 2
                AND first_key.attnotnull AND second_key.attnotnull
                AND ((first_key.attname = 'operation_id' AND second_key.attname = 'effect_id')
                  OR (first_key.attname = 'effect_id' AND second_key.attname = 'operation_id'))
                AND first_key.atttypid = 'pg_catalog.uuid'::regtype
                AND second_key.atttypid = 'pg_catalog.uuid'::regtype)
            AND EXISTS (
              SELECT 1
              FROM pg_catalog.pg_index i
              JOIN pg_catalog.pg_attribute operation ON operation.attrelid = i.indrelid
                AND operation.attnum IN (i.indkey[0], i.indkey[1]) AND NOT operation.attisdropped
              JOIN pg_catalog.pg_attribute verb ON verb.attrelid = i.indrelid
                AND verb.attnum IN (i.indkey[0], i.indkey[1]) AND NOT verb.attisdropped
              WHERE i.indrelid = 'recovery_control.initial_gameplay_release_transition'::regclass
                AND i.indisunique AND i.indisvalid AND i.indisready AND i.indislive AND i.indimmediate
                AND i.indpred IS NULL AND i.indnkeyatts = 2
                AND operation.attname = 'operation_id' AND operation.attnotnull
                AND operation.atttypid = 'pg_catalog.uuid'::regtype
                AND verb.attname = 'verb' AND verb.attnotnull
                AND verb.atttypid = 'pg_catalog.varchar'::regtype AND verb.atttypmod = 28)
            AND NOT EXISTS (
              SELECT 1
              FROM pg_catalog.pg_index i
              JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid
                AND a.attnum = i.indkey[0] AND NOT a.attisdropped
              WHERE i.indrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND i.indisunique AND i.indisready AND i.indislive AND i.indnkeyatts = 1
                AND a.attname IN ('operation_id', 'effect_kind'))
            AND NOT EXISTS (
              SELECT 1
              FROM pg_catalog.pg_index i
              JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid
                AND a.attnum = i.indkey[0] AND NOT a.attisdropped
              WHERE i.indrelid = 'recovery_control.initial_gameplay_release_transition'::regclass
                AND i.indisunique AND i.indisready AND i.indislive AND i.indnkeyatts = 1
                AND a.attname IN ('operation_id', 'verb'))
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_transition'::regclass
                AND attname = 'tuple_digest' AND NOT attisdropped AND attnotnull
                AND atttypid = 'pg_catalog.bpchar'::regtype AND atttypmod = 68)
            AND NOT EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute a
              WHERE a.attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND a.attnum > 0 AND NOT a.attisdropped AND a.attnotnull
                AND NOT a.atthasdef AND a.attidentity = '' AND a.attgenerated = ''
                -- These are the columns supplied explicitly by enqueueEffect.
                AND a.attname NOT IN ('outbox_id', 'operation_id', 'effect_id', 'effect_kind',
                  'operation_tuple_digest', 'payload_digest', 'payload', 'state', 'attempt_count',
                  'created_at', 'updated_at'))
            AND NOT EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute a
              WHERE a.attrelid = 'recovery_control.initial_gameplay_release_transition'::regclass
                AND a.attnum > 0 AND NOT a.attisdropped AND a.attnotnull
                AND NOT a.atthasdef AND a.attidentity = '' AND a.attgenerated = ''
                -- These are the columns supplied explicitly by recordTransition.
                AND a.attname NOT IN ('operation_id', 'verb', 'tuple_digest', 'tuple_payload',
                  'expected_phase', 'result_phase'))
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname = 'effect_id' AND NOT attisdropped AND attnotnull
                AND atttypid = 'pg_catalog.uuid'::regtype)
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname = 'state' AND NOT attisdropped AND attnotnull
                AND atttypid = 'pg_catalog.varchar'::regtype AND atttypmod = 24)
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname = 'readback_identity' AND NOT attisdropped AND NOT attnotnull
                AND NOT atthasdef
                AND atttypid = 'pg_catalog.text'::regtype)
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname = 'payload' AND NOT attisdropped AND attnotnull
                AND atttypid = 'pg_catalog.jsonb'::regtype)
            AND (SELECT count(*) = 2 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname IN ('operation_tuple_digest', 'payload_digest')
                AND NOT attisdropped AND attnotnull
                AND atttypid = 'pg_catalog.bpchar'::regtype AND atttypmod = 68)
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname = 'readback_digest' AND NOT attisdropped AND NOT attnotnull AND NOT atthasdef
                AND atttypid = 'pg_catalog.bpchar'::regtype AND atttypmod = 68)
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_attempt_closure'::regclass
                AND attname = 'attempt_id' AND NOT attisdropped AND attnotnull
                AND atttypid = 'pg_catalog.uuid'::regtype)
            AND EXISTS (
              SELECT 1
              FROM pg_catalog.pg_index i
              JOIN pg_catalog.pg_attribute outbox
                ON outbox.attrelid = i.indrelid AND outbox.attnum = i.indkey[0]
              JOIN pg_catalog.pg_attribute attempt
                ON attempt.attrelid = i.indrelid AND attempt.attnum = i.indkey[1]
              WHERE i.indrelid = 'recovery_control.initial_gameplay_release_attempt_closure'::regclass
                AND i.indisprimary AND i.indisvalid AND i.indisready AND i.indislive AND i.indimmediate
                AND i.indpred IS NULL AND i.indnkeyatts = 2
                AND outbox.attname = 'outbox_id' AND NOT outbox.attisdropped
                AND outbox.attnotnull AND outbox.atttypid = 'pg_catalog.uuid'::regtype
                AND attempt.attname = 'attempt_id')
            AND NOT EXISTS (
              SELECT 1
              FROM pg_catalog.pg_index i
              JOIN pg_catalog.pg_attribute outbox
                ON outbox.attrelid = i.indrelid AND outbox.attnum = i.indkey[0]
              WHERE i.indrelid = 'recovery_control.initial_gameplay_release_attempt_closure'::regclass
                AND i.indisunique AND i.indisready AND i.indislive AND i.indnkeyatts = 1
                AND outbox.attname = 'outbox_id' AND NOT outbox.attisdropped)
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_attempt_closure'::regclass
                AND attname = 'readback_digest' AND NOT attisdropped AND attnotnull
                AND atttypid = 'pg_catalog.bpchar'::regtype AND atttypmod = 68)
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname = 'last_outcome_code' AND NOT attisdropped AND NOT attnotnull AND NOT atthasdef
                AND (atttypid = 'pg_catalog.text'::regtype
                  OR (atttypid = 'pg_catalog.varchar'::regtype
                    -- varchar typmod includes the four-byte header. Outcome codes allow 64 characters.
                    AND (atttypmod = -1 OR atttypmod - 4 >= 64))))
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname = 'retry_provenance' AND NOT attisdropped AND NOT attnotnull
                AND NOT atthasdef
                AND atttypid = 'pg_catalog.text'::regtype)
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname = 'send_outcome_uncertain' AND NOT attisdropped AND NOT attnotnull
                AND NOT atthasdef AND atttypid = 'pg_catalog.bool'::regtype)
            AND (SELECT count(*) = 2
              FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND NOT attisdropped
                AND ((attname = 'attempt_count'
                      AND attnotnull AND atttypid = 'pg_catalog.int4'::regtype)
                  OR (attname = 'last_attempt_id'
                      AND NOT attnotnull AND NOT atthasdef AND atttypid = 'pg_catalog.uuid'::regtype)))
            AND (SELECT count(*) = 2
              FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_attempt_closure'::regclass
                AND attname IN ('dispatched_at', 'recorded_at') AND NOT attisdropped AND attnotnull
                AND atttypid = 'pg_catalog.timestamptz'::regtype AND atttypmod IN (-1, 6))
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname = 'readback_payload' AND NOT attisdropped AND NOT attnotnull AND NOT atthasdef
                AND atttypid = 'pg_catalog.jsonb'::regtype)
            AND (SELECT count(*) = 2
              FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_attempt_local_no_send'::regclass
                AND attname IN ('dispatched_at', 'recorded_at') AND NOT attisdropped AND attnotnull
                AND atttypid = 'pg_catalog.timestamptz'::regtype AND atttypmod IN (-1, 6))
            AND (SELECT count(*) = 2
              FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname IN ('acknowledged_at', 'last_dispatched_at')
                AND NOT attisdropped AND NOT attnotnull AND NOT atthasdef
                AND atttypid = 'pg_catalog.timestamptz'::regtype AND atttypmod = -1)
            AND (SELECT count(*) = 2
              FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND attname IN ('created_at', 'updated_at') AND NOT attisdropped AND attnotnull
                AND atttypid = 'pg_catalog.timestamptz'::regtype AND atttypmod IN (-1, 6))
            AND (SELECT count(*) = 2
              FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                AND NOT attisdropped AND NOT attnotnull AND NOT atthasdef
                AND ((attname = 'preparation_observation_payload'
                      AND atttypid = 'pg_catalog.jsonb'::regtype)
                  OR (attname = 'preparation_observation_digest'
                      AND atttypid = 'pg_catalog.bpchar'::regtype AND atttypmod = 68)))
            AND NOT EXISTS (
              -- Enforced NOT VALID checks still constrain future inserts and updates.
              SELECT 1
              FROM (VALUES
                ('initial_gameplay_release_outbox_attempt_count_check', '(attempt_count >= 0)'),
                ('initial_gameplay_release_outbox_check',
                  '(((readback_identity IS NULL) AND (readback_payload IS NULL)'
                  || ' AND (readback_digest IS NULL)) OR ((readback_identity IS NOT NULL)'
                  || ' AND (readback_payload IS NOT NULL) AND (readback_digest IS NOT NULL)))'),
                ('initial_gameplay_release_outbox_check1',
                  '(((state)::text = ''acknowledged''::text) = (acknowledged_at IS NOT NULL))'),
                ('initial_gameplay_release_outbox_effect_kind_check',
                  '((effect_kind)::text = ANY ((ARRAY[''prepare_playable_state_fenced''::character varying,'
                  || ' ''commit_owner_authorized_handoff''::character varying])::text[]))'),
                ('initial_gameplay_release_outbox_state_check',
                  '((state)::text = ANY ((ARRAY[''pending''::character varying, ''dispatched''::character varying,'
                  || ' ''retryable''::character varying, ''ambiguous''::character varying,'
                  || ' ''acknowledged''::character varying])::text[]))'),
                ('ck_release_outbox_non_pending_attempt',
                  '(((state)::text = ''pending''::text) OR ((attempt_count > 0)'
                  || ' AND (last_attempt_id IS NOT NULL)'
                  || ' AND (last_attempt_id <> ''00000000-0000-0000-0000-000000000000''::uuid)'
                  || ' AND (last_dispatched_at IS NOT NULL)))'),
                ('ck_release_outbox_pending_dispatch_timestamp',
                  '(((state)::text <> ''pending''::text) OR ((attempt_count = 0)'
                  || ' AND (last_attempt_id IS NULL) AND (last_dispatched_at IS NULL)))'),
                ('ck_release_outbox_pending_outcome',
                  '(((state)::text <> ''pending''::text) OR ((last_outcome_code IS NULL)'
                  || ' AND (send_outcome_uncertain IS NOT TRUE)'
                  || ' AND (readback_identity IS NULL) AND (readback_payload IS NULL)'
                  || ' AND (readback_digest IS NULL)))'),
                ('ck_release_outbox_preparation_observation',
                  '(((preparation_observation_payload IS NULL)'
                  || ' AND (preparation_observation_digest IS NULL))'
                  || ' OR ((preparation_observation_payload IS NOT NULL)'
                  || ' AND (preparation_observation_digest IS NOT NULL)'
                  || ' AND ((effect_kind)::text = ''prepare_playable_state_fenced''::text)'
                  || ' AND ((state)::text = ''acknowledged''::text)))'),
                ('ck_release_outbox_retry_provenance_shape',
                  '((retry_provenance IS NULL) OR (((state)::text = ''retryable''::text)'
                  || ' AND (retry_provenance = ANY (ARRAY[''local_no_send''::text,'
                  || ' ''owner_rejected''::text, ''owner_closure''::text]))))')
              ) AS expected(check_name, check_expression)
              FULL OUTER JOIN (
                SELECT c.conname::text AS check_name, c.convalidated, c.connoinherit,
                  pg_catalog.pg_get_expr(c.conbin, c.conrelid) AS check_expression
                FROM pg_catalog.pg_constraint c
                WHERE c.conrelid = 'recovery_control.initial_gameplay_release_outbox'::regclass
                  AND c.contype = 'c' AND c.conenforced
              ) actual USING (check_name, check_expression)
              WHERE expected.check_name IS NULL OR actual.check_name IS NULL
                OR NOT actual.convalidated OR actual.connoinherit)
            AND EXISTS (
              SELECT 1
              FROM pg_catalog.pg_attribute a
              JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
              WHERE a.attrelid = 'recovery_control.initial_gameplay_release_transition'::regclass
                AND a.attname = 'created_at' AND NOT a.attisdropped AND a.attnotnull
                AND a.atttypid = 'pg_catalog.timestamptz'::regtype AND a.atttypmod = -1
                AND pg_catalog.pg_get_expr(d.adbin, d.adrelid) = 'CURRENT_TIMESTAMP')
            AND (SELECT count(*) = 2
              FROM pg_catalog.pg_attribute a
              WHERE a.attrelid = 'recovery_control.initial_gameplay_release_transition'::regclass
                AND a.attname IN ('expected_phase', 'result_phase') AND NOT a.attisdropped
                AND a.attnotnull AND a.atttypid = 'pg_catalog.varchar'::regtype AND a.atttypmod = 36)
            AND EXISTS (
              SELECT 1
              FROM pg_catalog.pg_attribute a
              WHERE a.attrelid = 'recovery_control.initial_gameplay_release_transition'::regclass
                AND a.attname = 'tuple_payload' AND NOT a.attisdropped AND a.attnotnull
                AND a.atttypid = 'pg_catalog.jsonb'::regtype AND a.atttypmod = -1)
            AND NOT EXISTS (
              SELECT operation_id, operation_kind, target_namespace, playable_state_namespace_id,
                     peer_storage_binding, scope_payload, evidence_ref, scope_digest,
                     maintenance_lock_identity, phase, evidence_snapshot, evidence_identity,
                     evidence_digest, revision, created_at, updated_at, finalized_at
              FROM recovery_control.initial_gameplay_release_operation WHERE FALSE)
            AND NOT EXISTS (
              SELECT operation_id, verb, tuple_digest, tuple_payload, expected_phase, result_phase,
                     created_at
              FROM recovery_control.initial_gameplay_release_transition WHERE FALSE)
            AND NOT EXISTS (
              SELECT outbox_id, operation_id, effect_id, effect_kind, operation_tuple_digest,
                     payload_digest, payload, state, attempt_count, last_attempt_id, last_dispatched_at,
                     last_outcome_code, retry_provenance, send_outcome_uncertain,
                     readback_identity, readback_payload, readback_digest,
                     preparation_observation_payload, preparation_observation_digest,
                     created_at, updated_at, acknowledged_at
              FROM recovery_control.initial_gameplay_release_outbox WHERE FALSE)
            AND NOT EXISTS (
              SELECT outbox_id, attempt_id, attempt_ordinal, readback_payload, readback_digest,
                     dispatched_at, recorded_at
              FROM recovery_control.initial_gameplay_release_attempt_closure WHERE FALSE)
            AND EXISTS (
              SELECT 1 FROM pg_catalog.pg_attribute
              WHERE attrelid = 'recovery_control.initial_gameplay_release_attempt_rejection'::regclass
                AND attname = 'preparation_refresh_after' AND NOT attisdropped AND attnotnull
                AND NOT atthasdef AND atttypid = 'pg_catalog.timestamptz'::regtype AND atttypmod = -1)
            AND (SELECT count(*) = 2
              FROM pg_catalog.pg_attribute
              WHERE attrelid IN (
                'recovery_control.initial_gameplay_release_attempt_rejection'::regclass,
                'recovery_control.initial_gameplay_release_attempt_closure'::regclass)
                AND attname = 'attempt_ordinal' AND NOT attisdropped AND attnotnull
                AND atttypid = 'pg_catalog.int4'::regtype AND atttypmod = -1)
            AND NOT EXISTS (
              SELECT outbox_id, attempt_id, attempt_ordinal, preparation_refresh_after
              FROM recovery_control.initial_gameplay_release_attempt_rejection WHERE FALSE)
            AND NOT EXISTS (
              SELECT outbox_id, attempt_id, attempt_ordinal, dispatched_at, recorded_at
              FROM recovery_control.initial_gameplay_release_attempt_local_no_send WHERE FALSE)
            AND NOT EXISTS (
              SELECT outbox_id, identity_digest
              FROM recovery_control.initial_gameplay_release_preparation_receipt WHERE FALSE)
          """;

  private final DataSource dataSource;
  private final boolean startupMigrationEnabled;
  private final long probeTimeoutNanos;
  private final LongSupplier monotonicNanos;
  private final ProbeWait probeWait;
  private final AtomicReference<CompletableFuture<Boolean>> inFlightProbe = new AtomicReference<>();
  private final ThreadPoolExecutor probes =
      new ThreadPoolExecutor(
          0,
          1,
          PROBE_TIMEOUT_SECONDS,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(1),
          task -> {
            Thread worker = new Thread(task, "recovery-journal-readiness");
            worker.setDaemon(true);
            return worker;
          });

  @Autowired
  RecoveryJournalHealthIndicator(
      DataSource dataSource,
      @Value("${spring.flyway.enabled:true}") boolean startupMigrationEnabled) {
    this(dataSource, PROBE_TIMEOUT_NANOS, startupMigrationEnabled, System::nanoTime);
  }

  RecoveryJournalHealthIndicator(DataSource dataSource) {
    this(dataSource, PROBE_TIMEOUT_NANOS);
  }

  RecoveryJournalHealthIndicator(DataSource dataSource, long probeTimeoutNanos) {
    this(dataSource, probeTimeoutNanos, System::nanoTime);
  }

  RecoveryJournalHealthIndicator(
      DataSource dataSource, long probeTimeoutNanos, LongSupplier monotonicNanos) {
    this(dataSource, probeTimeoutNanos, true, monotonicNanos);
  }

  RecoveryJournalHealthIndicator(
      DataSource dataSource,
      long probeTimeoutNanos,
      LongSupplier monotonicNanos,
      ProbeWait probeWait) {
    this(dataSource, probeTimeoutNanos, true, monotonicNanos, probeWait);
  }

  private RecoveryJournalHealthIndicator(
      DataSource dataSource,
      long probeTimeoutNanos,
      boolean startupMigrationEnabled,
      LongSupplier monotonicNanos) {
    this(
        dataSource,
        probeTimeoutNanos,
        startupMigrationEnabled,
        monotonicNanos,
        (probe, remainingNanos) -> probe.get(remainingNanos, TimeUnit.NANOSECONDS));
  }

  private RecoveryJournalHealthIndicator(
      DataSource dataSource,
      long probeTimeoutNanos,
      boolean startupMigrationEnabled,
      LongSupplier monotonicNanos,
      ProbeWait probeWait) {
    this.dataSource = dataSource;
    this.startupMigrationEnabled = startupMigrationEnabled;
    if (probeTimeoutNanos <= 0) {
      throw new IllegalArgumentException("Probe timeout must be positive");
    }
    this.probeTimeoutNanos = probeTimeoutNanos;
    this.monotonicNanos = monotonicNanos;
    this.probeWait = probeWait;
  }

  @FunctionalInterface
  interface ProbeWait {
    boolean await(CompletableFuture<Boolean> probe, long remainingNanos)
        throws InterruptedException, ExecutionException, TimeoutException;
  }

  @Override
  public Health health() {
    if (!startupMigrationEnabled || !JooqInitialGameplayReleaseJournal.driverLoggingIsRedacted()) {
      return Health.down().build();
    }
    long requestDeadline = monotonicNanos.getAsLong() + probeTimeoutNanos;
    CompletableFuture<Boolean> probe = currentProbe();
    try {
      long remaining = requestDeadline - monotonicNanos.getAsLong();
      return remaining > 0
              && probeWait.await(probe, remaining)
              && JooqInitialGameplayReleaseJournal.driverLoggingIsRedacted()
              && requestDeadline - monotonicNanos.getAsLong() > 0
          ? Health.up().build()
          : Health.down().build();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Health.down().build();
    } catch (ExecutionException | TimeoutException unavailable) {
      return Health.down().build();
    }
  }

  private CompletableFuture<Boolean> currentProbe() {
    while (true) {
      CompletableFuture<Boolean> current = inFlightProbe.get();
      if (current != null) {
        return current;
      }
      CompletableFuture<Boolean> candidate = new CompletableFuture<>();
      if (!inFlightProbe.compareAndSet(null, candidate)) {
        continue;
      }
      try {
        probes.execute(() -> runProbe(candidate));
      } catch (RejectedExecutionException unavailable) {
        inFlightProbe.compareAndSet(candidate, null);
        candidate.complete(false);
      }
      return candidate;
    }
  }

  private void runProbe(CompletableFuture<Boolean> probe) {
    boolean ready = false;
    try {
      ready = checkJournal(monotonicNanos.getAsLong() + probeTimeoutNanos);
    } catch (SQLException | RuntimeException unavailable) {
      ready = false;
    } finally {
      // checkJournal returns only after JDBC resources have been closed. Publish only
      // after relinquishing the shared probe slot so a new caller cannot borrow early.
      inFlightProbe.compareAndSet(probe, null);
      probe.complete(ready);
    }
  }

  @PreDestroy
  void stopProbes() {
    probes.shutdownNow();
  }

  private boolean checkJournal(long deadline) throws SQLException {
    // The worker retains custody of the connection even after the caller's deadline expires.
    // No queued probe can accumulate behind an in-flight acquisition or JDBC cleanup.
    if (deadline - monotonicNanos.getAsLong() <= 0) {
      return false;
    }
    boolean ready;
    try (var connection = dataSource.getConnection()) {
      if (!connection.getAutoCommit() || connection.isReadOnly()) {
        return false;
      }
      int originalTimeout = connection.getNetworkTimeout();
      int remainingMillis =
          (int) TimeUnit.NANOSECONDS.toMillis(deadline - monotonicNanos.getAsLong());
      if (remainingMillis <= 0) {
        return false;
      }
      int probeTimeout =
          originalTimeout > 0 ? Math.min(originalTimeout, remainingMillis) : remainingMillis;
      connection.setNetworkTimeout(Runnable::run, probeTimeout);
      boolean originalAutoCommit = connection.getAutoCommit();
      connection.setAutoCommit(false);
      try (var canonicalDeparse = connection.prepareStatement(CANONICAL_DEPARSE)) {
        canonicalDeparse.execute();
        try (var statement = connection.prepareStatement(CHECK)) {
          statement.setQueryTimeout(PROBE_TIMEOUT_SECONDS);
          try (var rows = statement.executeQuery()) {
            ready = rows.next() && rows.getBoolean(1);
          }
        }
        connection.commit();
      } catch (SQLException | RuntimeException unavailable) {
        connection.rollback();
        throw unavailable;
      } finally {
        connection.setAutoCommit(originalAutoCommit);
        connection.setNetworkTimeout(Runnable::run, originalTimeout);
      }
    }
    return ready && deadline - monotonicNanos.getAsLong() > 0;
  }
}
