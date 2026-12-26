#!/usr/bin/env bash
# Builds and tests the SDK, installs it into a throwaway local Maven
# repository, then builds a separate program (consumer/) that depends on the
# installed artifact and resolves Jackson transitively, and runs it and
# a loopback server.
set -euo pipefail
cd "$(dirname "$0")/.."
MVN=${MVN:-mvn}
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
REPO="-Dmaven.repo.local=$WORK/m2"

echo "== build, test and install the SDK"
"$MVN" -B -q "$REPO" install
"$MVN" -B -q "$REPO" dependency:build-classpath -Dmdep.outputFile="$WORK/sdk-test.cp"

echo "== build the consumer against the installed artifact"
"$MVN" -B -q "$REPO" -f consumer/pom.xml package dependency:build-classpath -Dmdep.outputFile="$WORK/consumer.cp"
CP=$(cat "$WORK/consumer.cp")
case "$CP" in *"/dev/heaven/heaven-sdk/0.11.1/heaven-sdk-0.11.1.jar"*) ;; *) echo "the consumer did not resolve the installed SDK: $CP"; exit 1 ;; esac
case "$CP" in *"jackson-databind-2.18.12.jar"*) ;; *) echo "the consumer did not resolve Jackson transitively: $CP"; exit 1 ;; esac

java -cp "consumer/target/classes:$CP" example.Main
echo "consumer check: ok"
