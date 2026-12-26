-- A published HELP read resolves just this part from the reviewed digest.
CREATE TABLE game_design_help_part (
    digest TEXT PRIMARY KEY,
    content BYTEA NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 262144),
    CHECK (digest = 'sha256:' || encode(sha256(content),'hex'))
);
-- [jooq ignore start]
CREATE FUNCTION reject_help_part_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Reviewed HELP parts are immutable' USING ERRCODE='23514';
END;
$$;
CREATE TRIGGER immutable_help_part BEFORE UPDATE OR DELETE OR TRUNCATE ON game_design_help_part
    FOR EACH STATEMENT EXECUTE FUNCTION reject_help_part_change();
-- [jooq ignore stop]
