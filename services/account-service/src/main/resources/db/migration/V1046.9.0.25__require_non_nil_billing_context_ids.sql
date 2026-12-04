-- Match the Account BillingContext UUID boundary for new typed evidence without scanning history.
ALTER TABLE account_recent_reauthentication_evidence
    ADD CONSTRAINT account_recent_reauthentication_billing_context_non_nil_ids CHECK (
        billing_context_digest IS NULL
        OR (
            account_uuid <> '00000000-0000-0000-0000-000000000000'::UUID
            AND billing_context_subscription_id <> '00000000-0000-0000-0000-000000000000'::UUID
            AND billing_context_original_request_id <> '00000000-0000-0000-0000-000000000000'::UUID
            AND billing_context_authorization_request_id <> '00000000-0000-0000-0000-000000000000'::UUID
        )
    ) /* [jooq ignore start] */ NOT VALID /* [jooq ignore stop] */;
