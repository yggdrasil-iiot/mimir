#!/usr/bin/env bash
# P2 regression gate for MI-01 and the Mimir side of MI-02.
#
#   MI-01  derive the fixed OPC UA model twice, compare, validate against Bifrost's pinned definition
#          schema, then run Bifrost's `gates schema` CLI (built at a pinned commit) to promote the
#          faithful definition and refuse a required-type change with zero promotions.
#   MI-02  pinned inputManifest/snapshot/bundle/profile; the source SHA-256 is recomputed and compared;
#          a source-only control stops the step with zero hand-offs and no re-pinning.
#
# Bifrost is checked out at BIFROST_COMMIT into BIFROST_DIR (default build/p2/bifrost, a throwaway
# clone). No Bifrost code is linked into Mimir: the jar runs as a separate process.
#
#   bash scripts/run-p2-regression-gate.sh            # expect: [GATE] PASS run-p2-regression-gate.sh
#   BIFROST_DIR=/path/to/clone bash scripts/run-p2-regression-gate.sh
#   BIFROST_COMMIT=<full sha> bash scripts/run-p2-regression-gate.sh   # another Bifrost commit, e.g. an integration lock
#
# Exit codes: 0 PASS, 1 FAIL, 3 BLOCKED (a prerequisite is missing; never reported as PASS).
set -euo pipefail
cd "$(dirname "$0")/.."

BIFROST_REPO="${BIFROST_REPO:-https://github.com/yggdrasil-iiot/bifrost.git}"
BIFROST_COMMIT="${BIFROST_COMMIT:-80ff838202fa2a7d07e44ee8dc066420cf35c5db}"
BIFROST_DIR="${BIFROST_DIR:-build/p2/bifrost}"
SCHEMA_PATH="core/src/main/resources/schema/definition.schema.json"
PY="${PYTHON:-python3}"
EXPECTED_TESTS=12   # Mi01DefinitionRegressionTest 5 + Mi02PinnedDocumentsTest 7

fail()    { echo "[GATE] FAIL: $*"; exit 1; }
blocked() { echo "[GATE] BLOCKED: $*"; exit 3; }

# A Python that cannot run (for example the Windows "python3" app alias, which prints "Python" and
# exits non-zero) is a missing prerequisite, not a digest mismatch in step 3.
if [ -z "${PYTHON:-}" ] && ! python3 -c "import sys" >/dev/null 2>&1 && python -c "import sys" >/dev/null 2>&1; then
  PY=python
fi
$PY -c "import hashlib, json, sys; sys.exit(0 if sys.version_info >= (3, 8) else 1)" >/dev/null 2>&1 \
  || blocked "no working Python 3.8+ as '$PY' (set PYTHON)"

echo "[GATE] step 0: Bifrost at $BIFROST_COMMIT"
if [ ! -d "$BIFROST_DIR/.git" ]; then
  mkdir -p "$(dirname "$BIFROST_DIR")"
  git clone -q "$BIFROST_REPO" "$BIFROST_DIR" || blocked "cannot clone $BIFROST_REPO"
fi
git -C "$BIFROST_DIR" -c advice.detachedHead=false checkout -q "$BIFROST_COMMIT" \
  || blocked "commit $BIFROST_COMMIT not available in $BIFROST_DIR"
[ "$(git -C "$BIFROST_DIR" rev-parse HEAD)" = "$BIFROST_COMMIT" ] || fail "Bifrost HEAD is not $BIFROST_COMMIT"
GATES_JAR="$BIFROST_DIR/gates/target/bifrost-gates.jar"
if [ ! -f "$GATES_JAR" ]; then
  ( cd "$BIFROST_DIR" && mvn -B -ntp -q -pl gates -am package -DskipTests ) || blocked "Bifrost gates jar build failed"
fi
[ -f "$GATES_JAR" ] || blocked "$GATES_JAR missing after build"
JAR_SHA="$(sha256sum "$GATES_JAR" | awk '{print $1}')"
echo "[GATE] bifrost commit=$BIFROST_COMMIT gates.jar sha256=$JAR_SHA"

echo "[GATE] step 1: pinned schema copy equals the Bifrost blob byte for byte"
PIN_SHA="$(sed -n 's/.*"sha256": *"\([0-9a-f]\{64\}\)".*/\1/p' fixtures/p2/mi01/bifrost-definition.schema.pin.json)"
BLOB_SHA="$(git -C "$BIFROST_DIR" cat-file -p "$BIFROST_COMMIT:$SCHEMA_PATH" | sha256sum | awk '{print $1}')"
COPY_SHA="$(sha256sum fixtures/p2/mi01/bifrost-definition.schema.json | awk '{print $1}')"
[ -n "$PIN_SHA" ] || fail "no sha256 in the schema pin file"
[ "$PIN_SHA" = "$BLOB_SHA" ] || fail "pin $PIN_SHA != Bifrost blob $BLOB_SHA"
[ "$COPY_SHA" = "$BLOB_SHA" ] || fail "copy $COPY_SHA != Bifrost blob $BLOB_SHA"
echo "[GATE] schema sha256=$BLOB_SHA (pin, copy, blob agree)"

echo "[GATE] step 2: MI-01 and MI-02 tests with the Bifrost gate"
mkdir -p build
rm -f target/surefire-reports/TEST-yggdrasil.mimir.p2.*.xml
GATES_JAR_ABS="$(cd "$(dirname "$GATES_JAR")" && pwd)/$(basename "$GATES_JAR")"
command -v cygpath >/dev/null 2>&1 && GATES_JAR_ABS="$(cygpath -m "$GATES_JAR_ABS")"
mvn -B -ntp test -Dtest='Mi01DefinitionRegressionTest,Mi02PinnedDocumentsTest' \
  -Dbifrost.gates.jar="$GATES_JAR_ABS" -Dbifrost.gates.jar.sha256="$JAR_SHA" | tee build/p2-mvn.log \
  || fail "mvn test failed"
tests=0; skipped=0; failures=0; errors=0
for f in target/surefire-reports/TEST-yggdrasil.mimir.p2.*.xml; do
  [ -f "$f" ] || fail "no surefire report for the P2 tests"
  head="$(grep -m1 '<testsuite' "$f")"
  attr() { printf '%s' "$head" | sed -n "s/.* $1=\"\([0-9]*\)\".*/\1/p"; }
  tests=$((tests + $(attr tests))); skipped=$((skipped + $(attr skipped)))
  failures=$((failures + $(attr failures))); errors=$((errors + $(attr errors)))
done
echo "[GATE] tests=$tests skipped=$skipped failures=$failures errors=$errors"
[ "$skipped" -eq 0 ] || fail "$skipped test(s) skipped; a skip is not a pass"
[ "$failures" -eq 0 ] && [ "$errors" -eq 0 ] || fail "test failures"
[ "$tests" -eq "$EXPECTED_TESTS" ] || fail "expected $EXPECTED_TESTS tests, ran $tests"
for mode in FORWARD BACKWARD FULL; do
  grep -q "\[MI-01\] mode=$mode .*typeChange exit=1 promoted=0" build/p2-mvn.log \
    || fail "no MI-01 refusal evidence for mode $mode"
done

echo "[GATE] step 3: MI-02 handoff files, independent digest and SHA256SUMS"
( cd fixtures/p2/mi02/handoff && sha256sum -c --quiet SHA256SUMS ) || fail "SHA256SUMS does not match the handoff files"
$PY scripts/interpretation_digest.py check fixtures/p2/mi02/handoff/valid || fail "valid set: digest mismatch"
$PY scripts/interpretation_digest.py check fixtures/p2/mi02/handoff/ref-broken || fail "ref-broken set: each document must carry a correct digest"
if $PY scripts/interpretation_digest.py check fixtures/p2/mi02/handoff/body-tampered; then
  fail "body-tampered set: the stale snapshot digest was not detected"
fi
SRC_SHA="$(sha256sum fixtures/ignition/8.3.10/dev-1/export.json | awk '{print $1}')"
grep -q "\"sha256\" : \"$SRC_SHA\"" fixtures/p2/mi02/input-manifest.json || fail "source sha256 $SRC_SHA is not the pinned inputManifest"
echo "[GATE] source sha256=$SRC_SHA matches the pinned inputManifest"

echo ""
echo "[GATE] PASS run-p2-regression-gate.sh"
