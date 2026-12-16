package yggdrasil.mimir.p2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import yggdrasil.mimir.ignition.IgnitionDocuments;
import yggdrasil.mimir.interpretation.ContractViolation;
import yggdrasil.mimir.interpretation.InterpretationContract;
import yggdrasil.mimir.interpretation.InterpretationDigest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MI-02, Mimir side: the inputManifest and the snapshot, bundle and profile built from the normal source are
 * pinned in {@code fixtures/p2/mi02}. The SHA-256 of the source bytes is computed here with the JDK and
 * compared with the pin. A control that changes only the source stops the step: nothing is regenerated, the
 * pinned files keep their bytes, and nothing is handed to Tyr.
 *
 * <p>The hand-off step below is this test's model of the Mimir-to-Tyr seam. No product code hands documents to
 * Tyr today; the step only decides what would be copied to Tyr's inbox.
 */
class Mi02PinnedDocumentsTest {

    static final ObjectMapper M = new ObjectMapper();
    static final Path VALID = P2Fixtures.HANDOFF.resolve("valid");

    static final class StepStopped extends RuntimeException {
        final String code;

        StepStopped(String code, String detail) {
            super(code + ": " + detail);
            this.code = code;
        }
    }

    /**
     * Verify the source against the pinned inputManifest, check the pinned documents against each other, and only
     * then copy them to {@code outbox} (Tyr's inbox). Any failure stops before the first copy. This step never builds
     * documents and never writes under {@code fixtures/}.
     */
    static List<Path> handOff(byte[] source, Path docs, Path outbox) throws IOException {
        JsonNode pin = M.readTree(Files.readAllBytes(P2Fixtures.INPUT_MANIFEST));
        String actual = P2Fixtures.sha256(source);
        if (!actual.equals(pin.get("sha256").asText())) {
            throw new StepStopped("source.sha256-mismatch", "source " + actual + " != pinned " + pin.get("sha256").asText());
        }
        if (source.length != pin.get("sizeBytes").asLong()) {
            throw new StepStopped("source.size-mismatch", source.length + " != " + pin.get("sizeBytes").asLong());
        }
        JsonNode snapshot = load(docs.resolve("interpretation-snapshot.json"));
        JsonNode bundle = load(docs.resolve("source-bundle.json"));
        JsonNode profile = load(docs.resolve("interpretation-profile.json"));
        InterpretationContract.checkPinned(snapshot, bundle, profile);
        for (JsonNode p : snapshot.get("body").get("inputManifest")) {
            if (p.get("artifactId").asText().equals(pin.get("artifactId").asText()) && !p.get("sha256").asText().equals(actual)) {
                throw new StepStopped("snapshot.input-manifest-mismatch", p.get("sha256").asText());
            }
        }
        List<Path> handed = new ArrayList<>();
        Files.createDirectories(outbox);
        for (String f : P2Fixtures.DOCS) {
            handed.add(Files.copy(docs.resolve(f), outbox.resolve(f)));
        }
        return handed;
    }

    static JsonNode load(Path p) throws IOException {
        return InterpretationContract.parse(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
    }

    static byte[] source() throws IOException {
        return Files.readAllBytes(P2Fixtures.SOURCE);
    }

    /** SHA-256 of every file under fixtures/p2 plus the source, to show a step left them untouched. */
    static Map<String, String> pinnedState() throws IOException {
        Map<String, String> m = new TreeMap<>(P2Fixtures.sums(Path.of("fixtures/p2")));
        m.put("source", P2Fixtures.sha256(source()));
        return m;
    }

    static long count(Path dir) throws IOException {
        if (!Files.exists(dir)) return 0;
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void theSourceShaComputedHereMatchesThePinnedInputManifest() throws Exception {
        byte[] src = source();
        String sha = P2Fixtures.sha256(src);
        JsonNode pin = M.readTree(Files.readAllBytes(P2Fixtures.INPUT_MANIFEST));
        assertEquals(pin.get("sha256").asText(), sha);
        assertEquals(pin.get("sizeBytes").asLong(), src.length);
        assertEquals(P2Fixtures.SOURCE.toString().replace('\\', '/'), pin.get("source").asText());

        JsonNode manifest = load(VALID.resolve("interpretation-snapshot.json")).get("body").get("inputManifest");
        assertEquals(1, manifest.size());
        assertEquals("export", manifest.get(0).get("artifactId").asText());
        assertEquals(sha, manifest.get(0).get("sha256").asText());
        JsonNode artifact = load(VALID.resolve("source-bundle.json")).get("body").get("artifacts").get(0);
        assertEquals(sha, artifact.get("sha256").asText());
        assertEquals(src.length, artifact.get("sizeBytes").asLong());
    }

    @Test
    void thePinnedDocumentsAreWhatTheCurrentCodeBuildsFromTheSource() throws Exception {
        JsonNode pin = M.readTree(Files.readAllBytes(P2Fixtures.INPUT_MANIFEST));
        IgnitionDocuments.Set now = IgnitionDocuments.build(pin.get("name").asText(), source(),
                pin.get("exportPath").asText(), pin.get("obtainedAt").asText(), pin.get("productVersion").asText());
        assertEquals(load(VALID.resolve("source-bundle.json")), reparse(now.bundle()));

        // The profile's implementationDigest is the SHA-256 of the compiled interpreter class, so it moves with the
        // compiler. Compare everything else; the digests that cover it are checked by checkPinned on the pinned set.
        ObjectNode pinnedProfile = (ObjectNode) load(VALID.resolve("interpretation-profile.json"));
        ObjectNode builtProfile = (ObjectNode) reparse(now.profile());
        for (ObjectNode p : List.of(pinnedProfile, builtProfile)) {
            ((ObjectNode) p.get("body").get("interpreter")).remove("implementationDigest");
            p.remove("digest");
        }
        assertEquals(pinnedProfile, builtProfile);

        ObjectNode pinnedSnap = (ObjectNode) load(VALID.resolve("interpretation-snapshot.json"));
        ObjectNode builtSnap = (ObjectNode) reparse(now.snapshot());
        for (ObjectNode s : List.of(pinnedSnap, builtSnap)) {
            ((ObjectNode) s.get("body").get("profileRef")).remove("digest");
            s.remove("digest");
        }
        assertEquals(pinnedSnap, builtSnap);
    }

    static JsonNode reparse(ObjectNode n) throws Exception {
        return InterpretationContract.parse(M.writeValueAsString(n));
    }

    @Test
    void theNormalSourceHandsTheThreePinnedDocumentsToTyr(@TempDir Path tmp) throws Exception {
        Map<String, String> before = pinnedState();
        Path inbox = tmp.resolve("tyr-inbox");
        List<Path> handed = handOff(source(), VALID, inbox);
        assertEquals(3, handed.size());
        assertEquals(3, count(inbox));
        for (String f : P2Fixtures.DOCS) {
            assertArrayEquals(Files.readAllBytes(VALID.resolve(f)), Files.readAllBytes(inbox.resolve(f)), f);
        }
        assertEquals(before, pinnedState());
    }

    @Test
    void aControlThatChangesOnlyTheSourceStopsTheStepAndHandsNothingToTyr(@TempDir Path tmp) throws Exception {
        byte[] original = source();
        String text = new String(original, StandardCharsets.UTF_8);
        List<byte[]> controls = List.of(
                // the same JSON with one more trailing newline: a byte change, not a meaning change
                (text + "\n").getBytes(StandardCharsets.UTF_8),
                // one byte of content changed
                changeOneByte(original));
        Map<String, String> before = pinnedState();
        int i = 0;
        for (byte[] control : controls) {
            assertNotEquals(P2Fixtures.sha256(original), P2Fixtures.sha256(control), "the control did not change the source");
            Path inbox = tmp.resolve("tyr-inbox-" + i++);
            StepStopped stop = assertThrows(StepStopped.class, () -> handOff(control, VALID, inbox));
            assertEquals("source.sha256-mismatch", stop.code);
            assertEquals(0, count(inbox), "documents were handed to Tyr after a source mismatch");
            assertEquals(before, pinnedState(), "a source mismatch changed the pinned documents or the hash baseline");
        }
    }

    static byte[] changeOneByte(byte[] in) {
        byte[] out = Arrays.copyOf(in, in.length);
        String s = new String(in, StandardCharsets.UTF_8);
        int at = s.indexOf("\"name\"");
        assertTrue(at >= 0);
        int value = s.indexOf('"', s.indexOf(':', at) + 1) + 1; // first character of the first name value
        out[value] = (byte) (out[value] == 'X' ? 'Y' : 'X');
        return out;
    }

    @Test
    void eachHandoffVariantIsJudgedAsExpectedAndARefusedSetHandsNothing(@TempDir Path tmp) throws Exception {
        JsonNode expected = M.readTree(Files.readAllBytes(P2Fixtures.HANDOFF.resolve("expected.json"))).get("variants");
        assertEquals(P2Fixtures.VARIANTS.size(), expected.size());
        int refused = 0;
        for (String v : P2Fixtures.VARIANTS) {
            Path dir = P2Fixtures.HANDOFF.resolve(v);
            Path inbox = tmp.resolve("tyr-inbox-" + v);
            JsonNode want = expected.get(v);
            if (want.get("outcome").asText().equals("accept")) {
                assertEquals(3, handOff(source(), dir, inbox).size());
            } else {
                ContractViolation e = assertThrows(ContractViolation.class, () -> handOff(source(), dir, inbox), v);
                assertEquals(want.get("code").asText(), e.code(), v);
                assertEquals(0, count(inbox), v + ": refused set reached Tyr's inbox");
                refused++;
            }
        }
        assertEquals(2, refused);
    }

    @Test
    void theVariantsDifferFromTheValidSetOnlyWhereTheyClaimTo() throws Exception {
        Path tampered = P2Fixtures.HANDOFF.resolve("body-tampered");
        Path broken = P2Fixtures.HANDOFF.resolve("ref-broken");
        String snap = "interpretation-snapshot.json";
        String bundle = "source-bundle.json";
        String profile = "interpretation-profile.json";

        // body-tampered: bundle and profile identical; snapshot body changed, digest field kept.
        assertArrayEquals(bytes(VALID, bundle), bytes(tampered, bundle));
        assertArrayEquals(bytes(VALID, profile), bytes(tampered, profile));
        JsonNode vs = load(VALID.resolve(snap));
        JsonNode ts = load(tampered.resolve(snap));
        assertEquals(vs.get("digest"), ts.get("digest"));
        assertNotEquals(vs.get("body"), ts.get("body"));
        assertNotEquals(ts.get("digest").asText(), InterpretationDigest.compute(ts));

        // ref-broken: snapshot and profile identical; bundle digest recomputed and correct for its own content,
        // but no longer the digest the snapshot's bundleRef names.
        assertArrayEquals(bytes(VALID, snap), bytes(broken, snap));
        assertArrayEquals(bytes(VALID, profile), bytes(broken, profile));
        JsonNode bb = load(broken.resolve(bundle));
        assertEquals(bb.get("digest").asText(), InterpretationDigest.compute(bb));
        assertNotEquals(vs.get("body").get("bundleRef").get("digest").asText(), bb.get("digest").asText());
        InterpretationContract.check(bb);
    }

    static byte[] bytes(Path dir, String f) throws IOException {
        return Files.readAllBytes(dir.resolve(f));
    }

    @Test
    void theHandoffManifestListsEveryFileWithItsSha256() throws Exception {
        Map<String, String> listed = new TreeMap<>();
        for (String line : Files.readAllLines(P2Fixtures.HANDOFF.resolve("SHA256SUMS"), StandardCharsets.UTF_8)) {
            String[] parts = line.split(" {2}", 2);
            listed.put(parts[1], parts[0]);
        }
        Map<String, String> actual = P2Fixtures.sums(P2Fixtures.HANDOFF);
        assertEquals(10, actual.size(), "3 variants x 3 documents + expected.json");
        assertEquals(actual, listed);
        byte[] raw = Files.readAllBytes(P2Fixtures.HANDOFF.resolve("SHA256SUMS"));
        assertTrue(new String(raw, StandardCharsets.UTF_8).indexOf('\r') < 0, "SHA256SUMS must be LF");
    }
}
