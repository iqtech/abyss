CREATE USER abyss WITH PASSWORD 'abyss';
CREATE DATABASE abyss_test_graph WITH OWNER abyss;

SET ROLE abyss;

-- connect to new database
-- \c abyss_test_graph

-- YugabyteDB YSQL schema for Abyss durable storage.
-- Run once at startup; idempotent.

CREATE SCHEMA IF NOT EXISTS abyss;

-- ── nodes ────────────────────────────────────────────────────────────────────
-- `data` carries the full polymorphic JSON produced by NodeLikeHzSerializer.
-- `type` mirrors the @SerialName discriminator for indexed filtering.
-- `id` is the raw NodeId byte encoding (see KeyAdapter) — not a UUID column, since
-- the same schema serves Uuid/Long/String IDs uniformly. YugabytePersistentStore
-- always binds it via setBytes/getBytes.
-- `version` counts saves, 1-based: every node upsert increments it. 0 stays reserved.

CREATE TABLE IF NOT EXISTS abyss.nodes (
    id          BYTEA       PRIMARY KEY,
    type        TEXT        NOT NULL,
    data        JSONB       NOT NULL,
    tags        TEXT[]      NOT NULL DEFAULT '{}',
    created_at  TIMESTAMPTZ NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL,
    version     BIGINT      NOT NULL DEFAULT 1
);

CREATE INDEX IF NOT EXISTS idx_nodes_type ON abyss.nodes (type);
CREATE INDEX IF NOT EXISTS idx_nodes_tags  ON abyss.nodes USING GIN (tags);

-- Existing deployments, before the new store version rolls out (the upsert needs the column). Rows
-- created earlier read as version 1 with no history row; history starts at the migration.
-- ALTER TABLE abyss.nodes ADD COLUMN version BIGINT NOT NULL DEFAULT 1;
-- The node_history CREATE TABLE below is idempotent, run it as it stands.
--
-- After adding @WithHistory to an existing type, once the last pod without it is gone: those pods delete a
-- node without its history, and a save of the re-created id then fails with a duplicate key on
-- node_history_pkey. This removes the leftover rows, of deleted and of re-created nodes. Run it too before
-- putting the annotation back on a type that had it before.
-- DELETE FROM abyss.node_history h WHERE NOT EXISTS
--     (SELECT 1 FROM abyss.nodes n WHERE n.id = h.node_id AND n.version >= h.version);

-- ── node_history ─────────────────────────────────────────────────────────────
-- One row per committed state of a @WithHistory node. Every access has the id, so
-- there's no secondary index: an index on `type` would add a write to every insert.

CREATE TABLE IF NOT EXISTS abyss.node_history (
    node_id     BYTEA       NOT NULL,
    version     BIGINT      NOT NULL,
    type        TEXT        NOT NULL,
    data        JSONB       NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (node_id HASH, version ASC)
);

-- ── edges ────────────────────────────────────────────────────────────────────
-- Primary key matches EdgeKey: (from_id, to_id, type).
-- Secondary indexes on to_id and type support inEdges() and type-filtered scans.
-- from_id/to_id are raw NodeId bytes, same rationale as nodes.id above.

CREATE TABLE IF NOT EXISTS abyss.edges (
    from_id     BYTEA       NOT NULL,
    to_id       BYTEA       NOT NULL,
    type        TEXT        NOT NULL,
    data        JSONB       NOT NULL,
    tags        TEXT[]      NOT NULL DEFAULT '{}',
    created_at  TIMESTAMPTZ NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (from_id, to_id, type)
);

CREATE INDEX IF NOT EXISTS idx_edges_to_id ON abyss.edges (to_id);
CREATE INDEX IF NOT EXISTS idx_edges_type  ON abyss.edges (type);
CREATE INDEX IF NOT EXISTS idx_edges_tags  ON abyss.edges USING GIN (tags);

--GRANT USAGE ON SCHEMA abyss TO abyss;
--GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA abyss TO abyss;
