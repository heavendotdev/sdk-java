#!/usr/bin/env bash
# Builds and tests the SDK, installs it into a throwaway local Maven
# repository, then builds a separate program (consumer/) that depends on the
# installed artifact and resolves Jackson transitively, and runs it and
# examples/LegacyComputers.java against a stand-in lobby on a loopback port.
# Nothing leaves the machine but Maven's downloads; no key is used.
#
#   sdk/java/scripts/check-consumer.sh        (MVN=/path/to/mvn to choose Maven)
set -euo pipefail
cd "$(dirname "$0")/.."
MVN=${MVN:-mvn}
WORK=$(mktemp -d)
LOBBY_PID=
cleanup() {
  exec 3>&- 2>/dev/null || true
  if [ -n "$LOBBY_PID" ]; then kill "$LOBBY_PID" 2>/dev/null || true; fi
  rm -rf "$WORK"
}
trap cleanup EXIT
REPO="-Dmaven.repo.local=$WORK/m2"

echo "== build, test and install the SDK"
"$MVN" -B -q "$REPO" install
"$MVN" -B -q "$REPO" dependency:build-classpath -Dmdep.outputFile="$WORK/sdk-test.cp"

echo "== build the consumer against the installed artifact"
"$MVN" -B -q "$REPO" -f consumer/pom.xml package dependency:build-classpath -Dmdep.outputFile="$WORK/consumer.cp"
CP=$(cat "$WORK/consumer.cp")
case "$CP" in *"/dev/heaven/heaven-sdk/0.7.0/heaven-sdk-0.7.0.jar"*) ;; *) echo "the consumer did not resolve the installed SDK: $CP"; exit 1 ;; esac
case "$CP" in *"jackson-databind-2.18.12.jar"*) ;; *) echo "the consumer did not resolve Jackson transitively: $CP"; exit 1 ;; esac

echo "== start a stand-in lobby"
mkfifo "$WORK/stdin"
java -cp "target/test-classes:target/classes:$(cat "$WORK/sdk-test.cp")" dev.heaven.sdk.Lobby <"$WORK/stdin" >"$WORK/lobby.out" 2>"$WORK/lobby.err" &
LOBBY_PID=$!
exec 3>"$WORK/stdin"
for _ in $(seq 100); do [ -s "$WORK/lobby.out" ] && break; sleep 0.1; done
URL=$(head -n1 "$WORK/lobby.out")
case "$URL" in http://127.0.0.1:*) ;; *) echo "the lobby did not start"; cat "$WORK/lobby.err"; exit 1 ;; esac

echo "== run the consumer"
java -cp "consumer/target/classes:$CP" example.Main "$URL"

echo "== run examples/LegacyComputers.java from source against the installed jar"
HEAVEN_API_KEY=heaven1-dummy-key java -cp "$CP" examples/LegacyComputers.java quickstart-box --pool web --base-url "$URL"

exec 3>&-
wait "$LOBBY_PID" || true
LOBBY_PID=
cat "$WORK/lobby.err"
echo "consumer check: ok"
