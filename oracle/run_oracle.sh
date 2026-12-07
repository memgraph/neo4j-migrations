#!/bin/bash
# run_oracle.sh [--done m1,s2,s3] [--no-seq] [--record-seq] [scenario ...]
# Expected: upstream CLI on Neo4j (or scenarios/<s>/expected.yaml). Actual: fork CLI on Memgraph. Then compare.py
# and the unchanged-Neo4j-path sequence (§7). Exit 0 only when the red set equals expected_red.yaml and the
# sequence is unchanged. --record-seq rewrites unchanged/neo4j_seq.expected with the upstream CLI first.
# Env: MEMGRAPH (binary), NEO4J_IMAGE, UP_CLI, FORK_CLI (CLI dirs; FORK_CLI default: unzip of this tree's cli
# build), JAVA_HOME, PY, OUT (results dir, default oracle/out). Memgraph inherits MEMGRAPH_ENTERPRISE_LICENSE and
# MEMGRAPH_ORGANIZATION_NAME as it reads them itself: set = Enterprise; for Community run under `env -u` for both.
# The edition of each run is written to OUT/edition.
set -u
ORACLE=$(cd "$(dirname "$0")" && pwd); SRC=$(dirname "$ORACLE"); F1=$(dirname "$SRC")
MEMGRAPH=${MEMGRAPH:-$HOME/work/memgraph/build/memgraph}
NEO4J_IMAGE=${NEO4J_IMAGE:-neo4j:2026.10.2-enterprise}
UP_CLI=${UP_CLI:-$(ls -d "$F1"/cli_up/neo4j-migrations-*)}
export JAVA_HOME=${JAVA_HOME:-$F1/tools/jdk25}
PY=${PY:-$HOME/work/memgraph/.venv/bin/python3}
OUT=${OUT:-$ORACLE/out}
DONE=""; SEQ=1; RECORD=0; NAMES=()
while [ $# -gt 0 ]; do
  case "$1" in --done) DONE=$2; shift 2 ;; --no-seq) SEQ=0; shift ;; --record-seq) RECORD=1; shift ;; *) NAMES+=("$1"); shift ;; esac
done
[ ${#NAMES[@]} -eq 0 ] && NAMES=($(cd "$ORACLE/scenarios" && ls -d */ | tr -d /))

rm -rf "$OUT"; mkdir -p "$OUT"/{neo4j,memgraph,work,cls}
if [ -z "${FORK_CLI:-}" ]; then
  zip=$(ls "$SRC"/neo4j-migrations-cli/target/neo4j-migrations-*.zip 2>/dev/null | head -1)
  [ -n "$zip" ] || { echo "no fork CLI build: run mvn install for core + cli, or set FORK_CLI"; exit 2; }
  unzip -q "$zip" -d "$OUT/cli_fork"; FORK_CLI=$(ls -d "$OUT"/cli_fork/neo4j-migrations-*)
fi
"$JAVA_HOME/bin/javac" -d "$OUT/cls/up" -cp "$UP_CLI/lib/*" "$ORACLE/Checksum.java" || exit 2
"$JAVA_HOME/bin/javac" -d "$OUT/cls/fork" -cp "$FORK_CLI/lib/*" "$ORACLE/Checksum.java" || exit 2

free_port() { "$PY" -c "import socket;s=socket.socket();s.bind(('',0));print(s.getsockname()[1])"; }
NEO_NAME="migrations-oracle-$$"; NEO_PORT=$(free_port); MG_PID=""; MG_DIR="$OUT/mgdata"

stop_memgraph() {
  [ -n "$MG_PID" ] || return 0
  kill "$MG_PID" 2>/dev/null
  for _ in $(seq 40); do kill -0 "$MG_PID" 2>/dev/null || break; sleep 0.25; done
  kill -0 "$MG_PID" 2>/dev/null && kill -9 "$MG_PID"
  wait "$MG_PID" 2>/dev/null; MG_PID=""; rm -rf "$MG_DIR"
}
cleanup() { stop_memgraph; docker rm -f "$NEO_NAME" >/dev/null 2>&1; rm -rf "$OUT/work"; }
trap cleanup EXIT; trap 'exit 130' INT TERM

# Reads only the is_valid row of SHOW LICENSE INFO; never prints the key or the organization name.
check_edition() {
  local v; v=$("$PY" -I -c "import neo4j
with neo4j.GraphDatabase.driver('bolt://localhost:$MG_PORT', auth=None) as d, d.session() as s:
    print(next(str(r['value']) for r in s.run('SHOW LICENSE INFO') if r['license info'] == 'is_valid'))")
  case "$v" in True) echo enterprise ;; False) echo community ;; *) echo "unknown ($v)" ;; esac >> "$OUT/edition"
}
start_memgraph() {
  MG_PORT=$(free_port); local mon met; mon=$(free_port); met=$(free_port); rm -rf "$MG_DIR"
  (cd "$(dirname "$MEMGRAPH")/.." && exec "$MEMGRAPH" --bolt-port "$MG_PORT" --monitoring-port "$mon" \
    --metrics-port "$met" --data-directory "$MG_DIR" --storage-properties-on-edges=true \
    --storage-wal-enabled=false --storage-snapshot-on-exit=false --data-recovery-on-startup=false \
    --log-level=WARNING --query-callable-mappings-path=config/mappings.json \
    --query-modules-directory=build/query_modules,query_modules) > "$OUT/memgraph.log" 2>&1 &
  MG_PID=$!
  for _ in $(seq 60); do
    "$PY" -c "import socket;socket.create_connection(('localhost',$MG_PORT),1)" 2>/dev/null && { check_edition; return 0; }
    kill -0 "$MG_PID" 2>/dev/null || break; sleep 0.25
  done
  echo "memgraph did not start"; tail -5 "$OUT/memgraph.log"; exit 2
}

docker run --rm -d --name "$NEO_NAME" -p "$NEO_PORT:7687" -e NEO4J_AUTH=none \
  -e NEO4J_ACCEPT_LICENSE_AGREEMENT=eval "$NEO4J_IMAGE" >/dev/null || exit 2
for _ in $(seq 90); do docker logs "$NEO_NAME" 2>&1 | grep -q "Started." && break; sleep 2; done
reset_neo4j() { "$PY" -I "$ORACLE/reset_neo4j.py" "$NEO_PORT" || exit 2; }

for s in "${NAMES[@]}"; do
  d="$ORACLE/scenarios/$s"
  if [ ! -f "$d/expected.yaml" ]; then
    reset_neo4j
    "$PY" -I "$ORACLE/side.py" neo4j "$NEO_PORT" "$UP_CLI" "$OUT/cls/up" "$d" "$OUT/work/$s.neo4j" \
      "$OUT/neo4j/$s.json" || echo "side neo4j failed: $s"
  fi
  start_memgraph
  "$PY" -I "$ORACLE/side.py" memgraph "$MG_PORT" "$FORK_CLI" "$OUT/cls/fork" "$d" "$OUT/work/$s.memgraph" \
    "$OUT/memgraph/$s.json" || echo "side memgraph failed: $s"
  stop_memgraph
done

"$PY" -I "$ORACLE/compare.py" "$OUT" --done "$DONE" "${NAMES[@]}"; rc=$?
echo "memgraph edition: $(sort -u "$OUT/edition" | tr '\n' ' ')"
if [ "$SEQ" = 1 ]; then
  if [ "$RECORD" = 1 ]; then
    reset_neo4j
    "$ORACLE/unchanged/neo4j_seq.sh" "$UP_CLI" "$NEO_PORT" "$OUT/work/seq" > "$ORACLE/unchanged/neo4j_seq.expected"
  fi
  reset_neo4j
  "$ORACLE/unchanged/neo4j_seq.sh" "$FORK_CLI" "$NEO_PORT" "$OUT/work/seq" > "$OUT/neo4j_seq.actual"
  if diff "$ORACLE/unchanged/neo4j_seq.expected" "$OUT/neo4j_seq.actual" > "$OUT/neo4j_seq.diff"; then
    echo "neo4j sequence unchanged"
  else
    echo "NEO4J SEQUENCE CHANGED: $OUT/neo4j_seq.diff"; head -5 "$OUT/neo4j_seq.diff"; rc=1
  fi
fi
exit $rc
