-- What the audit of a job needs to prove that it has read the log completely (R11, R17).

-- Only checkpoints with a valid signature are stored from here on; nothing wrote any before.
ALTER TABLE checkpoints ADD COLUMN signed_at timestamptz NOT NULL;

COMMENT ON COLUMN checkpoints.signed_at IS 'the time in the signature of the log';

-- One row for each commit of a unit, written in its transaction. Units of older jobs have none.
CREATE TABLE tile_roots (
    unit_id    bigint,
    first_tile bigint,
    roots      bytea[] NOT NULL,
    PRIMARY KEY (unit_id, first_tile)
);

COMMENT ON COLUMN tile_roots.roots IS
    'Merkle roots of first_tile and the tiles after it, from the leaf hashes of the entries that were processed; NULL for a tile with an entry that has none';

COMMENT ON COLUMN unit_audits.root_ok IS
    'whether all tiles are in the signed tree of checkpoint_size; NULL: not audited, or no roots';
COMMENT ON COLUMN unit_audits.checkpoint_size IS 'tree size of the checkpoint of the last audit';
