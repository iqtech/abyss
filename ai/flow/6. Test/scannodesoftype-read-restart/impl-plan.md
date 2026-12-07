# Impl plan: scanNodesOfType read restart

Created: 2026-12-07. Source: `issue.md`; the probes are in `probes/`.

## Results (2026-12-07, uncommitted)

Test: `ScanReadRestartTest`, 4 probes, one per scan. It seeds 60,001 rows (not the 10,001 in step 1)
so the id output overflows the YSQL output buffer. Fix: the private `snapshotRead` helper in
`YugabytePersistentStore`, used by all four scans. The GIN tag query also gets `fetchSize = 500`.

| Probe | Old code | Fix | Fix minus the `SET TRANSACTION` line (guard) |
|---|---|---|---|
| 1 `scanNodesOfType` | **79,001 / 80,001 rows of 60,001, no error.** The first ~1 tablet (19–20k rows) is replayed from a newer snapshot, ~100 replayed copies read "bumped" | 5/5 green | red 2/2 (same replay) |
| 2 `scanNodeIds(tag)` | `PSQLException: Restart read required (query layer retry isn't possible because data was already transferred, consider increasing the tserver gflag ysql_output_buffer_size)` | 5/5 green | red 2/2: 125–127k rows of 60,001 (replay) |
| 3 `scanNodeIds(null, 1)` | same exception | 5/5 green | red 2/2: 125–126k of 63,002 |
| 4 `scanEdgeIds(1)` | same exception | 5/5 green | red 2/2: 120,001 of 60,001 |

- The guard had a third run. It's invalid: the Gradle wrapper JVM segfaulted in G1 (JDK 21.0.13)
  before the tests ran, and the XML it read was stale.
- **autoCommit off without DEFERRABLE is worse than the old code.** The autocommit-on scans stop
  throwing and silently return duplicates. The helper is only correct with the `SET TRANSACTION`
  line.
- Module suite: 123/124 on the first run. The failure was `TokenRangeScanFeasibilityTest`, which is
  pure YCQL and doesn't touch the changed code (499 of 500 rows). It passed 3/3 alone and in the full
  build, so it's flaky. Full `./gradlew build`: 562 tests, 0 failed.
- Committed on `dev`. The CHANGELOG entry and the 0.37.5 bump come with the publish flow, as in
  `52b7bf2`.

## Facts this plan rests on

Verified by execution on the dev YB 2025.1.0.1 container, 2026-12-07:

- The current shape (RC, streaming cursor) fails when a write lands mid-scan and the base table has
  more than 1 tablet: 5/5. With 1 tablet it passes. `SERIALIZABLE, READ ONLY, DEFERRABLE` passes
  5/5 and takes no locks.
- The index split doesn't matter: `(type HASH)` puts one type in one index tablet. Index entries are
  ordered by the base row's ybctid (its hash), so the first batch of lookups hits only the lowest
  base tablet. The later tablets get their read limit after the write, and that triggers the restart.
- `CREATE TABLE s.nodes (LIKE abyss.nodes INCLUDING ALL) SPLIT INTO 3 TABLETS` works. It copies
  `nodes_type_idx (type HASH)`, and `yb_table_properties` reports 3 tablets.
- `abyss.nodes` in `abyss_test_graph` has **1 tablet**, so no existing test could hit this.
- The tests run against the live dev container (`localhost:5433/abyss_test_graph`), not
  testcontainers. `max_clock_skew_usec` is a tserver flag on that shared container, so it stays at
  the default 500 ms. Raising it would slow every DEFERRABLE scan, sniper's included.

Not verified yet, covered by step 1:
- The JDBC form: `SET TRANSACTION …` as the first statement after `autoCommit = false`, sent through
  the YB smart driver. The probes used psql's `BEGIN ISOLATION LEVEL …`.
- The exception the flow throws on the old code (psql showed `portal "c" cannot be run`, 55000).

## Scope (widened 2026-12-07)

This issue covers four streamed reads: `scanNodesOfType`, `scanNodeIds(tag)` (GIN),
`scanNodeIds(null)` (the `yb_hash_code` fan-out) and `scanEdgeIds`. Each gets its own red probe
test. A scan is fixed only if its probe goes red. A probe that stays green gets its result written
down here, and that scan is left alone. `scanNodesOfType` is fixed and committed first. The others
follow in this issue.

Two probe designs:
- **Streamed (`scanNodesOfType`):** a deterministic hook. Write at row 100 of the collection, then
  assert that the snapshot is consistent (see below).
- **Autocommit-on (`scanNodeIds`, `scanEdgeIds`):** the driver pulls the whole result before
  `executeQuery` returns, so a write from the collector would land too late. A background writer
  loops single-row updates on its own connection for as long as the scan runs. Assertions: the scan
  completes, and the id count is exact (the writer only touches `data`). The fan-out probes use
  `parallelism = 1`, so one statement spans all 3 tablets. With 60k+ rows the id output is ~1.8 MB,
  well past the YSQL output buffer, so a restart can't be retried server-side.

Fix for the autocommit-on scans, only for those that go red: a small private helper shared by all
four call sites. It sets `autoCommit = false`, runs `SET TRANSACTION … DEFERRABLE`, and rolls back
in `finally`. Side effect: `fetchSize = 500` starts working, so ranges stream instead of being
pulled whole into memory (the comment at `:270` cites 58.9 MB vs 0.2 MB). Call that out in the
commit. Each fan-out worker has its own transaction: one deferral per worker, run in parallel, and
one snapshot per range, as today.

## Step 1: red

New test `ScanReadRestartTest.kt` in `abyss-store-yugabyte/src/test/kotlin/…/yugabyte/`, laid out
like `NodeHistoryReadTest`:

- Private schema `abyss_scanrestart`: `nodes`, `edges` and `node_history` via `LIKE abyss.* INCLUDING
  ALL`, with **`nodes` `SPLIT INTO 3 TABLETS`**. A precondition asserts `num_tablets == 3` from
  `yb_table_properties`, so a silent 1-tablet table can't turn the test into a false green.
- Seed **10,001 rows** of `yb_test_node` with one SQL insert from `generate_series`: id
  `uuid_send(gen_random_uuid())`, data `{"type":"yb_test_node","id":…,"name":"orig"}`. The odd count
  and the random hashes spread the rows over all 3 tablets, well past one 1024-row YB fetch batch.
  Also seed **3,001 rows of a second type**, so the index really has to select.
- Before the scan, pick **301 ids**, every 33rd seeded id, which spreads them over the hash range.
- Collect `store.scanNodesOfType("yb_test_node")` with `collectIndexed`. At index 100, run one
  `UPDATE … SET data = jsonb_set(data, '{name}', '"bumped"') WHERE id = ANY(?)` on a separate
  `DriverManager` connection with autocommit on. It's one fast statement, well inside the 500 ms
  window.
- Assertions:
  1. The collection completes without throwing.
  2. It returns exactly 10,001 nodes, all `YbTestNode`.
  3. **None of them has `name == "bumped"`.** The snapshot predates the write, so rows the write
     touched still read `orig`.
- Run it on the current code and record the exception class and message here. It must fail on
  assertion 1. If it passes on the current code, stop: the test isn't reproducing the failure, so
  go back to the probe and don't change the fix.
- Run it 5 times on the current code. All 5 must fail, as in the probe. If it's flaky, the cause is
  timing against the 500 ms window: move the write earlier (index 1) before touching anything else.

## Step 2: fix

`YugabytePersistentStore.scanNodesOfType`, after `conn.autoCommit = false`:

```kotlin
conn.createStatement().use { it.execute("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE, READ ONLY, DEFERRABLE") }
```

- No `conn.isReadOnly = true`, because the `SET TRANSACTION` already does that. It would also be a
  connection-level setting on a pooled connection.
- Extend the comment block at `:270`: why DEFERRABLE (a streamed cursor can't be restarted once rows
  are on the client), that it costs ~`max_clock_skew_usec` (500 ms default) per scan, and that it's
  lock-free while plain SERIALIZABLE takes `STRONG_READ` (verified). Point to this flow item.
- The `rollback()` in `finally` stays as is.

## Step 3: green and guards

- `ScanReadRestartTest` green, 5 runs in a row.
- Guard check: delete the `SET TRANSACTION` line and the test must go red. Then restore the line.
- Full `abyss-store-yugabyte` suite, then the full build. `LoadTest` (6 scans) and
  `StoreDispatcherTest` (1) each gain ~0.5 s per scan from the deferral. Note it and don't tune it.

## Step 4: record

- Commit on `dev`. The message gives the mechanism (restart once rows are on the client, multi-tablet
  base, lock-free DEFERRABLE) and the numbers: 5/5 vs 5/5, 42 ms writer, ~500 ms deferral, 0 locks.
- Add a `CHANGELOG.md` entry. Bump the patch version (0.37.4 → 0.37.5) at publish time, per
  CLAUDE.md.
- Move this item to `6. Test`.

## Out of scope

- `loadNodeHistory`: a single `node_id` hash key is always one tablet. That matches the 1-tablet
  control, which passed. No change and no test unless you want the guard anyway.

## Risks

- **Every scan pays the deferral:** ~500 ms per `scanNodesOfType` call, or whatever
  `max_clock_skew_usec` the production cluster runs. That's noise next to a 100k-row scan, but not
  for a small type scanned often. If a caller like that shows up, a non-streaming path for small
  types is the upgrade.
- The snapshot is still bounded by `timestamp_history_retention_interval_sec`, as before. That
  doesn't change.
