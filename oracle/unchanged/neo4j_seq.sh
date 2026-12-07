#!/bin/bash
# neo4j_seq.sh <cli dir> <neo4j bolt port> <work dir>: the F1 command sequence on an empty Neo4j (plan §7).
# Output must equal neo4j_seq.expected (recorded with the upstream CLI): the fork leaves the Neo4j path unchanged.
D=$(cd "$(dirname "$0")" && pwd); CLI=$1; PORT=$2; W=$3
rm -rf "$W"; cp -r "$D/project" "$W"
s() {
  echo "-- $*: $(timeout 90 "$CLI/bin/neo4j-migrations" -a "bolt://localhost:$PORT" -u neo4j -p x \
    --location "file://$W" "$@" 2>&1 | grep -vE '^\s*at |^\+|^$|^\| |Suppressed' \
    | sed -E 's/\[[0-9]{4}-[^]]*\] //g; s/PT[0-9.]+S/PT<d>S/g' | tr '\n' ' ' | cut -c1-300)"
}
s migrate; s delete 002; s validate; s repair; s validate; s clean all
# Failing callbacks: schema + write in one callback, then a database error.
printf 'CREATE INDEX cb_idx IF NOT EXISTS FOR (n:Cb) ON (n.p);\nMERGE (:Cb {p: 1});\n' > "$W/afterMigrate.cypher"; s migrate
printf 'CALL no.such_proc();\n' > "$W/afterMigrate.cypher"; s migrate
