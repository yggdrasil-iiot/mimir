package yggdrasil.mimir.preflight;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.structured.Argument;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Compares a mapping submission with the server it is about, before anyone approves it:
 *
 * <pre>
 *   preflight &lt;submissionDir&gt; &lt;endpoint&gt; &lt;report.json&gt; [--server &lt;connection label&gt;]
 *             [--keystore &lt;client.p12&gt;] [--server-certificate &lt;server.der&gt;]
 * </pre>
 *
 * It reads and browses; it never writes a value or calls a Method. The keystore password comes from
 * {@code MIMIR_KEYSTORE_PASSWORD}. Exit codes: 0 no finding, 1 findings, 2 the check could not be done.
 */
public final class Preflight {

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final NodeId CURRENT_TIME = new NodeId(0, 2258);
    private static final String SELECT = "opc-40450-1-select-joining-process";
    private static final String IDENTIFICATION = "nsu=http://opcfoundation.org/UA/IJT/Base/;i=3029";

    /** Contract value type -> the class Milo gives a value of that OPC UA built-in type, and the built-in type's id. */
    private static final Map<String, Class<?>> CLASSES = Map.of("Boolean", Boolean.class, "Int16", Short.class, "UInt16", UShort.class,
            "Int32", Integer.class, "UInt32", UInteger.class, "Int64", Long.class, "Float32", Float.class, "Float64", Double.class, "String", String.class);
    private static final Map<Integer, String> BUILT_IN = Map.of(1, "Boolean", 4, "Int16", 5, "UInt16", 6, "Int32", 7, "UInt32", 8, "Int64",
            10, "Float32", 11, "Float64", 12, "String");

    record Finding(String code, String equipment, String document, String node, String expected, String actual) {}

    private final Submission submission;
    private final ServerReader server;
    private final List<Finding> findings = new ArrayList<>();

    private Preflight(Submission submission, ServerReader server) {
        this.submission = submission;
        this.server = server;
    }

    public static int run(String[] argv) {
        List<String> args = new ArrayList<>(List.of(argv));
        try {
            String label = option(args, "--server");
            String keystore = option(args, "--keystore");
            String certificate = option(args, "--server-certificate");
            if (args.size() != 4 || args.stream().anyMatch(a -> a.startsWith("--"))) {
                System.err.println("Usage: preflight <submissionDir> <endpoint> <report.json> [--server <connection label>]"
                        + " [--keystore <client.p12>] [--server-certificate <server.der>]");
                return 2;
            }
            Submission submission = Submission.read(Path.of(args.get(1)), label);
            List<byte[]> trusted = new ArrayList<>(submission.certificates().values());
            if (certificate != null) trusted.add(Files.readAllBytes(Path.of(certificate)));
            if (keystore != null && trusted.isEmpty()) {
                throw new IllegalArgumentException("the submission names no server certificate: give it with --server-certificate");
            }
            String password = System.getenv("MIMIR_KEYSTORE_PASSWORD");
            ObjectNode report;
            try (ServerReader server = ServerReader.open(args.get(2), keystore == null ? null : Path.of(keystore),
                    password == null ? new char[0] : password.toCharArray(), trusted)) {
                report = new Preflight(submission, server).check();
            }
            Files.writeString(Path.of(args.get(3)), JSON.writeValueAsString(report) + "\n");
            for (var f : report.get("findings")) {
                System.out.println("[MIMIR] " + f.path("code").asText() + " " + f.path("document").asText() + " " + f.path("node").asText()
                        + ": expected " + f.path("expected").asText() + ", found " + f.path("actual").asText());
            }
            int n = report.get("findings").size();
            System.out.println("[MIMIR] preflight " + submission.id() + ": signals=" + submission.signals().size() + " methods="
                    + submission.methods().size() + " findings=" + n + " -> " + args.get(3));
            return n == 0 ? 0 : 1;
        } catch (Exception e) {
            Throwable cause = e instanceof java.util.concurrent.ExecutionException && e.getCause() != null ? e.getCause() : e;
            System.err.println("[MIMIR] preflight not done: " + cause.getMessage());
            return 2;
        }
    }

    private static String option(List<String> args, String name) {
        int i = args.indexOf(name);
        if (i < 0) return null;
        if (i + 1 >= args.size()) throw new IllegalArgumentException(name + " needs a value");
        args.remove(i);
        return args.remove(i);
    }

    private ObjectNode check() throws Exception {
        long offset = clockOffset();
        signals(offset);
        for (Submission.Method m : submission.methods()) method(m);
        ObjectNode r = JSON.createObjectNode();
        r.put("kind", "mapping-preflight").put("schemaVersion", "1.0.0");
        r.putObject("submission").put("id", submission.id()).put("streamId", submission.streamId()).put("proposalSha256", submission.proposalSha256());
        ObjectNode s = r.putObject("server").put("endpointUrl", server.endpointUrl()).put("applicationUri", server.applicationUri())
                .put("securityMode", server.securityMode()).put("clockOffsetMs", offset);
        ArrayNode presented = s.putArray("certificatesSha1");
        for (byte[] der : server.certificates()) presented.add(sha1(der));
        r.put("checkedAt", Instant.now().toString());
        r.putObject("checked").put("signals", submission.signals().size()).put("methods", submission.methods().size())
                .put("signalsOfOtherAccessKinds", submission.otherAccess());
        r.putObject("requests").put("read", server.reads()).put("browse", server.browses());
        ArrayNode out = r.putArray("findings");
        for (Finding f : findings) {
            out.addObject().put("code", f.code()).put("equipmentInstanceId", f.equipment()).put("document", f.document())
                    .put("node", f.node()).put("expected", f.expected()).put("actual", f.actual());
        }
        return r;
    }

    /** Server time minus this machine's, at the middle of the round trip. */
    private long clockOffset() throws Exception {
        long before = System.currentTimeMillis();
        DataValue v = server.read(List.of(new ServerReader.Ask(CURRENT_TIME, AttributeId.Value))).get(0);
        long after = System.currentTimeMillis();
        long offset = v.getValue().getValue() instanceof DateTime t ? t.getJavaTime() - (before + after) / 2 : 0;
        Long shortest = submission.signals().stream().map(Submission.Signal::maxAgeMs).filter(a -> a != null).min(Long::compare).orElse(null);
        if (shortest != null && Math.abs(offset) >= shortest) {
            findings.add(new Finding("preflight.clock", null, null, "nsu=http://opcfoundation.org/UA/;i=2258",
                    "within " + shortest + " ms of this machine", offset + " ms"));
        }
        return offset;
    }

    private void signals(long offset) throws Exception {
        List<Submission.Signal> known = new ArrayList<>();
        List<ServerReader.Ask> asks = new ArrayList<>();
        for (Submission.Signal s : submission.signals()) {
            NodeId node = server.node(ServerReader.expanded(s.namespaceUri(), s.identifierType(), s.identifier()));
            if (node == null) {
                add("preflight.namespace", s, "namespace " + s.namespaceUri(), "not on the server");
                continue;
            }
            known.add(s);
            for (AttributeId a : List.of(AttributeId.NodeClass, AttributeId.DataType, AttributeId.Value)) asks.add(new ServerReader.Ask(node, a));
        }
        List<DataValue> values = server.read(asks);
        long now = System.currentTimeMillis();
        for (int i = 0; i < known.size(); i++) {
            Submission.Signal s = known.get(i);
            DataValue nodeClass = values.get(3 * i), dataType = values.get(3 * i + 1), value = values.get(3 * i + 2);
            if (!nodeClass.getStatusCode().isGood()) {
                add("preflight.node", s, "a Variable", status(nodeClass));
                continue;
            }
            if (!Integer.valueOf(NodeClass.Variable.getValue()).equals(number(nodeClass))) {
                add("preflight.node", s, "a Variable", String.valueOf(NodeClass.from(number(nodeClass))));
                continue;
            }
            Object v = value.getValue() == null ? null : value.getValue().getValue();
            String type = v != null ? type(v) : declared(dataType);
            if (s.valueType() != null && !s.valueType().equals(type)) add("preflight.type", s, s.valueType(), type);
            if (!value.getStatusCode().isGood()) {
                add("preflight.quality", s, "Good", status(value));
            } else if (v == null) {
                add("preflight.quality", s, "a value", "null");
            } else if (s.maxAgeMs() != null) {
                DateTime at = value.getSourceTime();
                // Both ends of the age are the server's clock: a clock that is off is its own finding.
                Long age = at == null || at.isNull() ? null : now + offset - at.getJavaTime();
                if (age == null || age > s.maxAgeMs()) {
                    add("preflight.stale", s, "a source time within " + s.maxAgeMs() + " ms", age == null ? "no source time" : age + " ms old");
                }
            }
        }
    }

    private void method(Submission.Method m) throws Exception {
        if (!m.thumbprints().isEmpty()) {
            List<byte[]> presented = server.certificates();
            boolean match = m.thumbprints().stream().map(submission.certificates()::get)
                    .anyMatch(der -> presented.stream().anyMatch(p -> Arrays.equals(p, der)));
            if (!match) {
                List<String> actual = new ArrayList<>();
                for (byte[] p : presented) actual.add(sha1(p));
                add("preflight.certificate", m, String.join(", ", m.thumbprints()), actual.isEmpty() ? "no certificate" : String.join(", ", actual));
            }
        }
        if (m.applicationUri() != null && !m.applicationUri().equals(server.applicationUri())) {
            add("preflight.application-uri", m, m.applicationUri(), server.applicationUri());
        }
        NodeId object = server.node(m.objectNodeId()), method = server.node(m.methodNodeId());
        if (object == null || method == null) {
            add("preflight.namespace", m, "the Method's namespace", "not on the server");
            return;
        }
        List<DataValue> v = server.read(List.of(new ServerReader.Ask(method, AttributeId.NodeClass), new ServerReader.Ask(method, AttributeId.Executable)));
        if (!v.get(0).getStatusCode().isGood() || !Integer.valueOf(NodeClass.Method.getValue()).equals(number(v.get(0)))) {
            add("preflight.method", m, "a Method", v.get(0).getStatusCode().isGood() ? String.valueOf(NodeClass.from(number(v.get(0)))) : status(v.get(0)));
            return;
        }
        if (!server.hasComponent(object, method)) add("preflight.method", m, "a component of " + m.objectNodeId(), "not one");
        if (!Boolean.TRUE.equals(v.get(1).getValue().getValue())) add("preflight.method", m, "executable", "not executable");
        String expected, actual;
        List<Argument> arguments = server.inputArguments(method);
        if (SELECT.equals(m.callForm())) {
            NodeId identification = server.node(IDENTIFICATION);
            expected = "String, " + IDENTIFICATION;
            actual = arguments.stream().map(a -> contract(a.getDataType())).reduce((a, b) -> a + ", " + b).orElse("no inputs");
            if (identification != null && arguments.size() == 2 && new NodeId(0, 12).equals(arguments.get(0).getDataType())
                    && identification.equals(arguments.get(1).getDataType())) return;
        } else {
            expected = m.inputs().stream().map(i -> i.name() + ":" + i.type()).reduce((a, b) -> a + ", " + b).orElse("no inputs");
            actual = arguments.stream().map(a -> a.getName() + ":" + contract(a.getDataType())).reduce((a, b) -> a + ", " + b).orElse("no inputs");
            if (expected.equals(actual)) return;
        }
        add("preflight.method-inputs", m, expected, actual);
    }

    /** A Method input is typed by its OPC UA name (Double), a signal by the contract's (Float64). */
    private String contract(NodeId dataType) {
        String t = builtIn(dataType);
        return "Float64".equals(t) ? "Double" : "Float32".equals(t) ? "Float" : t;
    }

    private void add(String code, Submission.Signal s, String expected, String actual) {
        findings.add(new Finding(code, s.equipment(), s.sourceId(), ServerReader.expanded(s.namespaceUri(), s.identifierType(), s.identifier()), expected, actual));
    }

    private void add(String code, Submission.Method m, String expected, String actual) {
        findings.add(new Finding(code, m.equipment(), m.bindingId(), m.methodNodeId(), expected, actual));
    }

    private static String type(Object value) {
        return CLASSES.entrySet().stream().filter(e -> e.getValue().isInstance(value)).map(Map.Entry::getKey).findFirst()
                .orElse(value.getClass().getSimpleName());
    }

    private String declared(DataValue dataType) {
        return dataType.getValue() != null && dataType.getValue().getValue() instanceof NodeId id ? builtIn(id) : "unknown";
    }

    private String builtIn(NodeId id) {
        String name = id.getNamespaceIndex().intValue() == 0 && id.getIdentifier() instanceof UInteger n ? BUILT_IN.get(n.intValue()) : null;
        return name != null ? name : server.text(id);
    }

    private static Integer number(DataValue v) {
        return v.getValue().getValue() instanceof Number n ? n.intValue() : v.getValue().getValue() instanceof NodeClass c ? c.getValue() : -1;
    }

    private static String status(DataValue v) {
        return StatusCodes.lookup(v.getStatusCode().getValue()).map(names -> names[0]).orElse(v.getStatusCode().toString());
    }

    private static String sha1(byte[] der) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(der));
    }
}
