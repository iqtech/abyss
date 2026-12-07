# scanNodesOfType fails with a read restart under concurrent writes

Created: 2026-12-07

`YugabytePersistentStore.scanNodesOfType` (abyss 0.37.4) streams with `autoCommit = false` and
`fetchSize = 500` at the default isolation level, then rolls back. Once the first page reaches the
client, YSQL can't retry the read transparently. A write that commits during the scan to a `nodes`
tablet the scan hasn't reached yet makes the scan fail.

## Verified by execution (dev YB 2025.1.0.1, 2026-12-07)

Probe scripts are in `probes/`: `lockprobe.sh` checks locks, `restartprobe.sh` reproduces the
restart on a table scan, `idxprobe.sh` on the index scan. The repro is deterministic: open a cursor, FETCH 100,
commit an UPDATE of ~2k rows through a second connection (dblink), then FETCH ALL.

- **Current shape fails 5/5.** Default (RC) isolation, base table split into 3 tablets. psql reports
  `portal "c" cannot be run` (55000, MarkPortalActive), not "Restart read required". The JDBC
  wording isn't verified.
- **Controls pass:** a single base tablet with the same write; 3 tablets with a no-op write.
- **Fix passes 5/5:** `BEGIN ISOLATION LEVEL SERIALIZABLE, READ ONLY, DEFERRABLE`. The row read
  after the write still shows the old value, so the snapshot is consistent.
- **Fix is lock-free.** pg_locks shows nothing while it runs, and a concurrent writer committed in
  42 ms. The control, plain `SERIALIZABLE`, takes `STRONG_READ` on every tablet and blocks the writer
  until its timeout. The fix's first statement waits ~max_clock_skew_usec (513 ms at the default
  500 ms).
- **The index split doesn't matter.** `idx_nodes_type ON nodes (type)` hashes on `type`, so one type
  is always one index tablet. The restart comes from base-table lookups: base 3 / index 1 fails,
  base 1 / index 3 passes.

## Worse through JDBC (verified by execution, 2026-12-07)

Through the store's real JDBC path, `scanNodesOfType` doesn't fail. It **silently returns
duplicates from mixed snapshots**: 80,001 rows for 60,001 seeded. Rows 0–19,999 are replayed as
rows 20,000–39,999, and the replayed copies see writes made after the scan started. The other three
scans (`scanNodeIds` tag and fan-out, `scanEdgeIds`) fail with `Restart read required … data was
already transferred … ysql_output_buffer_size`, so they're in scope as well. See `impl-plan.md`
Results.

## Fix (proposed)

Run `SET TRANSACTION ISOLATION LEVEL SERIALIZABLE, READ ONLY, DEFERRABLE` before the
`prepareStatement`. `conn.isReadOnly = true` adds nothing on top of it, so leave it out.

## Test (proposed)

- Red first: in the test schema, split `nodes` into 3 tablets (not the index). Consume part of the
  flow, commit a write through a separate connection, collect the rest. Must throw on the current
  code and complete with the fix.
- Assert on `SQLException`, not the message text.
- Keep the default `max_clock_skew_usec`. A large value adds that much wait to every DEFERRABLE scan.
  If CI jitter shows up, use about 2 s at most.

## Open

- `loadNodeHistory` streams the same way but reads one tablet (`node_id HASH`). That matches the
  1-tablet control, which passed, so it's probably not exposed. Confirm with the same test.
