#!/bin/bash
# run.sh ZIP IMAGE [docker run args...] — smoke test of a Linux CLI zip inside IMAGE against Memgraph.
# Starts Memgraph (plain and TLS-only, throwaway CA) on a private network, runs inside.sh in IMAGE, then checks
# the database state. Needs docker, openssl, keytool (JAVA_HOME) and MEMGRAPH_IMAGE.
set -u
ZIP=$(realpath "$1"); IMAGE=$2; shift 2
HERE=$(cd "$(dirname "$0")" && pwd)
W=$(mktemp -d); NET="smoke-$$"; MG="mg-$$"; MGTLS="mgtls-$$"
cleanup() { docker rm -f "$MG" "$MGTLS" >/dev/null 2>&1; docker network rm "$NET" >/dev/null 2>&1; rm -rf "$W"; }
trap cleanup EXIT

openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=smoke-ca" -keyout "$W/ca.key" -out "$W/ca.crt" 2>/dev/null
openssl req -newkey rsa:2048 -nodes -subj "/CN=mgtls" -keyout "$W/server.key" -out "$W/server.csr" 2>/dev/null
printf 'subjectAltName=DNS:mgtls\n' > "$W/san.ext"
openssl x509 -req -in "$W/server.csr" -CA "$W/ca.crt" -CAkey "$W/ca.key" -CAcreateserial -days 2 \
  -extfile "$W/san.ext" -out "$W/server.crt" 2>/dev/null
"${JAVA_HOME:?}/bin/keytool" -importcert -noprompt -alias smoke-ca -file "$W/ca.crt" -keystore "$W/trust.p12" \
  -storetype PKCS12 -storepass changeit >/dev/null
chmod 755 "$W"; chmod 644 "$W"/*

docker network create "$NET" >/dev/null
docker run -d --name "$MG" --network "$NET" --network-alias mg "${MEMGRAPH_IMAGE:?}" \
  --storage-properties-on-edges=true --log-level=WARNING >/dev/null
docker run -d --name "$MGTLS" --network "$NET" --network-alias mgtls -v "$W:/certs:ro" "$MEMGRAPH_IMAGE" \
  --storage-properties-on-edges=true --log-level=WARNING \
  --bolt-cert-file=/certs/server.crt --bolt-key-file=/certs/server.key >/dev/null
q() { echo "$1" | docker exec -i "$MG" mgconsole --output-format=csv 2>&1 | tail -n +2 | tr -d '"' | tr '\n' ' ' | sed 's/ $//'; }
for _ in $(seq 60); do [ "$(q 'RETURN 1;')" = 1 ] && break; sleep 1; done
tls_up() { echo "RETURN 1;" | docker exec -i "$MGTLS" mgconsole --use-ssl=true >/dev/null 2>&1; }
for _ in $(seq 60); do tls_up && break; sleep 1; done
tls_up || { echo "FAIL TLS server did not start"; docker logs "$MGTLS" 2>&1 | tail -5; exit 1; }

FAILS=0
docker run --rm --network "$NET" "$@" -v "$ZIP:/dist/cli.zip:ro" -v "$HERE:/smoke:ro" -v "$W/trust.p12:/certs/trust.p12:ro" \
  "$IMAGE" bash /smoke/inside.sh || FAILS=$((FAILS+1))

check() { if [ "$2" = "$3" ]; then echo "PASS $1"; else echo "FAIL $1: got [$2] want [$3]"; FAILS=$((FAILS+1)); fi; }
check "db: failed migration's index reverted" "$(q 'SHOW INDEX INFO;' | tr ' ' '\n' | grep -c City)" 0
check "db: Person nodes" "$(q 'MATCH (n:Person) RETURN count(n);')" 2
check "db: non-ASCII value" "$(q 'MATCH (n:Person {id: 2}) RETURN n.name;')" "ä"
check "db: history entries" "$(q "MATCH (m:__Neo4jMigration) WHERE m.version <> 'BASELINE' RETURN count(m);")" 3
check "db: no Guarded node" "$(q 'MATCH (n:Guarded) RETURN count(n);')" 0
check "db: no lock left" "$(q 'MATCH (l:__Neo4jMigrationsLock) RETURN count(l);')" 0
echo "failures: $FAILS"
exit $((FAILS > 0))
