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
  `edges.version` is needed before the first annotated type. The leftover-rows cleanup (below) runs after the
  last pod without the annotation is gone.
- **`UnknownEdge` isn't a gap:** the store never decodes one, and saving one would fail at serialization.

## Found in Discuss (2026-12-22)

- **Rows left by old pods can block a re-created key (executed on the node path).** When a rolling deploy adds
  `@WithHistory` to an existing type, old pods know the type as plain and their deletes skip the cascade. A
  re-created key starts at version 1 again and collides with the leftover rows: the save fails with 23505
  until they're deleted. Nodes have a cleanup statement for this in `ysql-schema.sql`, to run once the last
  old pod is gone. Edges need the same one, joined on `(from_id, to_id, type)`, and will probably need it more
  often: relinking a pair is normal, re-creating a deleted node id is rare.
  - Seeding the first version from the clock was tested as an alternative and dropped (2026-12-23): one
    statement per rollout is simpler than versions that don't start at 1. Details and probes:
    `ai/flow/dropped/node-history-recreate-blocked`.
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

## Open, cane's call

- **Does delete erase edge history, as on nodes? Proposed: yes,** for the erasure reason above. A retarget is
  a delete of the old key, so it erases that key's history too. "Was a connected to b last year" is then
  answerable only if the edge is closed rather than removed: a same-key `modifyEdge` that sets an end date,
  which history keeps.

Proposed defaults, not confirmed yet:

- `version` moves only in the history statement, so plain edges pay nothing.
- `version` starts at 1 and counts history saves, as on nodes.
- The history PK is the full key, `(from_id, to_id, type)`.
- The read API (`history` by edge class and both endpoints) is in v1, since nodes ended up needing it.
- `@WithHistory` on an edge class with no persistent store fails at construction, as on nodes.

## Later

The edge guard follows the node guard (`ai-scripts/VersionGuardPlan.md`, Q3), over the same machinery.
Probed live, semantics only: `ON CONFLICT … WHERE version = ?` matches §2.1 on the composite key, and a
multi-row guarded `UPDATE … FROM unnest` writes only the fresh rows. Two proposed rules, undecided: a
retarget's delete is guarded (an exception to "deletes stay unguarded") and its target is insert-only.
