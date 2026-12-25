package net.firedevops.firemud.accountservice.authordraft;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.Outcome;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.OwnerReadback;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceEvidence;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceKind;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Unwired durable ordering component. Every method requires a writable caller READ_COMMITTED
 * Account transaction. Callers lock/revalidate actual authority sources first, then this component
 * locks sorted source participation rows and sorted operations. Never hold these locks across RPC.
 * Reservation and returned source evidence alone grant no owner commit permission.
 *
 * <p>Future authenticated capture/source-change and owner-readback producers are mandatory. This
 * class does not authenticate supplied evidence or manufacture missing role/terms source state.
 */
public final class DraftAuthorizationFenceRepository {
  private static final String FENCES = "account_draft_authorization_fences";
  private static final String SOURCES = "account_draft_authorization_sources";
  private static final String READBACKS = "account_draft_authorization_owner_readbacks";
  private static final String CHANGES = "account_draft_authorization_source_changes";
  private static final String CHANGED = "account_draft_authorization_changed_scopes";
  private final DSLContext dsl;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "Injected DSLContext is an internal owner-transaction persistence collaborator.")
  public DraftAuthorizationFenceRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  public enum Ordering {
    RESERVED,
    COMMIT_ORDER,
    REVOKE_ORDER
  }

  public enum Settlement {
    PENDING,
    COMMITTED,
    FAILED_NONPUBLICATION
  }

  /** Terminal reason for an Account source change that made no source mutation. */
  public enum SourceChangeAbortReason {
    EXPIRED,
    DEFINITIVE_ABORT
  }

  /** A distinct source mutation cannot capture the same authority source while one is waiting. */
  public static final class PendingSourceChangeException extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    private final UUID sourceChangeId;

    public PendingSourceChangeException(UUID sourceChangeId) {
      super("Another authority source change is already pending for this source");
      this.sourceChangeId = Objects.requireNonNull(sourceChangeId);
    }

    public UUID sourceChangeId() {
      return sourceChangeId;
    }
  }

  public record FenceSnapshot(
      Ordering ordering, byte[] binding, OffsetDateTime reservedAt, OffsetDateTime orderedAt) {
    public FenceSnapshot {
      binding = binding.clone();
    }

    @Override
    public byte[] binding() {
      return binding.clone();
    }
  }

  public record OwnerResultSnapshot(Outcome outcome, byte[] readback, OffsetDateTime recordedAt) {
    public OwnerResultSnapshot {
      readback = readback.clone();
    }

    @Override
    public byte[] readback() {
      return readback.clone();
    }
  }

  public record SourceChangeSnapshot(
      UUID changeId,
      byte[] binding,
      String status,
      OffsetDateTime requestedAt,
      OffsetDateTime committedAt,
      OffsetDateTime abortedAt,
      SourceChangeAbortReason abortReason) {
    public SourceChangeSnapshot {
      binding = binding.clone();
    }

    @Override
    public byte[] binding() {
      return binding.clone();
    }
  }

  /** Full exact mutation intent and independently captured affected source vector. */
  public record SourceChange(UUID changeId, List<SourceEvidence> sources, byte[] mutation) {
    public SourceChange {
      DraftAuthorizationFenceBinding.requireUuid(changeId);
      sources =
          List.copyOf(Objects.requireNonNull(sources)).stream()
              .sorted(Comparator.comparing(SourceEvidence::key))
              .toList();
      if (sources.isEmpty()
          || sources.stream().map(SourceEvidence::key).distinct().count() != sources.size()) {
        throw new IllegalArgumentException("Distinct affected sources required");
      }
      mutation = DraftAuthorizationFenceBinding.bytes(mutation);
    }

    @Override
    public List<SourceEvidence> sources() {
      return List.copyOf(sources);
    }

    @Override
    public byte[] mutation() {
      return mutation.clone();
    }

    public byte[] canonicalBytes() {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      DraftAuthorizationFenceBinding.frame(out, "account-draft-source-change/v1");
      DraftAuthorizationFenceBinding.frame(out, changeId.toString());
      DraftAuthorizationFenceBinding.frame(out, Integer.toString(sources.size()));
      for (SourceEvidence source : sources) {
        DraftAuthorizationFenceBinding.frame(out, source.canonicalBytes());
      }
      DraftAuthorizationFenceBinding.frame(out, mutation);
      return out.toByteArray();
    }

    /**
     * Exact recovery of the original vector; callers must never replace it with a fresh capture.
     */
    public static SourceChange fromStored(byte[] stored) {
      var reader = new DraftAuthorizationFenceBinding.FrameReader(stored);
      reader.expect("account-draft-source-change/v1");
      String id = reader.text();
      DraftAuthorizationFenceBinding.canonicalUuid(id);
      String count = reader.text();
      DraftAuthorizationFenceBinding.decimal(count, false);
      final int size;
      try {
        size = Integer.parseInt(count);
      } catch (NumberFormatException invalid) {
        throw new IllegalArgumentException("Stored source count is out of range", invalid);
      }
      if (size > reader.remaining() / Integer.BYTES) {
        throw new IllegalArgumentException("Incomplete stored source vector");
      }
      java.util.ArrayList<SourceEvidence> sources = new java.util.ArrayList<>();
      for (int i = 0; i < size; i++) {
        sources.add(SourceEvidence.fromStored(reader.bytes()));
      }
      SourceChange change = new SourceChange(UUID.fromString(id), sources, reader.bytes());
      reader.requireEnd();
      if (!Arrays.equals(stored, change.canonicalBytes())) {
        throw new IllegalArgumentException("Noncanonical stored source change");
      }
      return change;
    }
  }

  /**
   * Already-existing source capture only. Future producer must establish completeness/currentness.
   */
  public FenceSnapshot reserve(DraftAuthorizationFenceBinding binding) {
    requireTransaction();
    lockSources(binding.sources());
    Record existing = readOperation(binding.operationId());
    if (existing != null) {
      return snapshot(requireExact(existing, binding));
    }
    if (hasWaitingChange(binding.sources())) {
      throw new IllegalStateException("Applicable authority source change is waiting");
    }
    requireNoAuthorizedDisclosure(binding.sources());
    dsl.execute(
        "INSERT INTO "
            + FENCES
            + " (operation_id, request_id, commit_id, fence_id, binding, ordering) VALUES (?, ?, ?,"
            + " ?, ?, 'RESERVED')",
        binding.operationId(),
        binding.requestId(),
        binding.commitId(),
        binding.fenceId(),
        binding.canonicalBytes());
    for (SourceEvidence source : binding.sources()) {
      dsl.execute(
          "INSERT INTO "
              + SOURCES
              + " (operation_id, source_key, source_evidence) VALUES (?, ?, ?)",
          binding.operationId(),
          source.key(),
          source.canonicalBytes());
    }
    return snapshot(requireExact(readOperation(binding.operationId()), binding));
  }

  /**
   * Admits one reviewed operation for a Version. The caller already holds the source locks that
   * every operation of this tenant's creator shares, so two of them cannot both pass. Another
   * operation frees the Version only by its settled failure, because an unsettled one may still
   * commit.
   */
  public void requireOnlyOperationForVersion(DraftAuthorizationFenceBinding binding) {
    requireTransaction();
    for (UUID operationId : affectedOperations(binding.sources())) {
      if (operationId.equals(binding.operationId())) continue;
      Record row = Objects.requireNonNull(inspectOperation(operationId));
      DraftAuthorizationFenceBinding other = originalBinding(row);
      if (other.tenantId().equals(binding.tenantId())
          && other.versionId().equals(binding.versionId())
          && settlement(other, Ordering.valueOf(row.get("ordering", String.class)))
              != Settlement.FAILED_NONPUBLICATION) {
        throw new IllegalStateException("Another reviewed operation already holds this Version");
      }
    }
  }

  /**
   * Irrevocable exact operation order; revalidate actual source state under its locks before
   * calling.
   */
  public FenceSnapshot claimCommitOrder(DraftAuthorizationFenceBinding binding) {
    requireTransaction();
    lockSources(binding.sources());
    Record row = requireExact(readOperation(binding.operationId()), binding);
    Ordering ordering = Ordering.valueOf(row.get("ordering", String.class));
    if (ordering == Ordering.COMMIT_ORDER) {
      return snapshot(row);
    }
    if (ordering == Ordering.REVOKE_ORDER || hasWaitingChange(binding.sources())) {
      throw new IllegalStateException("Revocation precedes this owner commit");
    }
    requireNoAuthorizedDisclosure(binding.sources());
    dsl.execute(
        "UPDATE "
            + FENCES
            + " SET ordering = 'COMMIT_ORDER', ordered_at = CURRENT_TIMESTAMP"
            + " WHERE operation_id = ? AND ordering = 'RESERVED'",
        binding.operationId());
    return snapshot(requireExact(readOperation(binding.operationId()), binding));
  }

  /**
   * Serializes an exact disclosure preparation against existing Draft captures and owner
   * settlement. The caller must persist its immutable handoff in this same transaction. This is
   * deliberately a non-revoking check: it never changes RESERVED, COMMIT_ORDER, or REVOKE_ORDER,
   * and it does not install a blanket block on ordinary authoring.
   *
   * <p>The lock order is the canonical sorted source-key vector followed by affected operation
   * UUIDs in canonical order, matching capture, commit-order, source-change, and owner-readback
   * paths. No lock obtained here may be held across an RPC.
   */
  public void requireDisclosurePreparation(List<SourceEvidence> exactSources) {
    lockDisclosureSources(exactSources);
    List<SourceEvidence> sources = List.copyOf(exactSources);
    if (hasWaitingChange(sources)) {
      throw new IllegalStateException("Applicable Account source change is unresolved");
    }
    requireNoPendingPublication(sources);
    requireNoPendingGameLogicIntake(sources);
    requireNoPendingSelectedOwnerIntakeSourceRead(sources);
    requireNoPendingWorldParticipation(sources);
    requireNoPendingTenantCreationSourceOrder(sources);
    if (hasPendingDevOperator(sources)) {
      throw new IllegalStateException("Original developer operator operation remains pending");
    }
    for (UUID operationId : affectedOperations(sources)) {
      Record row = readOperation(operationId);
      if (row == null) {
        throw new IllegalStateException("Affected original Draft operation disappeared");
      }
      DraftAuthorizationFenceBinding original = originalBinding(row);
      Ordering ordering = Ordering.valueOf(row.get("ordering", String.class));
      if (ordering == Ordering.RESERVED || settlement(original, ordering) == Settlement.PENDING) {
        throw new IllegalStateException(
            "Disclosure deadline cannot pass an unsettled original Draft operation");
      }
    }
  }

  /** Locks the complete sorted vector before any disclosure journal or operation row lock. */
  public void lockDisclosureSources(List<SourceEvidence> exactSources) {
    requireTransaction();
    List<SourceEvidence> sources =
        List.copyOf(Objects.requireNonNull(exactSources, "exact disclosure sources")).stream()
            .sorted(Comparator.comparing(SourceEvidence::key))
            .toList();
    if (sources.isEmpty()
        || sources.stream().map(SourceEvidence::key).distinct().count() != sources.size()) {
      throw new IllegalArgumentException("Distinct exact disclosure source evidence required");
    }
    for (SourceEvidence source : sources) {
      if (source.key().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 2048) {
        throw new IllegalArgumentException(
            "Disclosure source key exceeds the Account source-lock bound");
      }
    }
    lockSources(sources);
  }

  /** Narrow dispatch exclusion, including ambiguity recovery, without rerunning preparation. */
  public void requireWorldParticipationDisclosureAdmission(List<SourceEvidence> exactSources) {
    List<SourceEvidence> sources =
        List.copyOf(Objects.requireNonNull(exactSources, "exact disclosure sources")).stream()
            .sorted(Comparator.comparing(SourceEvidence::key))
            .toList();
    lockDisclosureSources(sources);
    requireNoPendingWorldParticipation(sources);
    requireNoPendingTenantCreationSourceOrder(sources);
    if (hasPendingDevOperator(sources)) {
      throw new IllegalStateException("Original developer operator operation remains pending");
    }
  }

  private void requireNoAuthorizedDisclosure(List<SourceEvidence> sources) {
    for (SourceEvidence source : sources) {
      if (source.kind() == SourceKind.HOSTED_TERMS
          && !dsl.fetch(
                  "SELECT 1 FROM account_hosted_terms_disclosure_handoffs h JOIN"
                      + " account_hosted_terms_disclosure_sources s ON s.handoff_id = h.handoff_id"
                      + " WHERE h.source_key = ? AND s.source_key = h.source_key AND"
                      + " s.source_evidence = ? AND h.status IN ('DISPATCH_AUTHORIZED',"
                      + " 'AMBIGUOUS', 'DISCLOSED')",
                  source.key(),
                  source.canonicalBytes())
              .isEmpty()) {
        throw new IllegalStateException("Exact hosted terms source has authorized disclosure");
      }
    }
  }

  /** Distinct publication admission after authenticated source capture and sorted source locks. */
  public void requirePublicationAdmission(List<SourceEvidence> sources) {
    requireTransaction();
    lockProducerSourcesNowait(sources);
    if (hasWaitingChange(sources)) {
      throw new IllegalStateException("Applicable authority source change is waiting");
    }
    requireNoAuthorizedDisclosure(sources);
  }

  /** Distinct rule-intake acquisition uses the same current source/disclosure ordering. */
  public void requireGameLogicIntakeAdmission(
      List<SourceEvidence> sources, DraftCommitBinding selected) {
    requirePublicationAdmission(sources);
    Record originalRow =
        dsl.fetchOne(
            "SELECT * FROM " + FENCES + " WHERE request_id = ? AND commit_id = ? FOR UPDATE",
            selected.requestId(),
            selected.commitId());
    if (originalRow == null) {
      throw new IllegalStateException("Selected author operation is unavailable");
    }
    DraftAuthorizationFenceBinding original = originalBinding(originalRow);
    if (!Arrays.equals(original.gameDesignBinding(), selected.canonicalBytes())
        || settlement(original, Ordering.valueOf(originalRow.get("ordering", String.class)))
            != Settlement.COMMITTED) {
      throw new IllegalStateException(
          "Exact selected author operation has not committed and settled");
    }
  }

  /** Distinct recipient-bound intake requires the exact settled original author selection. */
  public void requireSelectedOwnerIntakeAdmission(
      List<SourceEvidence> sources, DraftCommitBinding selected) {
    requirePublicationAdmission(sources);
    Objects.requireNonNull(selected, "selected Draft binding is required");
    Record originalRow =
        dsl.fetchOne(
            "SELECT * FROM " + FENCES + " WHERE request_id = ? AND commit_id = ? FOR UPDATE",
            selected.requestId(),
            selected.commitId());
    if (originalRow == null)
      throw new IllegalStateException("Selected author operation is unavailable");
    DraftAuthorizationFenceBinding original = originalBinding(originalRow);
    if (!Arrays.equals(original.gameDesignBinding(), selected.canonicalBytes())
        || !Ordering.COMMIT_ORDER.name().equals(originalRow.get("ordering", String.class))
        || settlement(original, Ordering.COMMIT_ORDER) != Settlement.COMMITTED) {
      throw new IllegalStateException(
          "Exact selected original author operation must be committed and settled");
    }
  }

  private void requireNoPendingSelectedOwnerIntakeSourceRead(List<SourceEvidence> sources) {
    if (hasPendingSelectedOwnerIntakeSourceRead(sources)) {
      throw new IllegalStateException("Selected owner intake source read remains pending");
    }
  }

  private boolean hasPendingSelectedOwnerIntakeSourceRead(List<SourceEvidence> sources) {
    for (SourceEvidence source : sources) {
      if (!dsl.fetch(
              "SELECT source.operation_id FROM account_selected_owner_intake_source_read_sources"
                  + " source WHERE source.source_key = ? AND"
                  + " account_selected_owner_intake_source_read_is_pending(source.operation_id)",
              source.key())
          .isEmpty()) {
        return true;
      }
    }
    return false;
  }

  private void requireNoPendingTenantCreationSourceOrder(List<SourceEvidence> sources) {
    if (hasPendingTenantCreationSourceOrder(sources)) {
      throw new IllegalStateException("Tenant-creation source order remains pending");
    }
  }

  private boolean hasPendingTenantCreationSourceOrder(List<SourceEvidence> sources) {
    for (SourceEvidence source : sources) {
      if (!dsl.fetch(
              "SELECT source_row.creation_operation_id FROM"
                  + " account_tenant_creation_source_order_sources source_row WHERE"
                  + " source_row.source_key = ? AND NOT "
                  + "account_tenant_creation_source_order_is_settled(source_row.creation_operation_id)",
              source.key())
          .isEmpty()) {
        return true;
      }
    }
    return false;
  }

  private boolean hasPendingGameLogicIntake(List<SourceEvidence> sources) {
    for (SourceEvidence source : sources) {
      if (!dsl.fetch(
              "SELECT operation_id FROM account_game_logic_intake_sources WHERE source_key = ? AND"
                  + " NOT account_game_logic_intake_is_settled(operation_id) UNION ALL SELECT"
                  + " operation_id FROM account_game_logic_intake_source_read_sources s WHERE"
                  + " source_key = ? AND"
                  + " account_game_logic_intake_source_read_is_pending(s.operation_id)",
              source.key(),
              source.key())
          .isEmpty()) return true;
    }
    return false;
  }

  private void requireNoPendingGameLogicIntake(List<SourceEvidence> sources) {
    if (hasPendingGameLogicIntake(sources)) {
      throw new IllegalStateException("Distinct Game Logic intake remains pending");
    }
  }

  private boolean hasPendingWorldParticipation(List<SourceEvidence> sources) {
    for (SourceEvidence source : sources) {
      if (!dsl.fetch(
              "SELECT 1 FROM account_start_session_world_participation_sources s JOIN"
                  + " account_start_session_world_participations p ON p.participation_id ="
                  + " s.participation_id WHERE s.source_key = ? AND NOT"
                  + " account_start_session_world_participation_is_settled(p.participation_id)",
              source.key())
          .isEmpty()) {
        return true;
      }
    }
    return false;
  }

  private void requireNoPendingWorldParticipation(List<SourceEvidence> sources) {
    if (hasPendingWorldParticipation(sources)) {
      throw new IllegalStateException("Original StartSession World participation remains pending");
    }
  }

  // V1051 fences source mutations while a CHARACTER_CREATE protection remains unsettled.
  // Disclosure preparation and admission use their separate guards.
  private boolean hasPendingCharacterCreateProtection(List<SourceEvidence> sources) {
    for (SourceEvidence source : sources) {
      if (!dsl.fetch(
              "SELECT 1 FROM account_character_create_protections protection JOIN"
                  + " account_character_create_intents intent USING (operation_id) WHERE"
                  + " account_character_create_source_keys(intent.account_uuid, intent.tenant_uuid)"
                  + " && ARRAY[CAST(? AS TEXT)] AND NOT EXISTS (SELECT 1 FROM"
                  + " account_character_create_settlements settlement WHERE"
                  + " settlement.protection_id = protection.protection_id) LIMIT 1",
              source.key())
          .isEmpty()) {
        return true;
      }
    }
    return false;
  }

  private boolean hasPendingPublication(List<SourceEvidence> sources) {
    for (SourceEvidence source : sources) {
      if (!dsl.fetch(
              "SELECT operation_id FROM account_selected_publication_sources WHERE source_key = ?"
                  + " AND NOT account_selected_publication_is_settled(operation_id)",
              source.key())
          .isEmpty()) {
        return true;
      }
    }
    return false;
  }

  private void requireNoPendingPublication(List<SourceEvidence> sources) {
    if (hasPendingPublication(sources)) {
      throw new IllegalStateException("Distinct selected-publication operation remains pending");
    }
  }

  /**
   * Commit this WAITING result even when false: rolling back would lose revocation intent. True
   * means settled or an exact SOURCE_COMMITTED replay; call sourceMutationPermitted before writing.
   * A distinct request overlapping an already pending source change is not admitted: it must not
   * retain a second old-state capture that becomes stale when the first source change commits.
   */
  public boolean requestSourceChange(SourceChange change) {
    requireTransaction();
    lockChangedAccounts(change.sources());
    lockSources(change.sources());
    Record prior = readChange(change.changeId());
    if (prior != null) {
      requireChange(prior, change);
      String priorStatus = prior.get("status", String.class);
      if ("SOURCE_COMMITTED".equals(priorStatus)) {
        return true;
      }
      if ("SOURCE_ABORTED".equals(priorStatus)) {
        throw new IllegalStateException("Aborted source change cannot be requested again");
      }
      if (!"WAITING".equals(priorStatus)) {
        throw new IllegalStateException("Source change has an unsupported terminal state");
      }
    } else {
      if (hasWaitingChange(change.sources())) {
        throw new PendingSourceChangeException(change.changeId());
      }
      dsl.execute(
          "INSERT INTO " + CHANGES + " (change_id, binding, status) VALUES (?, ?, 'WAITING')",
          change.changeId(),
          change.canonicalBytes());
      for (SourceEvidence source : change.sources()) {
        dsl.execute(
            "INSERT INTO " + CHANGED + " (change_id, source_key) VALUES (?, ?)",
            change.changeId(),
            source.key());
      }
    }
    for (UUID operation : affectedOperations(change.sources())) {
      Record row = readOperation(operation);
      if ("RESERVED".equals(row.get("ordering", String.class))) {
        dsl.execute(
            "UPDATE "
                + FENCES
                + " SET ordering = 'REVOKE_ORDER', ordered_at = CURRENT_TIMESTAMP"
                + " WHERE operation_id = ? AND ordering = 'RESERVED'",
            operation);
      }
    }
    return allAffectedSettled(change.sources());
  }

  /** Verify before the first source mutation and retain the transaction through source commit. */
  public boolean sourceMutationPermitted(SourceChange change) {
    requireTransaction();
    lockSources(change.sources());
    Record row = readChange(change.changeId());
    requireChange(row, change);
    return "WAITING".equals(row.get("status", String.class))
        && allAffectedSettled(change.sources());
  }

  /** A no-mutation cancellation is safe only after every affected operation has settled. */
  public boolean sourceAbortPermitted(SourceChange change) {
    requireTransaction();
    lockSources(change.sources());
    Record row = readChange(change.changeId());
    requireChange(row, change);
    return "WAITING".equals(row.get("status", String.class))
        && allAffectedSettled(change.sources());
  }

  /**
   * Same transaction as actual source mutation/event/readback. No RPC or fake source write here.
   */
  public void markSourceCommitted(SourceChange change) {
    requireTransaction();
    lockSources(change.sources());
    Record row = readChange(change.changeId());
    requireChange(row, change);
    String status = row.get("status", String.class);
    if ("SOURCE_COMMITTED".equals(status)) {
      return;
    }
    if ("SOURCE_ABORTED".equals(status)) {
      throw new IllegalStateException("Aborted source change cannot be committed");
    }
    if (!"WAITING".equals(status)) {
      throw new IllegalStateException("Source change is not waiting");
    }
    if (!allAffectedSettled(change.sources())) {
      throw new IllegalStateException("Owner outcomes unresolved");
    }
    int updated =
        dsl.execute(
            "UPDATE "
                + CHANGES
                + " SET status = 'SOURCE_COMMITTED', committed_at = CURRENT_TIMESTAMP"
                + " WHERE change_id = ? AND status = 'WAITING'",
            change.changeId());
    if (updated != 1) {
      throw new IllegalStateException("Draft source change did not commit exactly once");
    }
  }

  /**
   * Records a terminal no-mutation result after every affected operation settles under its own
   * ordering and exact owner readbacks. Owners must agree within each operation; distinct
   * operations may have different terminal outcomes.
   */
  public void markSourceAborted(SourceChange change, SourceChangeAbortReason reason) {
    requireTransaction();
    Objects.requireNonNull(reason, "source-change abort reason");
    lockSources(change.sources());
    Record row = readChange(change.changeId());
    requireChange(row, change);
    String status = row.get("status", String.class);
    if ("SOURCE_ABORTED".equals(status)) {
      if (!reason.name().equals(row.get("abort_reason", String.class))) {
        throw new IllegalArgumentException("Source change abort reason differs from readback");
      }
      return;
    }
    if ("SOURCE_COMMITTED".equals(status)) {
      throw new IllegalStateException("Committed source change cannot be aborted");
    }
    if (!"WAITING".equals(status)) {
      throw new IllegalStateException("Source change is not waiting");
    }
    if (!allAffectedSettled(change.sources())) {
      throw new IllegalStateException("Owner outcomes unresolved");
    }
    int updated =
        dsl.execute(
            "UPDATE "
                + CHANGES
                + " SET status = 'SOURCE_ABORTED', aborted_at = CURRENT_TIMESTAMP, abort_reason = ?"
                + " WHERE change_id = ? AND status = 'WAITING'",
            reason.name(),
            change.changeId());
    if (updated != 1) {
      throw new IllegalStateException("Draft source change did not abort exactly once");
    }
  }

  /** Exact durable owner readback, supplied only by the future authenticated owner verifier. */
  public void recordOwnerReadback(DraftAuthorizationFenceBinding binding, OwnerReadback readback) {
    requireTransaction();
    readback.requireBinding(binding);
    if (!binding.requiredOwners().contains(readback.owner())) {
      throw new IllegalArgumentException("Owner is not required by the original Draft operation");
    }
    lockSources(binding.sources());
    Record row = requireExact(readOperation(binding.operationId()), binding);
    if ("RESERVED".equals(row.get("ordering", String.class))) {
      throw new IllegalStateException("Reservation alone cannot produce terminal owner evidence");
    }
    Record prior =
        dsl.fetchOne(
            "SELECT readback FROM " + READBACKS + " WHERE operation_id = ? AND owner = ?",
            binding.operationId(),
            readback.owner().name());
    if (prior != null) {
      if (!Arrays.equals(prior.get("readback", byte[].class), readback.canonicalBytes())) {
        throw new IllegalArgumentException("Changed owner terminal evidence");
      }
      return;
    }
    dsl.execute(
        "INSERT INTO "
            + READBACKS
            + " (operation_id, owner, outcome, readback) VALUES (?, ?, ?, ?)",
        binding.operationId(),
        readback.owner().name(),
        readback.outcome().name(),
        readback.canonicalBytes());
  }

  public FenceSnapshot read(DraftAuthorizationFenceBinding binding) {
    requireTransaction();
    return snapshot(requireExact(inspectOperation(binding.operationId()), binding));
  }

  /** Derived exact settlement only; original ordering and owner readbacks remain immutable. */
  public Settlement readSettlement(DraftAuthorizationFenceBinding binding) {
    requireTransaction();
    Record row = requireExact(inspectOperation(binding.operationId()), binding);
    return settlement(originalBinding(row), Ordering.valueOf(row.get("ordering", String.class)));
  }

  /** Original immutable capture only. An absent operation is UNKNOWN, never abort proof. */
  public Optional<DraftAuthorizationFenceBinding> readOriginalBinding(UUID operationId) {
    requireTransaction();
    DraftAuthorizationFenceBinding.requireUuid(operationId);
    Record row = inspectOperation(operationId);
    return row == null ? Optional.empty() : Optional.of(originalBinding(row));
  }

  /** Stable keyset position, independent of mutable ordering or participant outcomes. */
  public record RecoveryCursor(OffsetDateTime reservedAt, UUID operationId) {
    public RecoveryCursor {
      Objects.requireNonNull(reservedAt);
      DraftAuthorizationFenceBinding.requireUuid(operationId);
    }
  }

  public record UnresolvedOperation(
      DraftAuthorizationFenceBinding binding, Ordering ordering, RecoveryCursor cursor) {}

  /**
   * Bounded non-locking discovery of original unsettled operations. Resume after the last returned
   * cursor; an empty page ends this pass. Later passes start again to revisit still-pending
   * operations. Discovery grants no owner permission and never captures new sources or infers
   * expiry. Participant outcomes can advance concurrently: consumers re-read settlement before
   * acting.
   */
  public List<UnresolvedOperation> readUnresolvedOperations(RecoveryCursor after, int limit) {
    requireTransaction();
    if (limit < 1 || limit > 100) {
      throw new IllegalArgumentException("Recovery page limit must be between 1 and 100");
    }
    String pending = " NOT account_draft_authorization_is_settled(f.operation_id)";
    String sql = "SELECT f.* FROM " + FENCES + " f WHERE" + pending;
    Object[] parameters;
    if (after == null) {
      parameters = new Object[] {limit};
    } else {
      sql += " AND (f.reserved_at, f.operation_id) > (?::timestamptz, ?::uuid)";
      parameters = new Object[] {after.reservedAt(), after.operationId(), limit};
    }
    sql += " ORDER BY f.reserved_at, f.operation_id LIMIT ?";
    return dsl.fetch(sql, parameters).stream()
        .map(row ->
            new UnresolvedOperation(
                originalBinding(row),
                Ordering.valueOf(row.get("ordering", String.class)),
                new RecoveryCursor(
                    row.get("reserved_at", OffsetDateTime.class),
                    row.get("operation_id", UUID.class))))
        .toList();
  }

  private DraftAuthorizationFenceBinding originalBinding(Record row) {
    DraftAuthorizationFenceBinding binding =
        DraftAuthorizationFenceBinding.fromStored(row.get("binding", byte[].class));
    requireExact(row, binding);
    return binding;
  }

  /** Absence means UNKNOWN, never no-commit proof. */
  public Optional<OwnerResultSnapshot> readOwnerResult(
      DraftAuthorizationFenceBinding binding, Owner owner) {
    requireTransaction();
    requireExact(inspectOperation(binding.operationId()), binding);
    Record row =
        dsl.fetchOne(
            "SELECT owner, outcome, readback, recorded_at FROM "
                + READBACKS
                + " WHERE operation_id = ? AND owner = ?",
            binding.operationId(),
            owner.name());
    if (row != null) {
      OwnerReadback readback = OwnerReadback.fromStored(row.get("readback", byte[].class));
      readback.requireBinding(binding);
      if (!binding.requiredOwners().contains(owner)
          || readback.owner() != owner
          || !readback.outcome().name().equals(row.get("outcome", String.class))
          || !owner.name().equals(row.get("owner", String.class))) {
        throw new IllegalStateException("Owner readback differs from persisted columns");
      }
    }
    return row == null
        ? Optional.empty()
        : Optional.of(
            new OwnerResultSnapshot(
                Outcome.valueOf(row.get("outcome", String.class)),
                row.get("readback", byte[].class),
                row.get("recorded_at", OffsetDateTime.class)));
  }

  /** Durable recovery discovery only; no auto-running worker or authority decision. */
  public List<SourceChangeSnapshot> waitingSourceChanges() {
    requireTransaction();
    return dsl
        .fetch("SELECT * FROM " + CHANGES + " WHERE status = 'WAITING' ORDER BY change_id")
        .stream()
        .map(row ->
            new SourceChangeSnapshot(
                row.get("change_id", UUID.class),
                row.get("binding", byte[].class),
                row.get("status", String.class),
                row.get("requested_at", OffsetDateTime.class),
                row.get("committed_at", OffsetDateTime.class),
                row.get("aborted_at", OffsetDateTime.class),
                abortReason(row.get("abort_reason", String.class))))
        .toList();
  }

  public SourceChangeSnapshot readSourceChange(SourceChange change) {
    requireTransaction();
    Record row = readChange(change.changeId());
    requireChange(row, change);
    return sourceChangeSnapshot(row);
  }

  /**
   * Non-locking exact inspection for callers that must preserve Account/envelope/V57 lock order.
   */
  public SourceChangeSnapshot inspectSourceChange(SourceChange change) {
    requireTransaction();
    Record row =
        dsl.fetchOne("SELECT * FROM " + CHANGES + " WHERE change_id = ?", change.changeId());
    if (row == null) {
      throw new IllegalArgumentException("Absent or changed immutable source mutation intent");
    }
    requireChange(row, change);
    return sourceChangeSnapshot(row);
  }

  private SourceChangeSnapshot sourceChangeSnapshot(Record row) {
    return new SourceChangeSnapshot(
        row.get("change_id", UUID.class),
        row.get("binding", byte[].class),
        row.get("status", String.class),
        row.get("requested_at", OffsetDateTime.class),
        row.get("committed_at", OffsetDateTime.class),
        row.get("aborted_at", OffsetDateTime.class),
        abortReason(row.get("abort_reason", String.class)));
  }

  private SourceChangeAbortReason abortReason(String value) {
    return value == null ? null : SourceChangeAbortReason.valueOf(value);
  }

  /**
   * Rows-first creator producer acquisition: never wait on a source-first mutation while retaining
   * Account/tenant/terms locks. Missing rows or contention must roll back the entire owner capture;
   * neither condition is a terminal authorization outcome. V87 establishes real-source lock rows.
   */
  public void lockProducerSourcesNowait(List<SourceEvidence> sources) {
    requireTransaction();
    if (sources == null || sources.isEmpty()) {
      throw new IllegalArgumentException("Complete existing creator sources required");
    }
    String previous = null;
    for (SourceEvidence source : sources) {
      if (previous != null && previous.compareTo(source.key()) >= 0) {
        throw new IllegalArgumentException("Distinct sorted creator source vector required");
      }
      if (dsl.fetchOne(
              "SELECT source_key FROM account_draft_authorization_source_locks"
                  + " WHERE source_key = ? FOR UPDATE NOWAIT",
              source.key())
          == null) {
        throw new IllegalStateException("Existing creator source lock row unavailable");
      }
      previous = source.key();
    }
  }

  private void lockSources(List<SourceEvidence> sources) {
    for (SourceEvidence source : sources) {
      dsl.execute(
          "INSERT INTO account_draft_authorization_source_locks (source_key) VALUES (?) ON CONFLICT"
              + " DO NOTHING",
          source.key());
      dsl.fetchOne(
          "SELECT source_key FROM account_draft_authorization_source_locks WHERE source_key = ? FOR"
              + " UPDATE",
          source.key());
    }
  }

  /** Account-wide negative intent uses Account-before-source/operation lock order. */
  private void lockChangedAccounts(List<SourceEvidence> sources) {
    for (UUID account :
        sources.stream()
            .filter(s -> s.kind() == SourceKind.ACCOUNT || s.kind() == SourceKind.GLOBAL_ROLES)
            .map(s -> UUID.fromString(s.scopeId()))
            .distinct()
            .sorted(Comparator.comparing(UUID::toString))
            .toList()) {
      Record row =
          dsl.fetchOne(
              "SELECT account_uuid FROM accounts WHERE account_uuid = ?"
                  + " AND id > 0 AND account_uuid_source_numeric_id = id"
                  + " AND account_uuid_provenance IN ('ACCOUNT_V29_MIGRATION',"
                  + " 'ACCOUNT_REPOSITORY_INSERT', 'ACCOUNT_DATABASE_INSERT') FOR UPDATE",
              account);
      if (row == null) {
        throw new IllegalStateException("Source change requires the exact persisted Account row");
      }
    }
  }

  private boolean hasWaitingChange(List<SourceEvidence> sources) {
    for (SourceEvidence source : sources) {
      if (!dsl.fetch(
              "SELECT c.change_id FROM "
                  + CHANGES
                  + " c JOIN "
                  + CHANGED
                  + " s ON s.change_id = c.change_id WHERE s.source_key = ? AND c.status ="
                  + " 'WAITING'",
              source.key())
          .isEmpty()) {
        return true;
      }
    }
    return false;
  }

  private List<UUID> affectedOperations(List<SourceEvidence> sources) {
    return sources.stream()
        .flatMap(source ->
            dsl
                .fetch(
                    "SELECT operation_id FROM " + SOURCES + " WHERE source_key = ?", source.key())
                .getValues("operation_id", UUID.class)
                .stream())
        .distinct()
        .sorted(Comparator.comparing(UUID::toString))
        .toList();
  }

  /**
   * Every affected operation is checked independently through its exact owner settlement. Missing
   * or mixed owner evidence within an operation remains pending; terminal outcomes may differ
   * between affected operations.
   */
  private boolean hasPendingDevOperator(List<SourceEvidence> sources) {
    for (SourceEvidence source : sources) {
      if (!dsl.fetch(
              "SELECT 1 FROM account_dev_operator_sources source WHERE source.source_key = ?"
                  + " AND NOT EXISTS (SELECT 1 FROM account_dev_operator_settlements settlement"
                  + " WHERE settlement.operator_operation_id = source.operator_operation_id) LIMIT 1",
              source.key())
          .isEmpty()) return true;
    }
    return false;
  }

  private boolean allAffectedSettled(List<SourceEvidence> sources) {
    if (hasPendingPublication(sources)
        || hasPendingGameLogicIntake(sources)
        || hasPendingWorldParticipation(sources)
        || hasPendingSelectedOwnerIntakeSourceRead(sources)
        || hasPendingTenantCreationSourceOrder(sources)
        || hasPendingCharacterCreateProtection(sources)
        || hasPendingDevOperator(sources)) {
      return false;
    }
    for (UUID operation : affectedOperations(sources)) {
      Record row = readOperation(operation);
      if (settlement(originalBinding(row), Ordering.valueOf(row.get("ordering", String.class)))
          == Settlement.PENDING) {
        return false;
      }
    }
    return true;
  }

  private Settlement settlement(DraftAuthorizationFenceBinding binding, Ordering ordering) {
    if (ordering == Ordering.RESERVED) {
      return Settlement.PENDING;
    }
    var rows =
        dsl.fetch(
            "SELECT owner, outcome, readback FROM " + READBACKS + " WHERE operation_id = ?",
            binding.operationId());
    if (rows.size() != binding.requiredOwners().size()) {
      return Settlement.PENDING;
    }
    List<Outcome> outcomes = new java.util.ArrayList<>();
    var owners = java.util.EnumSet.noneOf(Owner.class);
    for (Record row : rows) {
      try {
        OwnerReadback readback = OwnerReadback.fromStored(row.get("readback", byte[].class));
        readback.requireBinding(binding);
        if (!binding.requiredOwners().contains(readback.owner())
            || !owners.add(readback.owner())
            || !readback.owner().name().equals(row.get("owner", String.class))
            || !readback.outcome().name().equals(row.get("outcome", String.class))) {
          return Settlement.PENDING;
        }
        outcomes.add(readback.outcome());
      } catch (IllegalArgumentException invalidEvidence) {
        return Settlement.PENDING;
      }
    }
    boolean bothAborted = outcomes.stream().allMatch(o -> o == Outcome.DEFINITIVELY_ABORTED);
    if (ordering == Ordering.REVOKE_ORDER) {
      return bothAborted ? Settlement.FAILED_NONPUBLICATION : Settlement.PENDING;
    }
    if (outcomes.stream().allMatch(o -> o == Outcome.COMMITTED)) {
      return Settlement.COMMITTED;
    }
    return bothAborted ? Settlement.FAILED_NONPUBLICATION : Settlement.PENDING;
  }

  private Record readOperation(UUID operation) {
    return dsl.fetchOne(
        "SELECT * FROM " + FENCES + " WHERE operation_id = ? FOR UPDATE", operation);
  }

  /** Exact immutable inspection without acquiring the operation row lock. */
  private Record inspectOperation(UUID operation) {
    return dsl.fetchOne("SELECT * FROM " + FENCES + " WHERE operation_id = ?", operation);
  }

  private Record readChange(UUID change) {
    return dsl.fetchOne("SELECT * FROM " + CHANGES + " WHERE change_id = ? FOR UPDATE", change);
  }

  private Record requireExact(Record row, DraftAuthorizationFenceBinding binding) {
    if (row == null
        || !binding.operationId().equals(row.get("operation_id", UUID.class))
        || !Arrays.equals(row.get("binding", byte[].class), binding.canonicalBytes())
        || !binding.requestId().equals(row.get("request_id", UUID.class))
        || !binding.commitId().equals(row.get("commit_id", UUID.class))
        || !binding.fenceId().equals(row.get("fence_id", UUID.class))) {
      throw new IllegalArgumentException("Absent or changed immutable Draft operation");
    }
    List<Record> sourceRows =
        dsl
            .fetch(
                "SELECT source_key, source_evidence FROM " + SOURCES + " WHERE operation_id = ?",
                binding.operationId())
            .stream()
            .sorted(Comparator.comparing(record -> record.get("source_key", String.class)))
            .toList();
    if (sourceRows.size() != binding.sources().size()) {
      throw new IllegalStateException("Incomplete source participation");
    }
    for (int i = 0; i < sourceRows.size(); i++) {
      SourceEvidence source = binding.sources().get(i);
      if (!source.key().equals(sourceRows.get(i).get("source_key", String.class))
          || !Arrays.equals(
              source.canonicalBytes(), sourceRows.get(i).get("source_evidence", byte[].class))) {
        throw new IllegalStateException("Source participation differs from exact binding");
      }
    }
    return row;
  }

  private void requireChange(Record row, SourceChange change) {
    if (row == null || !Arrays.equals(row.get("binding", byte[].class), change.canonicalBytes())) {
      throw new IllegalArgumentException("Absent or changed immutable source mutation intent");
    }
    List<String> stored =
        dsl
            .fetch("SELECT source_key FROM " + CHANGED + " WHERE change_id = ?", change.changeId())
            .getValues("source_key", String.class)
            .stream()
            .sorted()
            .toList();
    if (!stored.equals(change.sources().stream().map(SourceEvidence::key).toList())) {
      throw new IllegalStateException("Incomplete source change participation");
    }
  }

  private FenceSnapshot snapshot(Record row) {
    return new FenceSnapshot(
        Ordering.valueOf(row.get("ordering", String.class)),
        row.get("binding", byte[].class),
        row.get("reserved_at", OffsetDateTime.class),
        row.get("ordered_at", OffsetDateTime.class));
  }

  private void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw new IllegalStateException("Writable caller Account transaction required");
    }
    dsl.connection(connection -> {
      if (connection.getAutoCommit()
          || connection.isReadOnly()
          || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
        throw new IllegalStateException(
            "Transaction-bound writable READ_COMMITTED connection required");
      }
    });
  }
}
