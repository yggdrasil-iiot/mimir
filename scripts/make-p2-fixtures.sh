#!/usr/bin/env bash
# Writes the MI-02 pinned documents (fixtures/p2/mi02) from the normal Ignition source. Run by hand
# only. The generator refuses when fixtures/p2/mi02 exists: re-pinning means deleting the directory
# and reviewing the diff, so a changed source never produces a new baseline by itself.
#
#   bash scripts/make-p2-fixtures.sh
set -euo pipefail
cd "$(dirname "$0")/.."

# The profile's implementationDigest is the SHA-256 of the compiled interpreter class, so it depends
# on the compiler. Build with JDK 17 (the CI toolchain) before pinning.
mvn -B -ntp -q test-compile dependency:build-classpath -Dmdep.outputFile=target/p2-classpath.txt
SEP=":"; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) SEP=";" ;; esac
java -cp "target/test-classes${SEP}target/classes${SEP}$(cat target/p2-classpath.txt)" yggdrasil.mimir.p2.P2Fixtures
