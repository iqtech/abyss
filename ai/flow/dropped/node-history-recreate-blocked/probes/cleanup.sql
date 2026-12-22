\set QUIET on
\pset format unaligned
\pset tuples_only on
DROP SCHEMA IF EXISTS abyss_sweep CASCADE; CREATE SCHEMA abyss_sweep;
CREATE TABLE abyss_sweep.nodes (LIKE abyss.nodes INCLUDING ALL);
CREATE TABLE abyss_sweep.node_history (LIKE abyss.node_history INCLUDING ALL);
SET search_path = abyss_sweep;
-- The store's two upserts: hist = annotated pod, plain = old pod.
PREPARE hist(bytea, text) AS WITH u AS (INSERT INTO nodes AS n (id, type, data, tags, created_at, updated_at)
  VALUES ($1, 't', jsonb_build_object('name', $2), '{}', now(), now())
  ON CONFLICT (id) DO UPDATE SET data = EXCLUDED.data, updated_at = EXCLUDED.updated_at, version = n.version + 1
  RETURNING id, version, type, data, updated_at)
  INSERT INTO node_history (node_id, version, type, data, updated_at) SELECT id, version, type, data, updated_at FROM u;
PREPARE plain(bytea, text) AS INSERT INTO nodes AS n (id, type, data, tags, created_at, updated_at)
  VALUES ($1, 't', jsonb_build_object('name', $2), '{}', now(), now())
  ON CONFLICT (id) DO UPDATE SET data = EXCLUDED.data, updated_at = EXCLUDED.updated_at, version = n.version + 1;
-- A: 3 saves, old pod deletes.  B: same, then the old pod re-creates it.
EXECUTE hist('A', 'a1'); EXECUTE hist('A', 'a2'); EXECUTE hist('A', 'a3'); DELETE FROM nodes WHERE id = 'A';
EXECUTE hist('B', 'b1'); EXECUTE hist('B', 'b2'); EXECUTE hist('B', 'b3'); DELETE FROM nodes WHERE id = 'B'; EXECUTE plain('B', 'b-new');
-- C: healthy, 2 saves.  D: healthy, existed before the annotation (v1..v2 plain), then 1 history save.
EXECUTE hist('C', 'c1'); EXECUTE hist('C', 'c2');
EXECUTE plain('D', 'd1'); EXECUTE plain('D', 'd2'); EXECUTE hist('D', 'd3');
CREATE VIEW h AS SELECT convert_from(node_id, 'UTF8') || ':' || string_agg(version || '=' || (data->>'name'), ',' ORDER BY version) FROM node_history GROUP BY node_id ORDER BY 1;
\echo '== blocked before any cleanup (A, B expected to fail)'
EXECUTE hist('A', 'a-again'); EXECUTE hist('B', 'b-again');
SELECT * FROM h;
\echo '== cleanup 1: history rows whose node is gone'
DELETE FROM node_history h WHERE NOT EXISTS (SELECT 1 FROM nodes n WHERE n.id = h.node_id);
BEGIN; EXECUTE hist('A', 'a-again'); ROLLBACK; BEGIN; EXECUTE hist('B', 'b-again'); ROLLBACK;
SELECT * FROM h;
\echo '== cleanup 2: history rows above the live version, or with no node'
DELETE FROM node_history h WHERE NOT EXISTS (SELECT 1 FROM nodes n WHERE n.id = h.node_id AND n.version >= h.version);
EXECUTE hist('A', 'a-again'); EXECUTE hist('B', 'b-again');
SELECT * FROM h;
DROP SCHEMA abyss_sweep CASCADE;
