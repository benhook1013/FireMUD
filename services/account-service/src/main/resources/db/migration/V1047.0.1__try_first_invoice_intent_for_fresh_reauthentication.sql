-- Fresh billing proof must not wait on signed intake while holding producer fences.
-- Both modes derive the same exact intent key; other callers retain blocking semantics.
-- [jooq ignore start]
CREATE FUNCTION account_first_invoice_intent_lock_key(intent_id TEXT, provider_livemode BOOLEAN)
RETURNS BIGINT LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT pg_catalog.hashtextextended(
        'account-first-invoice-intent:' || provider_livemode::TEXT || ':' || intent_id, 0);
$$;

CREATE OR REPLACE FUNCTION account_lock_first_invoice_intent(intent_id TEXT, provider_livemode BOOLEAN)
RETURNS VOID LANGUAGE plpgsql VOLATILE STRICT AS $$
BEGIN
    PERFORM pg_catalog.pg_advisory_xact_lock(
        account_first_invoice_intent_lock_key(intent_id, provider_livemode));
END;
$$;

CREATE FUNCTION account_try_lock_first_invoice_intent(intent_id TEXT, provider_livemode BOOLEAN)
RETURNS BOOLEAN LANGUAGE sql VOLATILE STRICT AS $$
    SELECT pg_catalog.pg_try_advisory_xact_lock(
        account_first_invoice_intent_lock_key(intent_id, provider_livemode));
$$;
-- [jooq ignore stop]
