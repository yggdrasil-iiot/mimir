package yggdrasil.mimir.p2;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.node.ObjectNode;

import yggdrasil.mimir.ignition.IgnitionDocuments;
import yggdrasil.mimir.interpretation.InterpretationContract;
import yggdrasil.mimir.interpretation.InterpretationDigest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Writes the MI-02 pinned documents under {@code fixtures/p2/mi02}. Run by hand only, through
 * {@code scripts/make-p2-fixtures.sh}; no test calls {@link #main}. It refuses to run when the
 * directory already exists, so a changed source can never quietly produce a new baseline: re-pinning
 * means deleting the directory and reviewing the diff.
 */
public final class P2Fixtures {

    static final Path SOURCE = Path.of("fixtures/ignition/8.3.10/dev-1/export.json");
    static final Path MI02 = Path.of("fixtures/p2/mi02");
    static final Path HANDOFF = MI02.resolve("handoff");
    static final Path INPUT_MANIFEST = MI02.resolve("input-manifest.json");
    static final String NAME = "p2/mi02";
    static final String EXPORT_PATH = "export.json";
    static final String OBTAINED_AT = "2026-12-16T00:00:00Z";
    static final String PRODUCT_VERSION = "8.3.10";
    static final List<String> DOCS = List.of("interpretation-snapshot.json", "source-bundle.json", "interpretation-profile.json");
    static final List<String> VARIANTS = List.of("valid", "body-tampered", "ref-broken");

    /** Pretty JSON with LF line ends on every OS, so the pinned bytes do not depend on where they were written. */
    static final ObjectWriter LF;

    static {
        DefaultIndenter lf = new DefaultIndenter("  ", "\n");
        LF = new ObjectMapper().writer(new DefaultPrettyPrinter().withObjectIndenter(lf).withArrayIndenter(lf));
    }

    private P2Fixtures() {}

    public static void main(String[] args) throws Exception {
        if (Files.exists(MI02)) {
            System.err.println("refusing: " + MI02 + " exists. Delete it to re-pin, then review the diff.");
            System.exit(1);
        }
        byte[] source = Files.readAllBytes(SOURCE);
        IgnitionDocuments.Set docs = IgnitionDocuments.build(NAME, source, EXPORT_PATH, OBTAINED_AT, PRODUCT_VERSION);
        InterpretationContract.checkPinned(docs.snapshot(), docs.bundle(), docs.profile());

        // valid: exactly what IgnitionDocuments built.
        write("valid", docs.snapshot(), docs.bundle(), docs.profile());

        // body-tampered: one snapshot body value changed, digest left as it was.
        ObjectNode tampered = docs.snapshot().deepCopy();
        ObjectNode node = (ObjectNode) tampered.get("body").get("nativeNodes").get(0);
        node.put("nativeId", node.get("nativeId").asText() + "-tampered");
        write("body-tampered", tampered, docs.bundle(), docs.profile());

        // ref-broken: the bundle body changed and its digest recomputed, so the bundle is valid on its own,
        // but the snapshot's bundleRef still names the old digest.
        ObjectNode rebuilt = docs.bundle().deepCopy();
        ((ObjectNode) rebuilt.get("body").get("artifacts").get(0).get("obtained")).put("at", "2026-12-16T00:00:01Z");
        rebuilt.put("digest", InterpretationDigest.compute(rebuilt));
        write("ref-broken", docs.snapshot(), rebuilt, docs.profile());

        ObjectNode manifest = LF_MAPPER.createObjectNode();
        manifest.put("source", SOURCE.toString().replace('\\', '/'));
        manifest.put("artifactId", IgnitionDocuments.ARTIFACT_ID);
        manifest.put("sha256", sha256(source));
        manifest.put("sizeBytes", source.length);
        manifest.put("name", NAME);
        manifest.put("exportPath", EXPORT_PATH);
        manifest.put("obtainedAt", OBTAINED_AT);
        manifest.put("productVersion", PRODUCT_VERSION);
        writeJson(INPUT_MANIFEST, manifest);

        ObjectNode expected = LF_MAPPER.createObjectNode();
        expected.put("check", "checkPinned(snapshot, bundle, profile)");
        ObjectNode outcomes = expected.putObject("variants");
        outcomes.putObject("valid").put("outcome", "accept");
        outcomes.putObject("body-tampered").put("outcome", "refuse").put("code", "digest.mismatch")
                .put("changed", "interpretation-snapshot.json body.nativeNodes[0].nativeId; digest not recomputed");
        outcomes.putObject("ref-broken").put("outcome", "refuse").put("code", "pin.bundle-mismatch")
                .put("changed", "source-bundle.json body.artifacts[0].obtained.at; bundle digest recomputed, snapshot bundleRef unchanged");
        writeJson(HANDOFF.resolve("expected.json"), expected);

        writeSums();
        System.out.println("wrote " + MI02);
    }

    private static final ObjectMapper LF_MAPPER = new ObjectMapper();

    private static void write(String variant, JsonNode snapshot, JsonNode bundle, JsonNode profile) throws IOException {
        Path dir = HANDOFF.resolve(variant);
        Files.createDirectories(dir);
        writeJson(dir.resolve("interpretation-snapshot.json"), snapshot);
        writeJson(dir.resolve("source-bundle.json"), bundle);
        writeJson(dir.resolve("interpretation-profile.json"), profile);
    }

    static void writeJson(Path file, JsonNode node) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, (LF.writeValueAsString(node) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    /** {@code SHA256SUMS} in the handoff directory: {@code <sha256>  <path>} per file, sorted, LF. */
    private static void writeSums() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : sums(HANDOFF).entrySet()) {
            sb.append(e.getValue()).append("  ").append(e.getKey()).append('\n');
        }
        Files.write(HANDOFF.resolve("SHA256SUMS"), sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Relative path to SHA-256 for every file below {@code dir} except SHA256SUMS itself. */
    static Map<String, String> sums(Path dir) throws IOException {
        Map<String, String> out = new TreeMap<>();
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.walk(dir)) {
            s.filter(Files::isRegularFile).forEach(files::add);
        }
        for (Path f : files) {
            String rel = dir.relativize(f).toString().replace('\\', '/');
            if (!rel.equals("SHA256SUMS")) out.put(rel, sha256(Files.readAllBytes(f)));
        }
        return out;
    }

    /** SHA-256 written here with the JDK directly, not through {@link InterpretationDigest}. */
    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
