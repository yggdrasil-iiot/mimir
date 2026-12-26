package yggdrasil.mimir.preflight;

import org.eclipse.milo.opcua.sdk.client.DiscoveryClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.identity.AnonymousProvider;
import org.eclipse.milo.opcua.sdk.client.identity.X509IdentityProvider;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.Argument;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResult;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * One session with a running server that can only look: Read and Browse are the only services sent after the session
 * opens. The rest of the preflight has no other way to reach the server.
 */
final class ServerReader implements AutoCloseable {

    /** Attributes asked for in one Read. Small controllers refuse long lists. */
    private static final int BATCH = 100;
    private static final NodeId HAS_COMPONENT = new NodeId(0, 47);
    private static final NodeId HAS_PROPERTY = new NodeId(0, 46);

    private final OpcUaClient client;
    private final List<EndpointDescription> endpoints;
    private final EndpointDescription used;
    private int reads;
    private int browses;

    private ServerReader(OpcUaClient client, List<EndpointDescription> endpoints, EndpointDescription used) {
        this.client = client;
        this.endpoints = endpoints;
        this.used = used;
    }

    /**
     * Without a keystore: the server's SecurityPolicy None endpoint, anonymously. With one: Basic256Sha256 and
     * SignAndEncrypt, only with a server that proves one of {@code trusted}, using the keystore's certificate for the
     * channel and, where the endpoint takes no anonymous user, for the user as well.
     */
    static ServerReader open(String url, Path keystore, char[] password, Collection<byte[]> trusted) throws Exception {
        URI uri = URI.create(url);
        List<EndpointDescription> endpoints = DiscoveryClient.getEndpoints(url).get(15, TimeUnit.SECONDS).stream()
                // A server often names itself by a host this machine cannot resolve. The address given is the one to use.
                .map(e -> EndpointUtil.updateUrl(e, uri.getHost(), uri.getPort())).toList();
        SecurityPolicy policy = keystore == null ? SecurityPolicy.None : SecurityPolicy.Basic256Sha256;
        EndpointDescription endpoint = endpoints.stream()
                .filter(e -> policy.getUri().equals(e.getSecurityPolicyUri()))
                .filter(e -> keystore == null || e.getSecurityMode() == MessageSecurityMode.SignAndEncrypt)
                .findFirst().orElseThrow(() -> new IllegalStateException(keystore == null
                        ? "the server offers no unsecured endpoint: give a client certificate with --keystore"
                        : "the server offers no Basic256Sha256/SignAndEncrypt endpoint"));
        OpcUaClient client;
        if (keystore == null) {
            client = OpcUaClient.create(url, all -> java.util.Optional.of(endpoint), t -> { }, c -> { });
        } else {
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (var in = Files.newInputStream(keystore)) {
                store.load(in, password);
            }
            String alias = store.aliases().nextElement();
            X509Certificate own = (X509Certificate) store.getCertificate(alias);
            KeyPair keys = new KeyPair(own.getPublicKey(), (PrivateKey) store.getKey(alias, password));
            String applicationUri = own.getSubjectAlternativeNames() == null ? null : own.getSubjectAlternativeNames().stream()
                    .filter(n -> Integer.valueOf(6).equals(n.get(0))).map(n -> (String) n.get(1)).findFirst().orElse(null);
            if (applicationUri == null) throw new IllegalArgumentException("the client certificate has no subjectAltName URI");
            boolean anonymous = Arrays.stream(endpoint.getUserIdentityTokens()).anyMatch(t -> t.getTokenType() == UserTokenType.Anonymous);
            client = OpcUaClient.create(url, all -> java.util.Optional.of(endpoint), t -> { }, c -> c
                    .setApplicationUri(applicationUri).setCertificate(own).setCertificateChain(new X509Certificate[] {own}).setKeyPair(keys)
                    .setCertificateValidator((chain, uriOfServer, hosts) -> {
                        for (byte[] der : trusted) {
                            if (Arrays.equals(der, encoded(chain.get(0)))) return;
                        }
                        throw new UaException(StatusCodes.Bad_CertificateUntrusted, "the server's certificate is not in the submission");
                    })
                    .setIdentityProvider(anonymous ? AnonymousProvider.INSTANCE : new X509IdentityProvider(own, keys.getPrivate())));
        }
        client.connect();
        return new ServerReader(client, endpoints, endpoint);
    }

    private static byte[] encoded(X509Certificate c) throws UaException {
        try {
            return c.getEncoded();
        } catch (java.security.cert.CertificateEncodingException e) {
            throw new UaException(StatusCodes.Bad_CertificateInvalid, e);
        }
    }

    String endpointUrl() { return used.getEndpointUrl(); }
    String securityMode() { return used.getSecurityMode().name(); }
    String applicationUri() { return used.getServer().getApplicationUri(); }
    int reads() { return reads; }
    int browses() { return browses; }

    /** Every distinct certificate the server's endpoints present. */
    List<byte[]> certificates() {
        List<byte[]> out = new ArrayList<>();
        for (EndpointDescription e : endpoints) {
            byte[] der = e.getServerCertificate() == null ? null : e.getServerCertificate().bytes();
            if (der != null && der.length > 0 && out.stream().noneMatch(o -> Arrays.equals(o, der))) out.add(der);
        }
        return out;
    }

    static String expanded(String namespaceUri, String identifierType, String identifier) {
        String type = switch (identifierType) {
            case "numeric" -> "i";
            case "guid" -> "g";
            case "opaque" -> "b";
            default -> "s";
        };
        return "nsu=" + namespaceUri + ";" + type + "=" + identifier;
    }

    /** The node with this server's index for the namespace, or null when the server does not have the namespace. */
    NodeId node(String expanded) {
        return ExpandedNodeId.parse(expanded).toNodeId(client.getNamespaceTable()).orElse(null);
    }

    record Ask(NodeId node, AttributeId attribute) {}

    List<DataValue> read(List<Ask> asks) throws UaException {
        List<DataValue> out = new ArrayList<>();
        for (int i = 0; i < asks.size(); i += BATCH) {
            List<ReadValueId> part = asks.subList(i, Math.min(asks.size(), i + BATCH)).stream()
                    .map(a -> new ReadValueId(a.node(), a.attribute().uid(), null, QualifiedName.NULL_VALUE)).toList();
            out.addAll(Arrays.asList(client.read(0.0, TimestampsToReturn.Both, part).getResults()));
            reads++;
        }
        return out;
    }

    /** Whether the object has the Method as a component: the pair a Call must name. */
    boolean hasComponent(NodeId object, NodeId method) throws UaException {
        for (ReferenceDescription r : browse(object, HAS_COMPONENT)) {
            if (method.equals(r.getNodeId().toNodeId(client.getNamespaceTable()).orElse(null))) return true;
        }
        return false;
    }

    /** The Method's declared inputs. A Method without an InputArguments property takes none. */
    List<Argument> inputArguments(NodeId method) throws UaException {
        for (ReferenceDescription r : browse(method, HAS_PROPERTY)) {
            if (!"InputArguments".equals(r.getBrowseName().getName())) continue;
            NodeId property = r.getNodeId().toNodeId(client.getNamespaceTable()).orElse(null);
            if (property == null) continue;
            Object v = read(List.of(new Ask(property, AttributeId.Value))).get(0).getValue().getValue();
            List<Argument> out = new ArrayList<>();
            if (v instanceof ExtensionObject[] all) {
                for (ExtensionObject o : all) out.add((Argument) o.decode(client.getStaticEncodingContext()));
            }
            return out;
        }
        return List.of();
    }

    /** Null-safe "nsu=...;i=..." text of a node id, for a report that outlives the server's indexes. */
    String text(NodeId id) {
        try {
            return id.expanded(client.getNamespaceTable()).toParseableString();
        } catch (RuntimeException e) {
            return id.toParseableString();
        }
    }

    private List<ReferenceDescription> browse(NodeId node, NodeId reference) throws UaException {
        List<ReferenceDescription> out = new ArrayList<>();
        BrowseResult r = client.browse(new BrowseDescription(node, BrowseDirection.Forward, reference, true, Unsigned.uint(0), Unsigned.uint(0x3F)));
        browses++;
        while (r != null) {
            if (r.getReferences() != null) out.addAll(Arrays.asList(r.getReferences()));
            if (r.getContinuationPoint() == null || r.getContinuationPoint().isNullOrEmpty()) break;
            r = client.browseNext(false, List.of(r.getContinuationPoint())).getResults()[0];
            browses++;
        }
        return out;
    }

    @Override
    public void close() {
        try {
            client.disconnect();
        } catch (Exception ignore) {
            // The report is already complete.
        }
    }
}
