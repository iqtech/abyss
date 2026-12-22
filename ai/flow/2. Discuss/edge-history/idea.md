# Edge history

Created: 2026-11-02

Keep every committed state of a `@WithHistory` edge, the way nodes-history does for nodes
(`ai/flow/6. Test/nodes-history`). Same annotation, eager resolution, wiring check and persistent-layer
rule; same multi-row statement with ISO instants, retry and duplicate-key cut. This is its own item
because edges differ in identity, in how they're modified and in hub shape.

## Blockers, both shipped

1. `modifyedge-same-key-delete-insert` (`526bded`, 2026-12-22): a same-key `modifyEdge` no longer deletes the
   row, so its history and `version` survive. A retarget still deletes the old key.
2. `batch-partition-node-and-edge-saves` (`2d6dbef`, 2026-12-07): `statementOrder` groups every save by
   `statementOf`, so a history edge statement needs nothing more there.

## Measured

`EdgeHistoryProbeTest`, raw JDBC, `-Pperf`, dev YB, median of 5 interleaved rounds after a warm-up, counts
asserted every run, on tables with production's indexes:

| workload | result |
|---|---|
| plain + `version`, single 1001 | +2.0% |
| plain + `version`, batched 10007 | +6.1% spread, +8.4% hub |
| history, per-row CTE, single 1001 | +3.7% (PK by key), +5.5% (PK by from) |
| history, multi-row, batched 10007 | −22.0% / −20.4% spread, −18.1% / −19.8% hub (PK by key / by from) |
| delete of a history type, batched 3003 | +99.9% against bare |

## Design position (by reading, not agreed)

- **Identity is `(from_id, to_id, type)`:** there's no surrogate id. A retarget is a new key, so the old
  key's history goes with the delete cascade.
- **Delete is simpler than on nodes:** `DeleteEdge` carries its type, so the store picks the statement up
  front. Plain types keep the bare `DELETE`, 0%, against +5.7% on nodes. Unknown types still cascade.
- **`version` in the history statement only:** plain edge upserts stay untouched while the guard is
  parked. That defers +6–8%, it doesn't avoid it: a guard needs every write to bump, and adding that later
  is a code change, not a migration. During that rollout old pods won't bump.
- **History PK `((from_id, to_id, type) HASH, version ASC)`:** a hub's unbounded history doesn't pile onto
  one tablet, and every v1 access has the full key. The price: "all history from node x" is a full scan.
  One dev container can't show tablet hot spots, and hub against spread showed no real difference, so
  this rests on reasoning. Measure on a real topology.
- **Node delete:** the cascade expands through the adjacency index into one `RemoveEdge` per edge, so each
  history edge pays the cascade, and a hub delete doubles. Ephemeral edges aren't in the index and aren't
  in history.
- **Rollout:** `edge_history` must exist before a build that cascades unknown types. The `ALTER` for
  `edges.version` is needed before the first annotated type. If the version is seeded from the clock, that's
  two steps, as the probe did it: `ADD COLUMN … DEFAULT 1`, then `ALTER COLUMN … SET DEFAULT`. A volatile
  default inside `ADD COLUMN` rewrites the table in PostgreSQL (not checked on YB).
- **`UnknownEdge` isn't a gap:** the store never decodes one, and saving one would fail at serialization.

## Found in Discuss (2026-12-22)

- **A counter that restarts at 1 can block a key for good (executed on the shipped node path).** When a
  rolling deploy adds `@WithHistory` to an existing type, old pods know the type as plain and their deletes
  skip the cascade. The history rows stay, a re-create starts at version 1 and collides with them, and since
  the save rolls back, every retry collides again: 5 of 5 failed with 23505. Filed for nodes as
  `ai/flow/0. Issues/node-history-recreate-blocked`. Edges copying the node design would inherit it.
- **Seeding the first version from the clock fixes it (executed, raw SQL on edges):**
  `version BIGINT NOT NULL DEFAULT (extract(epoch FROM clock_timestamp()) * 1000000)::bigint`, updates still
  `+ 1`. Over the same orphans the re-create and the next save commit and history stays in order. Cost, half
  inserts and half updates, 10,010 saves, median of 7 interleaved rounds: 954 ms against 950 ms.
  - Versions are ordered, and consecutive within one life of the key, but don't start at 1 or count saves.
    Paging with `from = last + 1` is unaffected, and 0 stays free for the guard.
  - Clock skew between nodes matters only when a key is re-created within the skew of its previous creation
    and orphans exist. The save then fails once, and a later retry reads a later clock (by reasoning).
- **Old pods' saves go missing in that same rollout, and nothing shows it (by reading).** An old pod saves a
  history edge with the plain upsert, so that state gets no history row. On nodes every upsert increments
  `version`, which leaves a visible gap in the numbers. With `version` moving only in the history statement,
  the numbers stay consecutive and the lost state can't be detected. That's the price of leaving plain edges
  untouched.
- **`@WithHistory` on an edge class is ignored silently today (by reading):** `TypeTagRegistry` and the store's
  `NodeTypeCollector` look at node classes only. The wiring check has to cover edges.
- **History that outlives its edge can't be erased with the node (by reading).** `removeNode` finds edges
  through the adjacency index, which holds live edges only. History of an edge removed earlier would be out of
  its reach, and finding it by endpoint needs two more indexes on `edge_history`.

Probe: `probes/EdgeHistoryDesignProbe.kt` (run from `abyss-store-yugabyte/src/test`).

## Open, cane's calls

- **Does delete erase edge history, as on nodes? Proposed: yes,** for the erasure reason above. A retarget is
  a delete of the old key, so it erases that key's history too. "Was a connected to b last year" is then
  answerable only if the edge is closed rather than removed: a same-key `modifyEdge` that sets an end date,
  which history keeps.
- **Seed the version from the clock? Proposed: yes,** in the first DDL. It can also be switched on later
  without touching old rows, but until then a key can get blocked.
- **Fix nodes first, as its own item, or together with edges?** Same column default, but nodes are shipped.

Proposed defaults, not confirmed yet:

- `version` moves only in the history statement, so plain edges pay nothing.
- The history PK is the full key, `(from_id, to_id, type)`.
- The read API (`history` by edge class and both endpoints) is in v1, since nodes ended up needing it.
- `@WithHistory` on an edge class with no persistent store fails at construction, as on nodes.

## Later

The edge guard follows the node guard (`ai-scripts/VersionGuardPlan.md`, Q3), over the same machinery.
Probed live, semantics only: `ON CONFLICT … WHERE version = ?` matches §2.1 on the composite key, and a
multi-row guarded `UPDATE … FROM unnest` writes only the fresh rows. Two proposed rules, undecided: a
retarget's delete is guarded (an exception to "deletes stay unguarded") and its target is insert-only.
