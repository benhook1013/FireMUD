package net.firedevops.firemud.accountservice.repository;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * Compares many admitted lineages with Account's current authority in one statement, without locks.
 *
 * <p>Each admission kept the generations and event positions that it was granted on. Generations
 * only rise, and every authority change appends an event, so a lineage whose generations and
 * positions are all where they were is still ACTIVE. A tenant can also advance through a series of
 * billing changes that each preserve connected gameplay, including paid checkpoints that leave
 * membership intact. Anything else is left to the exact single-lineage read.
 */
final class AccountOriginalNewLineageCheckRepository {
  /** Issuer, account, tenant and membership. */
  private static final int CHECKPOINTS_PER_LINEAGE = 4;

  private static final String QUERY =
      """
      WITH admitted AS MATERIALIZED (
        SELECT issuance.*,
          convert_from(issuance.authority_tuple_canonical_bytes, 'UTF8')::jsonb AS tuple,
          convert_from(issuance.outbox_checkpoints_canonical_bytes, 'UTF8')::jsonb AS checkpoints,
          (convert_from(issuance.binding_scope_canonical_bytes, 'UTF8')::jsonb ->> 'tenantId')
            AS tenant_id
        FROM account_original_new_bound_gameplay_issuances issuance
        WHERE issuance.lease_id = ANY (?)
      ), advances AS MATERIALIZED (
        -- Read each changed tenant interval once, even when the batch has hundreds of players.
        SELECT DISTINCT tenant_id, tuple -> 'tenantBillingCutoff' -> tenant_id AS cutoff,
          (tuple -> 'tenantAuthorityGeneration' ->> tenant_id)::bigint AS original,
          tenant.generation AS current_generation
        FROM admitted
        JOIN account_authority_generations tenant
          ON tenant.scope_kind = 'TENANT' AND tenant.tenant_uuid = admitted.tenant_id::uuid
        WHERE tenant.generation > (tuple -> 'tenantAuthorityGeneration' ->> tenant_id)::bigint
      ), continuing AS MATERIALIZED (
        -- One immutable authority event and its billing receipt per generation. A later
        -- restoration cannot hide an earlier suspension, cancellation or disabled demo.
        SELECT tenant_id, original, cutoff, current_generation - original AS advances_by,
          history.paid_checkpoints
        FROM advances
        CROSS JOIN LATERAL (
            SELECT count(*) AS verified,
              -- Only paid authority events may be cited by membership checkpoints.
              jsonb_object_agg(event.outbox_sequence::text, jsonb_build_object(
                'eventId', event.event_id,
                'cutoff', jsonb_build_object(
                  'tenantAuthorityGeneration', (event.outbox_sequence + 1)::text,
                  'tenantBillingSequence', billing.tenant_billing_sequence::text,
                  'outboxStreamKey', event.outbox_stream_key,
                  'outboxSequence', event.outbox_sequence::text)))
                FILTER (WHERE entitlement ->> 'schemaVersion' = 'account-hosting-subscription-event/v1')
                AS paid_checkpoints
            FROM account_authority_outbox_events event
            JOIN account_tenant_entitlement_outbox_events billing
              ON billing.tenant_uuid = advances.tenant_id::uuid
              AND billing.tenant_billing_sequence = (cutoff ->> 'tenantBillingSequence')::bigint
                  + (event.outbox_sequence - (original - 1))
              AND billing.request_id::text = event.request_id
            CROSS JOIN LATERAL (
              SELECT convert_from(event.payload, 'UTF8')::jsonb AS authority,
                     convert_from(billing.payload, 'UTF8')::jsonb AS entitlement) evidence
            WHERE event.outbox_stream_key = cutoff ->> 'outboxStreamKey'
              AND event.outbox_sequence BETWEEN original AND current_generation - 1
              AND authority ->> 'tenantAuthorityGeneration' = (event.outbox_sequence + 1)::text
              AND authority #>> '{tenantBillingReceipt,tenantBillingSequence}'
                  = billing.tenant_billing_sequence::text
              AND authority #>> '{tenantBillingReceipt,eventId}' = billing.event_id::text
              AND authority #>> '{tenantBillingReceipt,eventDigest}' = billing.event_digest
              AND CASE entitlement ->> 'schemaVersion'
                WHEN 'account-hosting-subscription-event/v1' THEN
                  entitlement -> 'tenantBillingStateChanged' = 'false'::jsonb
                  AND entitlement #> '{receipt,hardCutoff}' = 'false'::jsonb
                  AND entitlement #>> '{receipt,subscriptionStatus}'
                    IN ('trialing', 'active', 'past_due', 'grace')
                WHEN 'account-tenant-entitlement-event/v1' THEN
                  entitlement -> 'gameplayAvailable' = 'true'::jsonb
                ELSE false
              END
        ) history
        WHERE cutoff ->> 'outboxStreamKey' = 'account:auth-authority:v1:tenant/' || tenant_id
          AND (cutoff ->> 'tenantAuthorityGeneration')::bigint = original
          AND (cutoff ->> 'outboxSequence')::bigint = original - 1
          AND current_generation - original = history.verified
      )
      SELECT admitted.operation_id, admitted.lease_id, admitted.lease_fence,
        admitted.original_lease_evidence_sha256, admitted.token_hash, admitted.token_generation,
        admitted.issuance_fence,
        admitted.status <> 'COMMITTED'
          OR admitted.confirmation_readback_sha256 IS NULL
          OR admitted.caller_workload <> ?
          OR token.state <> 'ACTIVE'
          OR current_fence.issuance_fence > admitted.issuance_fence
          OR issuer.generation > (admitted.tuple ->> 'issuerAuthGeneration')::bigint
          OR account.generation > (admitted.tuple ->> 'accountAuthorityGeneration')::bigint
          OR (continuing.tenant_id IS NULL AND tenant.generation
            > (admitted.tuple -> 'tenantAuthorityGeneration' ->> admitted.tenant_id)::bigint)
          OR membership.generation
            > (admitted.tuple -> 'membershipAuthorityGeneration' ->> admitted.tenant_id)::bigint
          OR waiting_account.account_uuid IS NOT NULL
          AS ended,
        token.state = 'ACTIVE'
          AND current_fence.issuance_fence = admitted.issuance_fence
          AND issuer.generation = (admitted.tuple ->> 'issuerAuthGeneration')::bigint
          AND account.generation = (admitted.tuple ->> 'accountAuthorityGeneration')::bigint
          AND (continuing.tenant_id IS NOT NULL OR tenant.generation
            = (admitted.tuple -> 'tenantAuthorityGeneration' ->> admitted.tenant_id)::bigint)
          AND membership.generation
            = (admitted.tuple -> 'membershipAuthorityGeneration' ->> admitted.tenant_id)::bigint
          AND (
            SELECT count(*) = ? AND bool_and(
              CASE
                WHEN position.head = position.at_admission
                  + CASE WHEN position.stream_key = continuing.cutoff ->> 'outboxStreamKey'
                      THEN continuing.advances_by ELSE 0 END THEN true
                -- A fresh paid acquisition may checkpoint this same membership. Some renewals
                -- have no acquisition, so prove each extra event within the verified tenant span.
                WHEN position.stream_key = 'account:auth-authority:v1:membership/'
                    || admitted.account_uuid || '/' || admitted.tenant_id
                  AND position.head - position.at_admission BETWEEN 1 AND continuing.advances_by
                THEN position.head - position.at_admission = (
                  SELECT count(*)
                  FROM account_authority_outbox_events event
                  JOIN account_authority_outbox_events prior
                    ON prior.outbox_stream_key = event.outbox_stream_key
                    AND prior.outbox_sequence = event.outbox_sequence - 1
                  CROSS JOIN LATERAL (
                    SELECT convert_from(event.payload, 'UTF8')::jsonb AS member,
                      convert_from(prior.payload, 'UTF8')::jsonb AS previous OFFSET 0) evidence
                  CROSS JOIN LATERAL (
                    SELECT continuing.paid_checkpoints -> (member -> 'authorityTuple'
                      -> 'tenantBillingCutoff' -> admitted.tenant_id ->> 'outboxSequence') AS paid) renewal
                  WHERE event.outbox_stream_key = position.stream_key
                    AND event.outbox_sequence > position.at_admission
                    AND event.outbox_sequence <= position.head
                    AND event.request_id = 'paid-membership-checkpoint:' || (paid ->> 'eventId')
                        || ':' || prior.event_id
                    AND (previous -> 'authorityTuple' -> 'tenantAuthorityGeneration'
                        ->> admitted.tenant_id)::bigint
                        < (paid #>> '{cutoff,tenantAuthorityGeneration}')::bigint
                    -- Rebuild the checkpoint from the admitted baseline and that exact paid cutoff.
                    AND member = convert_from(admitted.membership_baseline_canonical_bytes, 'UTF8')::jsonb
                      || jsonb_build_object(
                        'schemaVersion', 'account-auth-authority-event/v1',
                        'eventType', 'MEMBERSHIP_AUTHORITY_CHECKPOINT',
                        'eventId', event.event_id, 'eventDigest', event.event_digest,
                        'requestId', event.request_id, 'outboxStreamKey', event.outbox_stream_key,
                        'outboxSequence', event.outbox_sequence::text,
                        'sourceScope', 'membership/' || admitted.account_uuid || '/' || admitted.tenant_id,
                        'accountId', admitted.account_uuid::text, 'tenantId', admitted.tenant_id,
                        'issuanceFence', admitted.issuance_fence::text,
                        'membershipExists', true, 'gameplayAdmissionAllowed', true,
                        'callerBoundAuthorityInvalidated', false, 'roles', previous -> 'roles',
                        'authorityTuple', admitted.tuple || jsonb_build_object(
                          'tenantAuthorityGeneration', jsonb_build_object(admitted.tenant_id,
                            paid #> '{cutoff,tenantAuthorityGeneration}'),
                          'tenantBillingCutoff', jsonb_build_object(admitted.tenant_id, paid -> 'cutoff'))))
                ELSE false
              END)
            FROM jsonb_array_elements(admitted.checkpoints) admitted_at(checkpoint)
            -- Keep one indexed stream lookup per position, including absent streams at zero.
            CROSS JOIN LATERAL (
              SELECT checkpoint ->> 'outboxStreamKey' AS stream_key,
                (checkpoint ->> 'outboxSequence')::bigint AS at_admission,
                coalesce((
                  SELECT stream.last_sequence FROM account_authority_outbox_streams stream
                  WHERE stream.outbox_stream_key = checkpoint ->> 'outboxStreamKey'), 0) AS head
              OFFSET 0) position)
          AND NOT EXISTS (
            SELECT 1 FROM account_draft_authorization_changed_scopes scope
            JOIN account_draft_authorization_source_changes change
              ON change.change_id = scope.change_id
            WHERE change.status = 'WAITING'
              AND scope.source_key IN (
                'ACCOUNT:' || admitted.account_uuid, 'GLOBAL_ROLES:' || admitted.account_uuid))
          AS unchanged
      FROM admitted
      LEFT JOIN continuing ON continuing.tenant_id = admitted.tenant_id
        AND continuing.original =
          (admitted.tuple -> 'tenantAuthorityGeneration' ->> admitted.tenant_id)::bigint
        AND continuing.cutoff = admitted.tuple -> 'tenantBillingCutoff' -> admitted.tenant_id
      LEFT JOIN account_gameplay_token_identity_fences token
        ON token.operation_id = admitted.operation_id
      LEFT JOIN account_authority_issuance_fences current_fence
        ON current_fence.account_uuid = admitted.account_uuid
      LEFT JOIN account_authority_generations issuer
        ON issuer.scope_kind = 'ISSUER' AND issuer.issuer_id = ?
      LEFT JOIN account_authority_generations account
        ON account.scope_kind = 'ACCOUNT' AND account.account_uuid = admitted.account_uuid
      LEFT JOIN account_authority_generations tenant
        ON tenant.scope_kind = 'TENANT' AND tenant.tenant_uuid = admitted.tenant_id::uuid
      LEFT JOIN account_authority_generations membership
        ON membership.scope_kind = 'MEMBERSHIP'
          AND membership.account_uuid = admitted.account_uuid
          AND membership.tenant_uuid = admitted.tenant_id::uuid
      LEFT JOIN (
        SELECT DISTINCT operation.account_uuid FROM account_security_state_operations operation
        WHERE operation.status = 'WAITING') waiting_account
        ON waiting_account.account_uuid = admitted.account_uuid
      """;

  private final DSLContext dsl;

  AccountOriginalNewLineageCheckRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  Result check(List<OriginalNewLineage> lineages, String callerWorkload) {
    var remaining =
        lineages.stream()
            .collect(
                Collectors.toMap(
                    OriginalNewLineage::originalLeaseId,
                    lineage -> lineage,
                    (a, b) -> {
                      throw new IllegalArgumentException("One lease carries one lineage");
                    }));
    Set<OriginalNewLineage> active = new HashSet<>();
    Set<OriginalNewLineage> ended = new HashSet<>();
    Set<OriginalNewLineage> undecided = new HashSet<>();
    var rows =
        dsl.fetch(
            QUERY,
            remaining.keySet().toArray(UUID[]::new),
            callerWorkload,
            CHECKPOINTS_PER_LINEAGE,
            GameSessionAccountDelegationProfile.ISSUER);
    for (Record row : rows) {
      OriginalNewLineage asked = remaining.remove(row.get("lease_id", UUID.class));
      if (Boolean.TRUE.equals(row.get("ended", Boolean.class)) || !asked.equals(stored(row))) {
        ended.add(asked);
      } else if (Boolean.TRUE.equals(row.get("unchanged", Boolean.class))) {
        active.add(asked);
      } else {
        undecided.add(asked);
      }
    }
    // Account never issued these, so no admission stands on them.
    ended.addAll(remaining.values());
    return new Result(active, ended, undecided);
  }

  private static OriginalNewLineage stored(Record row) {
    return row.get("token_hash", String.class) == null
        ? null
        : new OriginalNewLineage(
            row.get("operation_id", UUID.class),
            row.get("lease_id", UUID.class),
            row.get("lease_fence", Long.class),
            row.get("original_lease_evidence_sha256", String.class),
            row.get("token_hash", String.class),
            row.get("token_generation", Long.class),
            row.get("issuance_fence", Long.class));
  }

  record Result(
      Set<OriginalNewLineage> active,
      Set<OriginalNewLineage> ended,
      Set<OriginalNewLineage> undecided) {}
}
