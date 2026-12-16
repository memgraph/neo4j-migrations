#!/bin/bash
# inside.sh — runs in the target image (run.sh): extracts /dist/cli.zip with the plain unzip tool and runs the CLI
# against mg (plain) and mgtls (TLS, CA in /certs/trust.p12). One PASS/FAIL line per case.
set -u
export DEBIAN_FRONTEND=noninteractive
{ apt-get update -qq && apt-get install -y -qq unzip; } >/dev/null 2>&1 || { echo "FAIL install unzip"; exit 1; }
mkdir -p /opt/cli && cd /opt/cli && unzip -q /dist/cli.zip || { echo "FAIL unzip"; exit 1; }
CLI=$(ls -d /opt/cli/*/bin/neo4j-migrations)
FAILS=0
expect() {
  local want=$1 name=$2; shift 2
  "$@" > /tmp/out 2>&1; local rc=$?
  if { [ "$want" = nonzero ] && [ $rc -ne 0 ]; } || [ "$want" = "$rc" ]; then echo "PASS $name"; else
    echo "FAIL $name: exit $rc, want $want"; tail -3 /tmp/out | cut -c1-200; FAILS=$((FAILS+1)); fi
}
expect 0 "extracted binary is executable" test -x "$CLI"
expect 0 "version" "$CLI" -V
PLAIN=(-a bolt://mg:7687 -u x -p x)
BASE=(--location file:/smoke/base)
expect 0 "migrate" "$CLI" "${PLAIN[@]}" "${BASE[@]}" migrate
expect 0 "migrate again" "$CLI" "${PLAIN[@]}" "${BASE[@]}" migrate
expect 0 "validate" "$CLI" "${PLAIN[@]}" "${BASE[@]}" validate
expect 0 "info" "$CLI" "${PLAIN[@]}" "${BASE[@]}" info
expect 1 "failing schema script" "$CLI" "${PLAIN[@]}" "${BASE[@]}" --location file:/smoke/failing migrate
expect 1 "version precondition" "$CLI" "${PLAIN[@]}" "${BASE[@]}" --location file:/smoke/guarded migrate
TLS=(-a bolt+s://mgtls:7687 -u x -p x)
expect nonzero "TLS without the CA" "$CLI" "${TLS[@]}" "${BASE[@]}" info
TRUST=(-Djavax.net.ssl.trustStore=/certs/trust.p12 -Djavax.net.ssl.trustStorePassword=changeit)
# The JVM launcher script reads JVM options from JAVA_OPTS; the native binary takes them as arguments.
if head -c 2 "$CLI" | grep -q "#!"; then
  JAVA_OPTS="${TRUST[*]}" expect 0 "TLS with the CA truststore" "$CLI" "${TLS[@]}" "${BASE[@]}" migrate
else
  expect 0 "TLS with the CA truststore" "$CLI" "${TRUST[@]}" "${TLS[@]}" "${BASE[@]}" migrate
fi
expect 0 "TLS, self-signed accepted (bolt+ssc)" "$CLI" -a bolt+ssc://mgtls:7687 -u x -p x "${BASE[@]}" info
echo "inside failures: $FAILS"
exit $((FAILS > 0))
