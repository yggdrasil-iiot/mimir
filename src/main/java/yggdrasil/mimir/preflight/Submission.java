package yggdrasil.mimir.preflight;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * What a mapping submission says about one OPC UA server, read from the submission folder's published file contract
 * (proposal.json, submission.json and the documents they list). Every listed file is checked against its SHA-256, so
 * a report is about the bytes that are approved later.
 */
record Submission(String id, String streamId, String proposalSha256, List<Signal> signals, List<Method> methods,
                  Map<String, byte[]> certificates, int otherAccess) {

    /** maxAgeMs is the shortest freshness bound of the mappings that read the signal; null when none has one. */
    record Signal(String sourceId, String equipment, String namespaceUri, String identifierType, String identifier,
                  String valueType, Long maxAgeMs) {}

    /** callForm is null for a Method whose inputs the document lists itself. */
    record Method(String bindingId, String equipment, String objectNodeId, String methodNodeId, String callForm,
                  List<Input> inputs, String applicationUri, List<String> thumbprints) {}

    record Input(String name, String type) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    /** @param server the connection label to check; null when the submission has only one */
    static Submission read(Path folder, String server) throws Exception {
        byte[] proposalBytes = Files.readAllBytes(folder.resolve("proposal.json"));
        JsonNode proposal = JSON.readTree(proposalBytes);
        JsonNode submission = JSON.readTree(Files.readAllBytes(folder.resolve("submission.json")));
        String proposalSha = sha256(proposalBytes);
        if (!proposalSha.equals(submission.path("proposalSha256").asText())) {
            throw new IllegalArgumentException("proposal.json is not the one submission.json names");
        }
        Map<String, JsonNode> connections = new HashMap<>();
        Set<String> labels = new TreeSet<>();
        for (JsonNode c : submission.path("context").path("connections")) {
            connections.put(c.path("id").asText(), c);
            labels.add(c.path("label").asText());
        }
        if (server == null && labels.size() > 1) {
            throw new IllegalArgumentException("the submission names several servers, choose one with --server: "
                    + String.join(", ", labels));
        }
        if (server != null && !labels.contains(server)) {
            throw new IllegalArgumentException("no connection is labelled '" + server + "'; the submission has: "
                    + String.join(", ", labels));
        }
        Set<String> equipment = connections.values().stream()
                .filter(c -> server == null || server.equals(c.path("label").asText()))
                .map(c -> c.path("equipmentInstanceId").asText()).collect(Collectors.toSet());

        List<JsonNode> sources = new ArrayList<>();
        List<JsonNode> bindings = new ArrayList<>();
        Map<String, Long> maxAge = new HashMap<>();
        Map<String, byte[]> artifacts = new HashMap<>();
        for (JsonNode entry : proposal.path("files")) {
            JsonNode d = JSON.readTree(verified(folder, entry.path("path").asText(), entry.path("sha256").asText()));
            switch (entry.path("kind").asText()) {
                case "source-definition" -> {
                    JsonNode c = connections.get(d.path("connectionProfileRef").asText());
                    if (c != null && (server == null || server.equals(c.path("label").asText()))) sources.add(d);
                }
                case "mapping-set" -> {
                    for (JsonNode m : d.path("mappings")) {
                        JsonNode age = m.path("temporalPolicy").path("maxAgeMs");
                        if (age.isNumber()) maxAge.merge(key(m.path("valueRef").path("sourceRef")), age.asLong(), Math::min);
                    }
                }
                case "command-binding" -> {
                    if (equipment.contains(d.path("equipmentRef").path("equipmentInstanceId").asText())) bindings.add(d);
                }
                case "evidence-artifact" -> {
                    if ("application/pkix-cert".equals(d.path("file").path("mediaType").asText())) {
                        artifacts.put(key(d), verified(folder, d.path("file").path("path").asText(), d.path("file").path("sha256").asText()));
                    }
                }
                default -> { }
            }
        }
        List<Signal> signals = new ArrayList<>();
        int other = 0;
        for (JsonNode d : sources) {
            JsonNode a = d.path("access");
            if (!"opcua-node".equals(a.path("kind").asText())) {
                other++;
                continue;
            }
            signals.add(new Signal(d.path("id").asText(), d.path("equipmentInstanceId").asText(), a.path("namespaceUri").asText(),
                    a.path("identifierType").asText(), a.path("identifier").asText(),
                    d.path("rawRepresentation").path("valueType").asText(null), maxAge.get(key(d))));
        }
        List<Method> methods = new ArrayList<>();
        Map<String, byte[]> certificates = new HashMap<>();
        for (JsonNode d : bindings) {
            List<Input> inputs = new ArrayList<>();
            for (JsonNode i : d.path("method").path("inputs")) inputs.add(new Input(i.path("name").asText(), i.path("type").asText()));
            List<String> thumbprints = new ArrayList<>();
            for (JsonNode c : d.path("endpointRef").path("certificates")) {
                String thumbprint = c.path("thumbprintSha1").asText();
                byte[] der = artifacts.get(key(c.path("certificateRef")));
                if (der == null) throw new IllegalArgumentException(d.path("id").asText() + ": its server certificate is not in the submission");
                thumbprints.add(thumbprint);
                certificates.put(thumbprint, der);
            }
            methods.add(new Method(d.path("id").asText(), d.path("equipmentRef").path("equipmentInstanceId").asText(),
                    d.path("method").path("objectNodeId").asText(), d.path("method").path("methodNodeId").asText(),
                    d.path("method").path("callForm").asText(null), inputs, d.path("endpointRef").path("applicationUri").asText(null), thumbprints));
        }
        return new Submission(submission.path("id").asText(), submission.path("streamId").asText(), proposalSha, signals, methods, certificates, other);
    }

    private static String key(JsonNode ref) {
        return ref.path("id").asText() + "@" + ref.path("version").asText();
    }

    private static byte[] verified(Path folder, String path, String sha256) throws Exception {
        Path file = folder.resolve(path).normalize();
        if (!file.startsWith(folder.normalize())) throw new IllegalArgumentException("path outside the submission: " + path);
        byte[] bytes = Files.readAllBytes(file);
        if (!sha256(bytes).equals(sha256)) throw new IllegalArgumentException("changed since it was submitted: " + path);
        return bytes;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
