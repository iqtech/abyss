# A re-created @WithHistory node can never be saved again after an old pod deleted it

Created: 2026-12-22

## Symptom (verified by execution, dev YB, real store)

Two stores on one schema: a new pod with `@WithHistory` on the type, and an old pod whose module has the same
serial name without the annotation, as during a rolling deploy that adds it.

1. New pod saves the node three times: history v1, v2, v3.
2. Old pod deletes it. The type is plain there, so the cascade is skipped: 0 nodes, 3 history rows left.
3. New pod saves the id again: `duplicate key value violates unique constraint "node_history_pkey"`, 5 of 5.

The save rolls back, so the node row never exists, the next save starts at version 1 again, and the id stays
blocked until its `node_history` rows are deleted by hand.

Removing `@WithHistory` and adding it back later leads to the same state (nodes-history `idea.md` item 4, by
reading).

## Fix (proposed)

Seed the first version from the clock, in the column default. No code change:

```sql
ALTER TABLE abyss.nodes ALTER COLUMN version
    SET DEFAULT (extract(epoch FROM clock_timestamp()) * 1000000)::bigint;
```

Existing rows keep their versions, and ids that are already blocked start above their old rows. Measured on an
edge history table, not on nodes: same cost (954 vs 950 ms, 10,010 saves), see
`probes/EdgeHistoryDesignProbe.kt`.

## Behaviour change

A new node's first version is a timestamp in microseconds, not 1. Versions stay ordered and consecutive within
one life of the id. To check: tests asserting exact versions (`NodeVersionTest`, `NodeHistoryTest`,
`NodeHistoryReadTest`), downstream readers, and VersionGuardPlan.

## Test

Red first: the three steps above through two real stores, asserting that the re-create commits.

## Dropped

Date: 2026-12-23
From step: 0. Issues
Reason: no code change needed (cane). The id is blocked only while leftover history rows exist, and only pods
without the annotation leave them, so one `DELETE` after the rollout clears it. It's documented in
`ysql-schema.sql`, next to the `ALTER` notes:

```sql
DELETE FROM abyss.node_history h WHERE NOT EXISTS
    (SELECT 1 FROM abyss.nodes n WHERE n.id = h.node_id AND n.version >= h.version);
```

Verified by execution (`probes/cleanup.sql`, dev YB, the store's upserts as raw SQL): it unblocks an id an old
pod deleted, and one an old pod deleted and re-created, and leaves healthy nodes' history alone. Without the
version condition the second case stays blocked, because the node exists again at version 1. In that case the
earlier life's version 1 row stays as the first history entry.

Versions keep starting at 1. The clock-seeded default above also worked but changes what a version means.
