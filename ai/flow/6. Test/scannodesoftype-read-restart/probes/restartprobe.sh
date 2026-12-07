#!/usr/bin/env bash
# Usage: restartprobe.sh <tablets> "<BEGIN clause>"
#   e.g. restartprobe.sh 3 "BEGIN"   |   restartprobe.sh 3 "BEGIN ISOLATION LEVEL SERIALIZABLE, READ ONLY, DEFERRABLE"
# Deterministic interleave: cursor FETCH 100 -> committed write from another connection (dblink) -> FETCH rest.
set -u
TABLETS="$1"; BEGIN_SQL="$2"; WHERE="${3:-id % 97 = 0}"
Q() { docker exec -i docker-yugabyte-1 bash -c 'ysqlsh -h $(hostname) -U yugabyte -X -q 2>&1' | grep -v -e 'beta feature' -e 'HINT'; }

echo "DROP TABLE IF EXISTS rp; CREATE TABLE rp(id int PRIMARY KEY, v int) SPLIT INTO $TABLETS TABLETS;
INSERT INTO rp SELECT g, 0 FROM generate_series(1,200001) g;" | Q

cat <<SQL | Q
$BEGIN_SQL;
SHOW transaction_isolation;
DECLARE c CURSOR FOR SELECT id, v FROM rp;
FETCH 100 FROM c \\g /dev/null
SELECT dblink_exec('host=' || host(inet_server_addr()) || ' user=yugabyte dbname=yugabyte',
                   'UPDATE rp SET v = v + 1 WHERE $WHERE') AS writer;
\\set VERBOSITY verbose
FETCH 1 FROM c;
FETCH ALL FROM c \\g /dev/null
SELECT 'scan completed' AS result;
COMMIT;
SQL
