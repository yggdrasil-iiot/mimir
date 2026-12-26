package yggdrasil.mimir.preflight;

import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.server.AddressSpace;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.methods.AbstractMethodInvocationHandler;
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.CertificateGroup;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultApplicationGroup;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.MemoryCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.MemoryCertificateStore;
import org.eclipse.milo.opcua.stack.core.security.MemoryTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.RsaSha256CertificateFactory;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.Argument;
import org.eclipse.milo.opcua.stack.core.types.structured.BuildInfo;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** A small OPC UA server for one tool, with good and bad nodes. {@code changes} counts every write and call it receives. */
final class PlantServer implements AutoCloseable {

    static final String URI = "urn:test:plant";
    static final String NS = "urn:test:plant:nodes";
    private static final String IJT = "http://opcfoundation.org/UA/IJT/Base/";

    record Identity(KeyPair keys, X509Certificate certificate) {
        Path save(Path file) throws Exception {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setKeyEntry("me", keys.getPrivate(), new char[0], new Certificate[] {certificate});
            try (var out = Files.newOutputStream(file)) {
                store.store(out, new char[0]);
            }
            return file;
        }
    }

    static Identity selfSigned(String uri) throws Exception {
        KeyPair keys = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
        return new Identity(keys, certificate(keys, uri));
    }

    private static X509Certificate certificate(KeyPair keys, String uri) throws Exception {
        return new SelfSignedCertificateBuilder(keys).setCommonName("test").setApplicationUri(uri)
                .setSignatureAlgorithm(SelfSignedCertificateBuilder.SA_SHA256_RSA).build();
    }

    final AtomicInteger changes = new AtomicInteger();
    private OpcUaServer server;
    private Nodes nodes;
    private X509Certificate certificate;
    private int port;

    String url() {
        return "opc.tcp://localhost:" + port;
    }

    byte[] certificate() {
        try {
            return certificate.getEncoded();
        } catch (java.security.cert.CertificateEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    PlantServer start() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        CertificateGroup group = DefaultApplicationGroup.createAndInitialize(new MemoryTrustListManager(), new MemoryCertificateStore(),
                new RsaSha256CertificateFactory() {
                    @Override
                    protected X509Certificate[] createRsaSha256CertificateChain(KeyPair keys) throws Exception {
                        return new X509Certificate[] {PlantServer.certificate(keys, URI)};
                    }
                }, new CertificateValidator.InsecureCertificateValidator());
        certificate = group.getCertificateChain(group.getSupportedCertificateTypeIds().get(0)).orElseThrow()[0];
        Set<EndpointConfig> endpoints = new LinkedHashSet<>();
        for (SecurityPolicy policy : List.of(SecurityPolicy.None, SecurityPolicy.Basic256Sha256)) {
            endpoints.add(EndpointConfig.newBuilder().setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
                    // The host a client is told is one it cannot resolve, as plant servers often do.
                    .setBindAddress("localhost").setBindPort(port).setHostname("plc-7.invalid").setPath("").setCertificate(certificate)
                    .setSecurityPolicy(policy)
                    .setSecurityMode(policy == SecurityPolicy.None ? MessageSecurityMode.None : MessageSecurityMode.SignAndEncrypt)
                    .addTokenPolicies(new UserTokenPolicy("anonymous", UserTokenType.Anonymous, null, null, null)).build());
        }
        server = new OpcUaServer(OpcUaServerConfig.builder().setApplicationUri(URI).setProductUri(URI)
                .setApplicationName(LocalizedText.english("plant")).setEndpoints(endpoints)
                .setBuildInfo(new BuildInfo(URI, "test", "plant", "1", "", DateTime.now()))
                .setCertificateManager(new DefaultCertificateManager(new MemoryCertificateQuarantine(), List.of(group)))
                .setIdentityValidator(AnonymousIdentityValidator.INSTANCE).build(),
                profile -> new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()));
        server.getNamespaceTable().add(IJT);
        nodes = new Nodes(server);
        nodes.startup();
        server.startup().get(30, TimeUnit.SECONDS);
        return this;
    }

    @Override
    public void close() {
        nodes.shutdown();
        try {
            server.shutdown().get(10, TimeUnit.SECONDS);
        } catch (Exception ignore) {
            // The test is over.
        }
    }

    private final class Nodes extends ManagedNamespaceWithLifecycle {

        Nodes(OpcUaServer server) {
            super(server, NS);
            getLifecycleManager().addStartupTask(this::create);
        }

        private void create() {
            object("T1");
            UaObjectNode joining = object("T1/Joining");
            // A source time ahead of the test keeps the good values fresh without a scan.
            DateTime fresh = new DateTime(Date.from(Instant.now().plus(Duration.ofMinutes(10))));
            DateTime old = new DateTime(Date.from(Instant.now().minus(Duration.ofHours(1))));
            variable("T1.Torque", NodeIds.Double, 1.5, StatusCode.GOOD, fresh);
            variable("T1.UnitId", NodeIds.String, "u1", StatusCode.GOOD, fresh);
            variable("T1.Old", NodeIds.Double, 1.5, StatusCode.GOOD, old);
            variable("T1.Untimed", NodeIds.Double, 1.5, StatusCode.GOOD, null);
            variable("T1.Broken", NodeIds.Double, 1.5, new StatusCode(StatusCodes.Bad_SensorFailure), fresh);
            NodeId identification = new NodeId(getServer().getNamespaceTable().getIndex(IJT), Unsigned.uint(3029));
            Argument[] select = {argument("productInstanceUri", NodeIds.String), argument("joiningProcessIdentification", identification)};
            method(joining, "Select", true, select);
            method(joining, "Locked", false, select);
            method(joining, "Reset", true, argument("delay", NodeIds.Double));
        }

        private Argument argument(String name, NodeId type) {
            return new Argument(name, type, -1, null, LocalizedText.NULL_VALUE);
        }

        private UaObjectNode object(String id) {
            return new UaObjectNode.UaObjectNodeBuilder(getNodeContext()).setNodeId(newNodeId(id)).setBrowseName(newQualifiedName(id))
                    .setDisplayName(LocalizedText.english(id)).setTypeDefinition(NodeIds.BaseObjectType).buildAndAdd();
        }

        private void variable(String id, NodeId type, Object value, StatusCode status, DateTime at) {
            UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(getNodeContext()).setNodeId(newNodeId(id))
                    .setBrowseName(newQualifiedName(id)).setDisplayName(LocalizedText.english(id)).setDataType(type)
                    .setTypeDefinition(NodeIds.BaseDataVariableType)
                    // Writable: the server drops a write to a read-only node before it could be counted.
                    .setAccessLevel(AccessLevel.READ_WRITE).setUserAccessLevel(AccessLevel.READ_WRITE).build();
            node.setValue(new DataValue(new Variant(value), status, at, DateTime.now()));
            getNodeManager().addNode(node);
        }

        private void method(UaObjectNode owner, String name, boolean executable, Argument... inputs) {
            UaMethodNode node = new UaMethodNode.UaMethodNodeBuilder(getNodeContext()).setNodeId(newNodeId("T1/Joining." + name))
                    .setBrowseName(newQualifiedName(name)).setDisplayName(LocalizedText.english(name))
                    .setExecutable(executable).setUserExecutable(executable).build();
            node.setInputArguments(inputs);
            node.setInvocationHandler(new AbstractMethodInvocationHandler(node) {
                @Override
                public Argument[] getInputArguments() {
                    return inputs;
                }

                @Override
                public Argument[] getOutputArguments() {
                    return new Argument[0];
                }

                @Override
                protected Variant[] invoke(InvocationContext context, Variant[] values) {
                    changes.incrementAndGet();
                    return new Variant[0];
                }
            });
            getNodeManager().addNode(node);
            owner.addComponent(node);
        }

        @Override
        public List<StatusCode> write(AddressSpace.WriteContext context, List<WriteValue> values) {
            changes.addAndGet(values.size());
            return super.write(context, values);
        }

        @Override
        public void onDataItemsCreated(List<DataItem> items) { }

        @Override
        public void onDataItemsModified(List<DataItem> items) { }

        @Override
        public void onDataItemsDeleted(List<DataItem> items) { }

        @Override
        public void onMonitoringModeChanged(List<MonitoredItem> items) { }
    }
}
