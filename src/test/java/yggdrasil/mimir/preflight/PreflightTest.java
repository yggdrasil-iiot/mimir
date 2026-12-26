package yggdrasil.mimir.preflight;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodRequest;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.StreamSupport;

/** A submission against a running server: one agreeing pair, then one defect at a time. The server counts what it is asked to change. */
class PreflightTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static PlantServer plant;

    @TempDir
    Path dir;

    /** What the submission says; each test changes one thing. */
    private String torqueNode = "T1.Torque", torqueType = "Float64", methodNode = "T1/Joining.Select", objectNode = "T1/Joining";
    private String form = "\"callForm\":\"opc-40450-1-select-joining-process\"", uri = PlantServer.URI, connection = "Line server";
    private long maxAge = 5000;
    private byte[] certificate = plant.certificate();

    @BeforeAll
    static void start() throws Exception {
        plant = new PlantServer().start();
    }

    @AfterAll
    static void stop() {
        plant.close();
        assertEquals(0, plant.changes.get(), "a write or a call reached the server");
    }

    @Test
    void theServerCountsAWriteAndACall() throws Exception {
        try (PlantServer other = new PlantServer().start()) {
            OpcUaClient client = OpcUaClient.create(other.url(), all -> all.stream().findFirst()
                    .map(e -> EndpointUtil.updateUrl(e, "localhost")), t -> { }, c -> { });
            client.connect();
            UShort ns = client.getNamespaceTable().getIndex(PlantServer.NS);
            client.writeValues(List.of(new NodeId(ns, "T1.Torque")), List.of(DataValue.valueOnly(new Variant(2.0))));
            assertEquals(1, other.changes.get());
            client.call(List.of(new CallMethodRequest(new NodeId(ns, "T1/Joining"), new NodeId(ns, "T1/Joining.Reset"), new Variant[] {new Variant(1.0)})));
            assertEquals(2, other.changes.get());
            client.disconnect();
        }
    }

    @Test
    void anAgreeingServerHasNoFinding() throws Exception {
        assertEquals(0, run());
        JsonNode r = report();
        assertEquals(List.of(), codes(r));
        assertEquals(sha256(Files.readAllBytes(dir.resolve("proposal.json"))), r.at("/submission/proposalSha256").asText());
        assertEquals("{\"signals\":2,\"methods\":1,\"signalsOfOtherAccessKinds\":0}", r.get("checked").toString());
        assertEquals("None", r.at("/server/securityMode").asText());
    }

    @Test
    void aMissingNodeIsNamed() throws Exception {
        torqueNode = "T1.Torqe";
        only("preflight.node", "nsu=" + PlantServer.NS + ";s=T1.Torqe", "a Variable", "Bad_NodeIdUnknown");
    }

    @Test
    void anObjectIsNotASignal() throws Exception {
        torqueNode = "T1/Joining";
        only("preflight.node", "nsu=" + PlantServer.NS + ";s=T1/Joining", "a Variable", "Object");
    }

    @Test
    void anotherTypeIsNamed() throws Exception {
        torqueType = "Float32";
        only("preflight.type", "nsu=" + PlantServer.NS + ";s=T1.Torque", "Float32", "Float64");
    }

    @Test
    void anOldValueIsStale() throws Exception {
        torqueNode = "T1.Old";
        assertEquals(1, run());
        assertEquals(List.of("preflight.stale"), codes(report()));
        torqueNode = "T1.Untimed";
        only("preflight.stale", "nsu=" + PlantServer.NS + ";s=T1.Untimed", "a source time within 5000 ms", "no source time");
    }

    @Test
    void aBadValueIsNamed() throws Exception {
        torqueNode = "T1.Broken";
        only("preflight.quality", "nsu=" + PlantServer.NS + ";s=T1.Broken", "Good", "Bad_SensorFailure");
    }

    @Test
    void aMethodWithOtherInputsIsNamed() throws Exception {
        methodNode = "T1/Joining.Reset";
        only("preflight.method-inputs", "nsu=" + PlantServer.NS + ";s=T1/Joining.Reset",
                "String, nsu=http://opcfoundation.org/UA/IJT/Base/;i=3029", "Double");
    }

    @Test
    void aMethodThatListsItsInputsIsComparedByNameAndType() throws Exception {
        methodNode = "T1/Joining.Reset";
        form = "\"inputs\":[{\"name\":\"delay\",\"type\":\"Double\",\"unit\":\"s\"}]";
        assertEquals(0, run());
        form = "\"inputs\":[{\"name\":\"Delay\",\"type\":\"Double\",\"unit\":\"s\"}]";
        only("preflight.method-inputs", "nsu=" + PlantServer.NS + ";s=T1/Joining.Reset", "Delay:Double", "delay:Double");
    }

    @Test
    void aMethodOfAnotherObjectIsNamed() throws Exception {
        objectNode = "T1";
        only("preflight.method", "nsu=" + PlantServer.NS + ";s=T1/Joining.Select", "a component of nsu=" + PlantServer.NS + ";s=T1", "not one");
    }

    @Test
    void aMethodThatCannotRunIsNamed() throws Exception {
        methodNode = "T1/Joining.Locked";
        only("preflight.method", "nsu=" + PlantServer.NS + ";s=T1/Joining.Locked", "executable", "not executable");
    }

    @Test
    void anotherCertificateIsNamed() throws Exception {
        certificate = PlantServer.selfSigned("urn:test:plant").certificate().getEncoded();
        assertEquals(1, run());
        assertEquals(List.of("preflight.certificate"), codes(report()));
    }

    @Test
    void anotherApplicationIsNamed() throws Exception {
        uri = "urn:test:other";
        assertEquals(1, run());
        assertEquals(List.of("preflight.application-uri"), codes(report()));
    }

    @Test
    void aSecuredSessionTrustsOnlyTheSubmissionsServer() throws Exception {
        PlantServer.Identity me = PlantServer.selfSigned("urn:test:preflight");
        Path keystore = me.save(dir.resolve("me.p12"));
        assertEquals(0, run("--keystore", keystore.toString()));
        assertEquals("SignAndEncrypt", report().at("/server/securityMode").asText());
        Files.delete(dir.resolve("report.json"));
        certificate = PlantServer.selfSigned("urn:test:plant").certificate().getEncoded();
        assertEquals(2, run("--keystore", keystore.toString()));
        assertFalse(Files.exists(dir.resolve("report.json")));
    }

    @Test
    void aSubmissionThatNamesSeveralServersNeedsAChoice() throws Exception {
        connection = "Line server\",\"equipmentInstanceId\":\"t9\"},{\"id\":\"c9\",\"label\":\"Other server";
        assertEquals(2, run());
        assertTrue(said.contains("choose one with --server: Line server, Other server"), said);
        assertEquals(2, run("--server", "nowhere"));
    }

    @Test
    void aChangedFileIsRefused() throws Exception {
        write();
        Files.writeString(dir.resolve("d0.json"), "{}");
        assertEquals(2, start("--server", connection));
        assertTrue(said.contains("changed since it was submitted: d0.json"), said);
    }

    @Test
    void theReaderHasNoWayToChangeAnything() throws Exception {
        for (String file : List.of("ServerReader", "Preflight", "Submission")) {
            String code = Files.readString(Path.of("src/main/java/yggdrasil/mimir/preflight/" + file + ".java"));
            for (String way : List.of("client.write", "client.call", "createSubscription", "getAddressSpace", "sendRequest")) {
                assertFalse(code.contains(way), file + " " + way);
            }
        }
    }

    private String said = "";

    private int run(String... more) throws Exception {
        write();
        return start(more);
    }

    private int start(String... more) {
        List<String> args = new ArrayList<>(List.of("preflight", dir.toString(), plant.url(), dir.resolve("report.json").toString()));
        args.addAll(List.of(more));
        PrintStream err = System.err;
        ByteArrayOutputStream caught = new ByteArrayOutputStream();
        System.setErr(new PrintStream(caught, true));
        try {
            return Preflight.run(args.toArray(String[]::new));
        } finally {
            System.setErr(err);
            said = caught.toString();
        }
    }

    private void only(String code, String node, String expected, String actual) throws Exception {
        assertEquals(1, run());
        JsonNode r = report();
        assertEquals(List.of(code), codes(r));
        assertEquals(List.of(node, expected, actual),
                List.of(r.at("/findings/0/node").asText(), r.at("/findings/0/expected").asText(), r.at("/findings/0/actual").asText()));
    }

    private JsonNode report() throws Exception {
        return JSON.readTree(Files.readAllBytes(dir.resolve("report.json")));
    }

    private static List<String> codes(JsonNode r) {
        return StreamSupport.stream(r.get("findings").spliterator(), false).map(f -> f.get("code").asText()).toList();
    }

    /** The documents of a submission that a preflight reads, in the published shapes. */
    private void write() throws Exception {
        String sha1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(certificate));
        Files.write(dir.resolve("server.der"), certificate);
        String[][] docs = {
            {"source-definition", source("torque", torqueNode, torqueType)},
            {"source-definition", source("unit", "T1.UnitId", "String")},
            {"mapping-set", "{\"id\":\"t1-mapping\",\"version\":\"1.0.0\",\"mappings\":[" + mapping("torque") + "," + mapping("unit") + "]}"},
            {"evidence-artifact", "{\"id\":\"server-certificate-line\",\"version\":\"1.0.0\",\"file\":{\"path\":\"server.der\",\"sha256\":\""
                    + sha256(certificate) + "\",\"mediaType\":\"application/pkix-cert\"}}"},
            {"command-binding", "{\"id\":\"t1-select\",\"version\":\"1.0.0\",\"equipmentRef\":{\"equipmentInstanceId\":\"t1\"},\"method\":{\"objectNodeId\":\"nsu="
                    + PlantServer.NS + ";s=" + objectNode + "\",\"methodNodeId\":\"nsu=" + PlantServer.NS + ";s=" + methodNode + "\"," + form
                    + "},\"endpointRef\":{\"applicationUri\":\"" + uri + "\",\"certificates\":[{\"thumbprintSha1\":\"" + sha1
                    + "\",\"certificateRef\":{\"id\":\"server-certificate-line\",\"version\":\"1.0.0\"}}]}}"}};
        StringBuilder files = new StringBuilder();
        for (int i = 0; i < docs.length; i++) {
            byte[] b = docs[i][1].getBytes();
            Files.write(dir.resolve("d" + i + ".json"), b);
            files.append(i == 0 ? "" : ",").append("{\"kind\":\"" + docs[i][0] + "\",\"path\":\"d" + i + ".json\",\"sha256\":\"" + sha256(b) + "\"}");
        }
        byte[] proposal = ("{\"files\":[" + files + "]}").getBytes();
        Files.write(dir.resolve("proposal.json"), proposal);
        Files.writeString(dir.resolve("submission.json"), "{\"id\":\"line-1\",\"streamId\":\"line\",\"proposalSha256\":\"" + sha256(proposal)
                + "\",\"context\":{\"connections\":[{\"id\":\"c1\",\"equipmentInstanceId\":\"t1\",\"label\":\"" + connection + "\"}]}}");
    }

    private static String source(String id, String node, String type) {
        return "{\"id\":\"" + id + "\",\"version\":\"1.0.0\",\"equipmentInstanceId\":\"t1\",\"connectionProfileRef\":\"c1\",\"access\":{\"kind\":\"opcua-node\",\"namespaceUri\":\""
                + PlantServer.NS + "\",\"identifierType\":\"string\",\"identifier\":\"" + node + "\"},\"rawRepresentation\":{\"mode\":\"typed\",\"valueType\":\"" + type + "\"}}";
    }

    private String mapping(String source) {
        return "{\"valueRef\":{\"kind\":\"source\",\"sourceRef\":{\"id\":\"" + source + "\",\"version\":\"1.0.0\"}},\"temporalPolicy\":{\"maxAgeMs\":" + maxAge + "}}";
    }

    private static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }
}
