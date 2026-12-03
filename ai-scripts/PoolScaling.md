# YSQL connection pool sizing (3-node YugabyteDB cluster)

Date: 2026-12-03, on 0.37.3 + issue `commit-cache-divergence-and-pool-sizing` phases #1-#3 (`d26a912`).
Status: proposal. The numbers in §4 depend on two inputs that are still open (§6).

## 1. How the pool is set

The store's JDBC dispatcher follows the connection pool automatically (phase #3: every JDBC call runs
on `Dispatchers.IO.limitedParallelism(poolSize)`). Only the connection pool is ever set.

- **`create`, the usual way.** `YugabytePersistentStore.create(..., ysqlMaxPoolSize = N)`. Default is 20;
  Hikari's `minimumIdle` is set to the same N, so every pod holds N connections open. [read]
- **Your own `HikariDataSource`**, for settings `create` doesn't expose (`connectionTimeout`,
  `maxLifetime`, a metrics tracker):
  `YugabytePersistentStore(ds, module, schema)`. `poolSize` is read through
  `ysql.unwrap(HikariDataSource::class.java)`, so it also works behind a wrapping DataSource
  (`StoreDispatcherTest` E). Any other DataSource gets 64. [read + executed]
- **`create(..., configure = { ... })`** (issue #4): runs last on the `HikariConfig`, so it overrides any
  Abyss default, `maximumPoolSize` included; the dispatcher follows the built pool (`StoreMetricsTest` C1).
  This replaces the second path for most uses:
  `create(..., ysqlMaxPoolSize = 24, configure = { connectionTimeout = 2_000; metricsTrackerFactory = myTracker })`.

## 2. Connection budget

- `max_connections = 300` per tserver. [executed: `show max_connections` on the 2025.1.0.1 dev container,
  defaults]
- 3 tservers ≈ 900. Keep about 20% free for admin, migrations and other clients, so **Abyss has about 720
  connections cluster-wide**.
- `ysqlLoadBalance = true` (the `create` default) makes the smart driver spread each pod's connections
  evenly across the tservers, so the per-tserver share is about `pods × N / 3`.
- **Rolling deploys** double the count for a while: old and new pods hold their pools at the same
  time. Budget for `2 × peak pods × N` ≤ 720.

## 3. Size by tserver CPU, not by the budget

Past the point where the cluster's CPUs are busy, more connections only move the queue from Abyss's
dispatcher into the database, where it costs memory per backend and raises contention aborts (40001).

- Working rule: **2-4 active connections per tserver vCPU** for short OLTP upserts. This is a starting
  point, not measured on YB.
- Evidence that more connections stop helping [executed, `StoreDispatcherTest` M1(c), single-node dev
  container]: a pool of 100 reached 100 active connections after phase #3 (64 before), but throughput
  went only 92 → 96 commits/s (50-node commits). The database was the limit, not connections.
- So the cluster-wide target is `tserver vCPUs total × 2..4`, divided by peak pod count.

## 4. Proposal

Worked example, **3 × 8 vCPU tservers and 4 Abyss pods** (replace with the real inputs, §6):

- Useful cluster concurrency: 24 vCPU × 3-4 ≈ 72-96.
- **`ysqlMaxPoolSize = 24` per pod.** Steady state 4 × 24 = 96; rolling deploy 8 × 24 = 192; both well
  inside 720.

| Setting | Value | Why |
|---|---|---|
| `ysqlUrl` | all 3 seeds: `jdbc:yugabytedb://n1:5433,n2:5433,n3:5433/db` | the smart driver discovers tservers from any reachable seed, so no single host is a point of failure |
| `ysqlLoadBalance` | `true` (default) | spreads connections evenly across tservers |
| `ysqlTopologyKeys` | only across zones: `cloud.region.zoneA:1,cloud.region.zoneB:2,...` | keeps SQL coordination in the local zone, with fallback |
| `connectionTimeout` | 2-3 s instead of Hikari's 30 s | rarely reached after phase #3 (see §5), but stops a shared or leaking pool from hanging callers for 30 s |
| `minimumIdle` | = pool (what `create` does) | fixed connections per pod, so the budget in §2 stays predictable |
| `maxLifetime` | Hikari default (30 min), or below the idle timeout of any LB/proxy in between | avoids connections being cut silently |

## 5. Where waiting happens after phase #3

Before phase #3, a caller waiting for a connection blocked an IO thread inside Hikari's `getConnection`,
and Hikari's acquire-time metric showed the wait. Now the dispatcher has exactly one thread per
connection, so a thread almost always finds a free connection: **Hikari's acquire time will read close to
zero.** The wait moved into the store dispatcher's queue, where the caller is suspended and still
cancellable. That queue has no timeout and no Hikari metric. Issue #4 added the store-level hook:
`create(..., metrics = object : YsqlStoreMetrics { override fun call(op, queuedNanos, runNanos, failed) {...} })`
reports queue wait and run time per JDBC call (point reads and commits; scans aren't timed). Its cost
measured at nothing visible: 3194-3213 commits/s with `NONE` against 3178-3254 with a counting
listener, interleaved in one JVM (`StoreDispatcherTest` M1(d)). On the graph side, `AbyssMetrics`
(`commit`, `cachePopulation`, `cacheRepair`) splits commit time from cache time.

## 6. Sizing procedure and open inputs

Inputs still needed: **vCPUs per tserver**, and **Abyss pod count** (min and peak, with HPA).

Procedure, once #4 is in:
1. Start at the §4 value for the real inputs.
2. Run the backend load test at increasing N (concurrent writers per pod). Record per step: dispatcher
   queue wait p50/p99, JDBC run time p50/p99, cache population time, commits/s, and the 40001 retry
   rate.
3. The right pool is the smallest one where commits/s has stopped rising. Above it, run time and
   retries rise while throughput doesn't; below it, queue wait dominates while the tservers have idle
   CPU.
