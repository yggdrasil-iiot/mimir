# P2 regression fixtures (MI-01, MI-02)

Every file here is pinned by SHA-256 and kept byte for byte (`fixtures/p2/** -text`). Consumers copy
files, never code. Tests: `src/test/java/yggdrasil/mimir/p2/`; gate: `scripts/run-p2-regression-gate.sh`.

## mi01: definition derivation and the Bifrost schema gate

| File | What it is |
|---|---|
| `mixer-type-browse.json` | The fixed OPC UA model: MixerType browse facts as Bifrost's embedded sim exposes them |
| `mixer-type-browse-rpm-int32.json` | Negative input: the same model with Rpm's data type changed (Double to Int32), version 1.1.0 |
| `expected-members.json` | Hand-written expected name, type, range and semanticId per member |
| `bifrost-definition.schema.json` | Byte copy of Bifrost's `core/src/main/resources/schema/definition.schema.json` |
| `bifrost-definition.schema.pin.json` | Its repository, commit and SHA-256 |

## mi02: pinned Ignition documents for the hand-off to Tyr

The normal source is `fixtures/ignition/8.3.10/dev-1/export.json`. `input-manifest.json` pins its
SHA-256 and size together with the inputs used to build the documents (`name`, `exportPath`,
`obtainedAt`, `productVersion`).

`handoff/` holds three snapshot, bundle and profile sets, written by `scripts/make-p2-fixtures.sh`:

| Set | Change | Expected from `checkPinned(snapshot, bundle, profile)` |
|---|---|---|
| `valid/` | none | accept |
| `body-tampered/` | snapshot `body.nativeNodes[0].nativeId` changed, digest kept | `digest.mismatch` |
| `ref-broken/` | bundle `body.artifacts[0].obtained.at` changed and the bundle digest recomputed; the snapshot's `bundleRef` still names the old digest | `pin.bundle-mismatch` |

`handoff/expected.json` states the same outcomes, and `handoff/SHA256SUMS` lists the SHA-256 of every
file in `handoff/` (check with `sha256sum -c SHA256SUMS` inside that directory).

The profile's `interpreter.implementationDigest` is the SHA-256 of the compiled interpreter class, so it
depends on the compiler. The pinned set was built with JDK 17. A different compiler changes that field
and every digest that covers it, but not the pinned files: the tests compare the rebuilt documents with
that field left out.

The generator refuses to run while `fixtures/p2/mi02` exists. To re-pin, delete the directory, run the
script, and review the diff. A changed source must never produce a new baseline by itself.
