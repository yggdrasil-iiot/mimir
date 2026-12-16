package yggdrasil.mimir.p2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import yggdrasil.mimir.BrowsedMember;
import yggdrasil.mimir.DefinitionDeriver;
import yggdrasil.mimir.DefinitionJson;
import yggdrasil.mimir.UdtDefinition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * MI-01: derive the fixed OPC UA model twice, compare names, types, ranges and semantic IDs, and pass
 * the result through Bifrost's schema validation. A negative input that changes the type of a required
 * member must be judged incompatible and must not be promoted.
 *
 * <p>Bifrost is reached two ways, neither of which shares code: its published definition schema, a byte
 * copy pinned by SHA-256 in {@code fixtures/p2/mi01}, and its {@code gates schema} CLI, run as a separate
 * process from a jar built at a pinned commit. The CLI test needs {@code -Dbifrost.gates.jar=<path>}; without
 * it the test is skipped, and a skip is not a pass ({@code scripts/run-p2-regression-gate.sh} fails on one).
 */
class Mi01DefinitionRegressionTest {

    static final Path DIR = Path.of("fixtures/p2/mi01");
    static final Path MODEL = DIR.resolve("mixer-type-browse.json");
    static final Path NEGATIVE = DIR.resolve("mixer-type-browse-rpm-int32.json");
    static final Path SCHEMA = DIR.resolve("bifrost-definition.schema.json");
    static final ObjectMapper M = new ObjectMapper();

    /** One derivation: read the model file afresh, derive with the product code, serialize with the product code. */
    static String derive(Path model) throws IOException {
        JsonNode m = M.readTree(Files.readAllBytes(model));
        List<BrowsedMember> members = new ArrayList<>();
        for (JsonNode x : m.get("members")) {
            members.add(new BrowsedMember(x.get("name").asText(), x.get("dataTypeId").asInt(),
                    x.get("low").isNull() ? null : x.get("low").asDouble(),
                    x.get("high").isNull() ? null : x.get("high").asDouble(),
                    x.get("nodeId").asText(), x.get("dataTypeNodeId").asText()));
        }
        UdtDefinition d = DefinitionDeriver.derive(members, m.get("typeBrowseName").asText(),
                m.get("templateRef").asText(), m.get("version").asText());
        return DefinitionJson.toJson(d);
    }

    /** name, type, range and semanticId per member, in order, from the serialized definition. */
    static List<List<Object>> facts(JsonNode def) {
        List<List<Object>> out = new ArrayList<>();
        for (JsonNode x : def.get("members")) {
            JsonNode r = x.get("range");
            out.add(List.of(x.get("name").asText(), x.get("type").asText(),
                    r == null || r.isNull() ? "null" : r.get("low").asDouble() + ".." + r.get("high").asDouble(),
                    x.get("semanticId").asText()));
        }
        return out;
    }

    static JsonSchema bifrostSchema() throws IOException {
        return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V7)
                .getSchema(new String(Files.readAllBytes(SCHEMA), StandardCharsets.UTF_8));
    }

    @Test
    void derivingTheFixedModelTwiceGivesTheSameNamesTypesRangesAndSemanticIds() throws Exception {
        String first = derive(MODEL);
        String second = derive(MODEL);
        JsonNode a = M.readTree(first);
        JsonNode b = M.readTree(second);
        JsonNode expected = M.readTree(Files.readAllBytes(DIR.resolve("expected-members.json")));

        assertEquals(4, facts(a).size(), "a comparison over zero members proves nothing");
        assertEquals(facts(a), facts(b));
        assertEquals(facts(expected), facts(a), "derivation differs from the hand-written expectation");
        assertEquals(first, second, "the two serialized definitions differ byte for byte");
        assertEquals("Line1-Mixer", a.get("templateRef").asText());
        assertEquals("1.0.0", a.get("version").asText());
        assertFalse(first.contains("nsu="), "a browse NodeId leaked into the definition");
    }

    @Test
    void thePinnedSchemaIsTheBifrostBlob() throws Exception {
        JsonNode pin = M.readTree(Files.readAllBytes(DIR.resolve("bifrost-definition.schema.pin.json")));
        assertEquals(pin.get("sha256").asText(), P2Fixtures.sha256(Files.readAllBytes(SCHEMA)));
    }

    @Test
    void bothDerivationsPassBifrostsDefinitionSchema() throws Exception {
        JsonSchema schema = bifrostSchema();
        for (String def : List.of(derive(MODEL), derive(MODEL), derive(NEGATIVE))) {
            Set<ValidationMessage> errors = schema.validate(M.readTree(def));
            assertTrue(errors.isEmpty(), errors.toString());
        }
        // The validator is live: the same schema refuses a definition with a member that has no type.
        ObjectNode broken = (ObjectNode) M.readTree(derive(MODEL));
        ((ObjectNode) broken.get("members").get(0)).remove("type");
        assertFalse(schema.validate(broken).isEmpty(), "schema accepted a member without a type");
    }

    @Test
    void theNegativeInputDiffersFromTheModelOnlyInRpmType() throws Exception {
        List<List<Object>> good = facts(M.readTree(derive(MODEL)));
        List<List<Object>> bad = facts(M.readTree(derive(NEGATIVE)));
        assertEquals(good.size(), bad.size());
        int changed = 0;
        for (int i = 0; i < good.size(); i++) {
            if (!good.get(i).equals(bad.get(i))) {
                changed++;
                assertEquals("Rpm", good.get(i).get(0));
                assertEquals("Double", good.get(i).get(1));
                assertEquals("Int32", bad.get(i).get(1));
                assertEquals(good.get(i).subList(2, 4), bad.get(i).subList(2, 4));
            }
        }
        assertEquals(1, changed);
    }

    /** Bifrost's {@code gates schema} CLI admits and promotes the faithful definition and refuses the type change. */
    @Test
    void bifrostSchemaGatePromotesTheModelAndRefusesTheTypeChange(@TempDir Path tmp) throws Exception {
        String jar = System.getProperty("bifrost.gates.jar");
        assumeTrue(jar != null && !jar.isBlank(), "bifrost.gates.jar not set: Bifrost gate not run (BLOCKED, not PASS)");
        assertTrue(Files.isRegularFile(Path.of(jar)), "bifrost.gates.jar does not exist: " + jar);
        String wantSha = System.getProperty("bifrost.gates.jar.sha256");
        String gotSha = P2Fixtures.sha256(Files.readAllBytes(Path.of(jar)));
        System.out.println("[MI-01] bifrost-gates.jar sha256=" + gotSha);
        if (wantSha != null && !wantSha.isBlank()) assertEquals(wantSha, gotSha);

        Path def1 = tmp.resolve("def-1.json");
        Path def2 = tmp.resolve("def-2.json");
        Path neg = tmp.resolve("def-rpm-int32.json");
        Files.writeString(def1, derive(MODEL));
        Files.writeString(def2, derive(MODEL));
        Files.writeString(neg, derive(NEGATIVE));

        for (String mode : List.of("FORWARD", "BACKWARD", "FULL")) {
            Path regA = registry(tmp.resolve(mode + "-a"), mode);
            Path regB = registry(tmp.resolve(mode + "-b"), mode);

            Gate a = gate(jar, regA, def1, true);
            assertEquals(0, a.exit, a.out);
            Gate b = gate(jar, regB, def2, true);
            assertEquals(0, b.exit, b.out);
            Path promotedA = regA.resolve("udt/Line1-Mixer/1.0.0.json");
            Path promotedB = regB.resolve("udt/Line1-Mixer/1.0.0.json");
            assertTrue(Files.isRegularFile(promotedA), mode + ": first derivation not promoted");
            assertEquals(Files.readString(promotedA), Files.readString(promotedB),
                    mode + ": the two derivations were promoted to different registry bytes");
            assertEquals(1, P2Fixtures.sums(regA.resolve("udt")).size(), mode + ": exactly one promotion expected");

            Map<String, String> before = P2Fixtures.sums(regA);
            Gate n = gate(jar, regA, neg, true);
            assertEquals(1, n.exit, mode + ": wanted exit 1 (violations); 2 would be a gate error, not a refusal\n" + n.out);
            assertTrue(n.out.contains("[member.typeChanged] member 'Rpm' type changed Double -> Int32"), n.out);
            assertFalse(n.out.contains("promoted to registry"), n.out);
            assertEquals(before, P2Fixtures.sums(regA), mode + ": the refused definition changed the registry");
            assertFalse(Files.exists(regA.resolve("udt/Line1-Mixer/1.1.0.json")), mode + ": refused definition promoted");
            System.out.println("[MI-01] mode=" + mode + " derivations exit=0,0 promoted=1 (identical bytes); typeChange exit=1 promoted=0 registry unchanged");
        }
    }

    record Gate(int exit, String out) {}

    static Path registry(Path dir, String mode) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("policy.json"), "{\"mode\":\"" + mode + "\"}");
        return dir;
    }

    static Gate gate(String jar, Path registry, Path def, boolean promote) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", jar, "schema", registry.toString(), def.toString()));
        if (promote) cmd.add("--promote");
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "gate did not finish");
        assertNotEquals(-1, p.exitValue());
        return new Gate(p.exitValue(), out);
    }
}
