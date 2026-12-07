#!/usr/bin/env bash
# Usage: idxprobe.sh <base tablets> <index tablets> "<BEGIN clause>"
# Real scanNodesOfType shape: SELECT ... WHERE type = ? via a hash index on (type), one type value.
set -u
BT="$1"; IT="$2"; BEGIN_SQL="$3"
Q() { docker exec -i docker-yugabyte-1 bash -c 'ysqlsh -h $(hostname) -U yugabyte -X -q 2>&1' | grep -v -e 'beta feature' -e 'HINT'; }

echo "DROP TABLE IF EXISTS ip; CREATE TABLE ip(id int PRIMARY KEY, type text NOT NULL, v int) SPLIT INTO $BT TABLETS;
CREATE INDEX ip_type ON ip(type) SPLIT INTO $IT TABLETS;
INSERT INTO ip SELECT g, CASE WHEN g % 2 = 0 THEN 'alarm' ELSE 'other' END, 0 FROM generate_series(1,200001) g;
ANALYZE ip;" | Q

cat <<SQL | Q
$BEGIN_SQL;
EXPLAIN (COSTS OFF) SELECT id, v FROM ip WHERE type = 'alarm';
DECLARE c CURSOR FOR SELECT id, v FROM ip WHERE type = 'alarm';
FETCH 100 FROM c \\g /dev/null
SELECT dblink_exec('host=' || host(inet_server_addr()) || ' user=yugabyte dbname=yugabyte',
                   'UPDATE ip SET v = v + 1 WHERE id % 97 = 0') AS writer;
FETCH ALL FROM c \\g /dev/null
SELECT 'scan completed' AS result;
COMMIT;
SQL
