-- A published HELP read resolves just this part from the reviewed digest.
CREATE TABLE game_design_help_part (
    digest VARCHAR(71) PRIMARY KEY,
    content BYTEA NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 262144)
);
-- [jooq ignore start]
-- PostgreSQL computes the digest over the exact bytes, including on a direct database insert.
ALTER TABLE game_design_help_part ADD CONSTRAINT ck_game_design_help_part_digest
    CHECK (digest = 'sha256:' || encode(sha256(content),'hex'));

CREATE FUNCTION reject_help_part_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Reviewed HELP parts are immutable' USING ERRCODE='23514';
END;
$$;
CREATE TRIGGER immutable_help_part BEFORE UPDATE OR DELETE OR TRUNCATE ON game_design_help_part
    FOR EACH STATEMENT EXECUTE FUNCTION reject_help_part_change();
-- [jooq ignore stop]
