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
`ai/flow/2. Discuss/edge-history`, whose `probes/` holds both probes.

## Behaviour change

A new node's first version is a timestamp in microseconds, not 1. Versions stay ordered and consecutive within
one life of the id. To check: tests asserting exact versions (`NodeVersionTest`, `NodeHistoryTest`,
`NodeHistoryReadTest`), downstream readers, and VersionGuardPlan.

## Test

Red first: the three steps above through two real stores, asserting that the re-create commits.
