#!/usr/bin/env bash
# Usage: lockprobe.sh "<tx mode>"   e.g. "SERIALIZABLE" or "SERIALIZABLE, READ ONLY, DEFERRABLE"
# Session A: scan + hold 6s. Session B (t+2s): update a scanned row, 3s timeout. Session C (t+1s): pg_locks.
set -u
MODE="$1"
Q() { docker exec -i docker-yugabyte-1 bash -c 'ysqlsh -h $(hostname) -U yugabyte -X -q -v ON_ERROR_STOP=0' ; }

echo "DROP TABLE IF EXISTS lp; CREATE TABLE lp(id int PRIMARY KEY, v int) SPLIT INTO 3 TABLETS;
INSERT INTO lp SELECT g, 0 FROM generate_series(1,1001) g;" | Q

( printf '%s\n' "\\timing on" "BEGIN ISOLATION LEVEL $MODE;" "SELECT count(*), sum(v) FROM lp;" "SELECT pg_sleep(6);" "COMMIT;" | Q | sed 's/^/A: /' ) &
sleep 1
echo "SELECT locktype, mode, granted, count(*) FROM pg_locks WHERE relation = 'lp'::regclass OR locktype NOT IN ('relation','virtualxid') GROUP BY 1,2,3;" | Q | sed 's/^/C: /'
sleep 1
printf '%s\n' "\\timing on" "SET statement_timeout = 3000;" "UPDATE lp SET v = v + 1 WHERE id IN (7, 500, 999);" | Q 2>&1 | sed 's/^/B: /'
wait
