#!/usr/bin/env bash
# Installs the SDK into a throwaway Maven repository and runs
# scripts/LiveEdges.java with the installed artifact against a disposable
# deployment with real sandboxes: HEAVEN_TEST_ORIGIN and HEAVEN_API_KEY, and
# HEAVEN_TEST_CA for its certificate when Java does not trust it. It makes
# sandboxes and spends the project's credit, so never point it at
# production. HEAVEN_TEST_SIZE picks the size (small). Arguments run only
# the cases whose names contain one of them, such as folders. One case fills
# the deployment with sandboxes of that size, so give it one of its own.
# The argument older-site runs only the case for a site without queue
# deadlines and fork labels. In this repository the Java examples of the
# SDK page are built and run too (HEAVEN_TEST_DOCS).
set -euo pipefail
cd "$(dirname "$0")/.."
: "${HEAVEN_TEST_ORIGIN:?set HEAVEN_TEST_ORIGIN}" "${HEAVEN_API_KEY:?set HEAVEN_API_KEY}"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

# Seed only dependencies. Never resolve the SDK from an earlier build.
CACHE=${RUNTIME_MAVEN_CACHE:-$HOME/.m2/repository}
mkdir -p "$WORK/m2"
if [ -d "$CACHE" ]; then
  (cd "$CACHE" && tar --exclude=./dev/heaven/heaven-sdk -cf - .) | tar -C "$WORK/m2" -xf -
fi
mvn_() { mvn -B -q -o "-Dmaven.repo.local=$WORK/m2" "$@" || mvn -B -q "-Dmaven.repo.local=$WORK/m2" "$@"; }
mvn_ -Dmaven.test.skip=true install
mvn_ -f consumer/pom.xml dependency:build-classpath "-Dmdep.outputFile=$WORK/classpath"
CP=$(cat "$WORK/classpath")
VERSION=$(sed -n 's/.*String VERSION = "\(.*\)";/\1/p' src/main/java/dev/heaven/sdk/Heaven.java)
case ":$CP:" in
  *":$WORK/m2/dev/heaven/heaven-sdk/$VERSION/heaven-sdk-$VERSION.jar:"*) ;;
  *) echo "live-edges.sh: the installed SDK is not on the classpath: $CP" >&2; exit 1 ;;
esac

JAVA=(java)
if [ -n "${HEAVEN_TEST_CA:-}" ]; then
  keytool -importcert -noprompt -alias heaven-test -file "$HEAVEN_TEST_CA" -keystore "$WORK/trust.p12" \
    -storetype PKCS12 -storepass changeit >/dev/null
  JAVA+=("-Djavax.net.ssl.trustStore=$WORK/trust.p12" -Djavax.net.ssl.trustStorePassword=changeit)
fi
docs=../../web/apps/docs/sandboxes/interfaces/sdks.md
if [ -z "${HEAVEN_TEST_DOCS:-}" ] && [ -f "$docs" ]; then
  export HEAVEN_TEST_DOCS=$PWD/$docs
fi
"${JAVA[@]}" -cp "$CP" scripts/LiveEdges.java "$@"
