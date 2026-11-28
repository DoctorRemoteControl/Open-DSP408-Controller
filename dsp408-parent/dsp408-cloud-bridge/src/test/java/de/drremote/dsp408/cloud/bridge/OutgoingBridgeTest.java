package de.drremote.dsp408.cloud.bridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import de.drremote.dsp408.api.*;
import de.drremote.dsp408.cloud.api.CloudModels.*;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class OutgoingBridgeTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "machine-secret-never-in-diagnostics";
    private Harness server;
    private SyntheticDsp device;
    private OutgoingBridge bridge;

    @BeforeEach void setup() throws Exception { server = new Harness(); device = new SyntheticDsp(); }
    @AfterEach void cleanup() { if (bridge != null) bridge.close(); server.close(); }

    // Removing cache-only publication or making a startup physical read breaks this test.
    @Test void publishesChangedCachedControlsAndLatestMetersWithoutDeviceIo() throws Exception {
        start();
        Publication first = take(server.publications);
        Publication second = take(server.publications);
        assertEquals(List.of("main"), first.deviceIds());
        assertEquals(List.of(device.state.get()), first.states());
        assertTrue(second.states().isEmpty());
        assertEquals(List.of(new MeterUpdate("main", device.meters)), second.meters());
        assertTrue(second.sequence() > first.sequence());
        assertEquals(server.installId, server.lastInstall.get());
        assertEquals("Bearer " + TOKEN, server.authorization.get());
        assertEquals(0, device.writes.get());
        assertNull(device.forbidden.get());
    }

    // Losing the ETag, interactive flag or typed result breaks the wire-visible reply.
    @Test void executesOneConditionalWriteAndPreservesTypedResult() throws Exception {
        Command command = server.command(device.state.get().etag());
        server.commands.add(command); start();
        Reply reply = take(server.replies);
        assertEquals(command.id(), reply.commandId());
        assertEquals(device.success, reply.result());
        assertEquals(command.request(), device.request.get());
        assertEquals("\"runtime-a.4\"", device.expectedTag.get());
        assertTrue(device.interactive.get());
        assertNull(reply.errorCode());
        assertEquals(1, device.writes.get());
        assertNull(device.forbidden.get());
    }

    @Test void rejectsExpiredAndUnknownTargetsBeforeTransmission() throws Exception {
        server.commands.add(new Command(server.session.get(), UUID.randomUUID(), "main", "\"runtime-a.4\"",
                System.currentTimeMillis() - 1, request()));
        server.commands.add(new Command(server.session.get(), UUID.randomUUID(), "absent", "\"runtime-a.4\"",
                System.currentTimeMillis() + 2_000, request()));
        start();
        assertEquals("expired", take(server.replies).errorCode());
        assertEquals("unavailable", take(server.replies).errorCode());
        assertEquals(0, device.writes.get());
    }

    @Test void handshakeResponseLatencyCannotExtendCommandDeadline() throws Exception {
        server.sessionDelayMillis = 400;
        server.commands.add(new Command(server.session.get(), UUID.randomUUID(), "main", "\"runtime-a.4\"",
                System.currentTimeMillis() + 200, request()));
        start();
        assertEquals("expired", take(server.replies).errorCode());
        assertEquals(0, device.writes.get());
    }

    @Test void returnsCurrentControlStateForRevisionConflict() throws Exception {
        server.commands.add(server.command("\"old-runtime.4\"")); start();
        Reply reply = take(server.replies);
        assertEquals("revision_conflict", reply.errorCode());
        assertEquals(device.state.get(), reply.current());
        assertEquals(0, device.writes.get());
    }

    @Test void duplicateCommandIdNeverTransmitsTwice() throws Exception {
        Command command = server.command(device.state.get().etag());
        server.commands.add(command); server.commands.add(command); start();
        assertNotNull(take(server.replies).result());
        await(() -> server.polls.get() >= 3);
        assertEquals(1, device.writes.get());
        assertNull(server.replies.poll(100, TimeUnit.MILLISECONDS));
    }

    @Test void uncertainDispatchHoldsDeviceUntilExplicitFullCacheRefresh() throws Exception {
        device.throwOnWrite.set(true); server.commands.add(server.command(device.state.get().etag())); start();
        assertEquals("uncertain", take(server.replies).errorCode());
        device.throwOnWrite.set(false);
        server.commands.add(server.command(device.state.get().etag()));
        assertEquals("uncertain", take(server.replies).errorCode());
        assertEquals(1, device.writes.get());
        device.state.set(state("runtime-a", 5, 2));
        server.commands.add(server.command(device.state.get().etag()));
        assertNotNull(take(server.replies).result());
        assertEquals(2, device.writes.get());
    }

    @Test void uncertainTypedResultAlsoHoldsDeviceUntilRuntimeReplacement() throws Exception {
        device.result.set(new ParameterWriteResultDto("uncertain-write", "main", "out1", "gain", -3.0, -3.0,
                ParameterWriteStatus.UNCERTAIN, false, null, null, "timeout", "No ACK", 1));
        server.commands.add(server.command(device.state.get().etag())); start();
        assertEquals(ParameterWriteStatus.UNCERTAIN, take(server.replies).result().status());
        device.result.set(device.success);
        server.commands.add(server.command(device.state.get().etag()));
        assertEquals("uncertain", take(server.replies).errorCode());
        device.state.set(state("runtime-b", 1, 1));
        server.commands.add(server.command(device.state.get().etag()));
        assertNotNull(take(server.replies).result());
        assertEquals(2, device.writes.get());
    }
    @Test void firstCompletedFullRefreshReleasesAHoldCreatedWithAnEmptyCache() throws Exception {
        device.state.set(new ControlStateDto("main","runtime-a",4,true,List.of(),null,SettingsCacheDto.empty()));
        device.throwOnWrite.set(true);server.commands.add(server.command(device.state.get().etag()));start();
        assertEquals("uncertain",take(server.replies).errorCode());
        device.throwOnWrite.set(false);device.state.set(state("runtime-a",5,1));
        server.commands.add(server.command(device.state.get().etag()));
        assertNotNull(take(server.replies).result());assertEquals(2,device.writes.get());
    }

    @Test void lostReplyIsNotRetriedAndKeepsDeviceHeld() throws Exception {
        server.replyStatus.set(503); server.commands.add(server.command(device.state.get().etag())); start();
        take(server.replies);
        server.replyStatus.set(200);
        server.commands.add(server.command(device.state.get().etag()));
        assertEquals("uncertain", take(server.replies).errorCode());
        assertEquals(1, device.writes.get());
        assertNull(server.replies.poll(300, TimeUnit.MILLISECONDS));
    }

    @Test void disconnectedReplyResponseIsNeverRetried() throws Exception {
        server.replyStatus.set(0); server.commands.add(server.command(device.state.get().etag())); start();
        take(server.replies);
        await(() -> server.polls.get() >= 2);
        server.replyStatus.set(200);
        server.commands.add(server.command(device.state.get().etag()));
        assertEquals("uncertain", take(server.replies).errorCode());
        assertEquals(1, device.writes.get());
        assertNull(server.replies.poll(100, TimeUnit.MILLISECONDS));
    }

    @Test void reconnectFencesOldWriteCallbackAndRepublishesCompleteState() throws Exception {
        device.writeRelease = new CountDownLatch(1);
        server.commands.add(server.command(device.state.get().etag())); start();
        assertTrue(device.writeEntered.await(3, TimeUnit.SECONDS));
        take(server.publications);
        UUID replacement = UUID.randomUUID();
        server.session.set(replacement); server.rejectOldSession.set(true);
        await(() -> server.sessions.get() >= 2);
        device.writeRelease.countDown();
        Publication current;
        do { current = take(server.publications); } while (!current.sessionId().equals(replacement));
        assertEquals(List.of(device.state.get()), current.states());
        assertNull(server.replies.poll(300, TimeUnit.MILLISECONDS));
        assertEquals(1, device.writes.get());
        server.commands.add(server.command(device.state.get().etag()));
        assertEquals("uncertain", take(server.replies).errorCode());
        assertEquals(1, device.writes.get());
    }

    @Test void rejectsOversizedInboundBodyWithoutDispatch() throws Exception {
        server.nextBody.set(" ".repeat(1_048_577)); start();
        await(() -> server.polls.get() >= 2);
        assertEquals(0, device.writes.get());
        server.commands.add(server.command(device.state.get().etag()));
        assertNotNull(take(server.replies).result());
    }

    @Test void oversizedPublicationNeverLeavesConnector() throws Exception {
        device.state.set(new ControlStateDto("main", "runtime-a", 4, true, List.of(), null,
                new SettingsCacheDto("READY", true, 1, 1, List.of(), 1L, 2L, 1, "x".repeat(1_048_577))));
        start(); await(() -> server.polls.get() >= 3);
        assertEquals(0, server.publications.size());
        assertEquals(0, device.writes.get());
    }

    @Test void publicationContainsAtMostThirtyTwoRegisteredDevices() throws Exception {
        device.deviceCount = 40; start();
        Publication publication = take(server.publications);
        assertEquals(32, publication.deviceIds().size());
        assertEquals(32, publication.states().size());
        assertEquals(32, publication.meters().size());
        assertNull(device.forbidden.get());
    }

    @Test void redirectsNeverForwardCredentials() throws Exception {
        server.sessionStatus.set(302); server.redirect.set(server.endpoint() + "/credential-sink"); start();
        await(() -> server.sessions.get() >= 1);
        Thread.sleep(400);
        assertEquals(0, server.redirected.get());
        assertEquals(0, device.writes.get());
    }

    @Test void ignoresDefaultProxySelector() throws Exception {
        ProxySelector original = ProxySelector.getDefault(); AtomicInteger calls = new AtomicInteger();
        ProxySelector.setDefault(new ProxySelector() {
            @Override public List<java.net.Proxy> select(URI uri) { calls.incrementAndGet(); return List.of(new java.net.Proxy(java.net.Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 1))); }
            @Override public void connectFailed(URI uri, SocketAddress address, IOException failure) { }
        });
        try { start(); take(server.publications); assertEquals(0, calls.get()); }
        finally { ProxySelector.setDefault(original); }
    }

    @Test void rejectsPlaintextNonLiteralLoopbackAndCredentialBearingEndpoint() {
        for (String uri : List.of("http://localhost/api/cloud/v1", "http://example.com/api/cloud/v1",
                "http://127.0.0.1.evil.test/api/cloud/v1", "http://user:" + TOKEN + "@127.0.0.1/api/cloud/v1",
                "https://example.com/api/cloud/v1?token=" + TOKEN, "https://example.com/wrong")) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> new OutgoingBridge(device.service, URI.create(uri), UUID.randomUUID(), UUID.randomUUID(), TOKEN));
            assertFalse(failure.toString().contains(TOKEN));
        }
    }

    @Test void authenticationFailureStopsNetworkUntilExplicitRestart() throws Exception {
        server.sessionStatus.set(401); start();
        await(() -> server.sessions.get() == 1);
        Thread.sleep(500);
        assertEquals(1, server.sessions.get());
        assertEquals(0, server.polls.get());
    }

    @Test void closesPromptlyDuringBlockedLongPoll() throws Exception {
        server.blockPoll.set(true); start();
        assertTrue(server.pollEntered.await(3, TimeUnit.SECONDS));
        assertTimeoutPreemptively(Duration.ofSeconds(1), bridge::close);
        int requests = server.polls.get();
        server.pollRelease.countDown();
        Thread.sleep(100);
        assertEquals(requests, server.polls.get());
        assertEquals(0, device.writes.get());
    }

    @Test void cancelsLongPollAtTwelveSecondRequestDeadline() throws Exception {
        server.blockPoll.set(true); start();
        assertTrue(server.pollEntered.await(3, TimeUnit.SECONDS));
        assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
            while (server.sessions.get() < 2) Thread.sleep(20);
        });
        assertEquals(0, device.writes.get());
    }

    @Test void boundsTimeoutWhileResponseBodyIsStalled() throws Exception {
        server.blockBody.set(true); start();
        assertTrue(server.pollEntered.await(3, TimeUnit.SECONDS));
        assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
            while (server.sessions.get() < 2) Thread.sleep(20);
        });
        assertEquals(0, device.writes.get());
    }

    @Test void uncertaintyHoldsHaveBoundedCapacityAcrossRegistryChurn() throws Exception {
        device.throwOnWrite.set(true); start(); take(server.publications);
        for (int index = 0; index < 33; index++) {
            device.deviceOffset = index;
            String id = index == 0 ? "main" : "device-" + index;
            server.commands.add(new Command(server.session.get(), UUID.randomUUID(), id, device.state.get().etag(),
                    System.currentTimeMillis() + 2_000, request()));
            assertEquals(index == 32 ? "unavailable" : "uncertain", take(server.replies).errorCode());
        }
        assertEquals(32, device.writes.get());
    }

    @Test void configuredComponentOwnsOutgoingConnectionLifecycle() throws Exception {
        try (CloudBridgeComponent component = new CloudBridgeComponent(device.service, configuration(true, server.endpoint().toString()))) {
            take(server.publications);
        }
        Thread.sleep(50);
        int count = server.polls.get();
        Thread.sleep(100);
        assertEquals(count, server.polls.get());
    }

    @Test void componentRequiresExplicitEnablement() throws Exception {
        try (CloudBridgeComponent component = new CloudBridgeComponent(device.service, configuration(false, ""))) {
            Thread.sleep(100);
            assertEquals(0, server.sessions.get());
            assertEquals(0, device.writes.get());
        }
    }

    @Test void componentConfigurationErrorsNeverDiscloseCredentialBearingInputs() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> new CloudBridgeComponent(device.service, configuration(true, "invalid " + TOKEN)));
        assertFalse(failure.toString().contains(TOKEN));
        assertNull(failure.getCause());
    }

    private CloudBridgeComponent.Configuration configuration(boolean enabled, String endpoint) {
        return (CloudBridgeComponent.Configuration) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{CloudBridgeComponent.Configuration.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "enabled" -> enabled;
                    case "endpoint" -> endpoint;
                    case "bridgeId" -> server.bridgeId.toString();
                    case "installId" -> server.installId.toString();
                    case "token" -> TOKEN;
                    case "annotationType" -> CloudBridgeComponent.Configuration.class;
                    default -> method.getDefaultValue();
                });
    }

    private void start() { bridge = new OutgoingBridge(device.service, server.endpoint(), server.bridgeId, server.installId, TOKEN); bridge.start(); }
    private static ParameterWriteRequestDto request() { return new ParameterWriteRequestDto("out1", "gain", -3.0, false); }
    private static ControlStateDto state(String instance, long revision, long generation) {
        return new ControlStateDto("main", instance, revision, true, List.of(), null,
                new SettingsCacheDto("READY", true, 1, 1, List.of(), 1L, 2L + generation, generation, "Ready"));
    }
    private static <T> T take(BlockingQueue<T> queue) throws InterruptedException { T value = queue.poll(4, TimeUnit.SECONDS); assertNotNull(value, "Expected connector activity"); return value; }
    private static void await(BooleanSupplier condition) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!condition.getAsBoolean() && System.nanoTime() < until) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), "Expected connector activity");
    }

    /** Replaces only the external DSP boundary: every physical operation is forbidden. */
    private static final class SyntheticDsp {
        final AtomicReference<ControlStateDto> state = new AtomicReference<>(state("runtime-a", 4, 1));
        final MeterStateDto meters = new MeterStateDto(List.of(), 1, true, "synthetic");
        final ParameterWriteResultDto success = new ParameterWriteResultDto("device-request", "main", "out1", "gain", -3.0, -3.0,
                ParameterWriteStatus.ACKNOWLEDGED, true, true, null, null, "ACK", 1);
        final AtomicReference<ParameterWriteResultDto> result = new AtomicReference<>(success);
        final AtomicInteger writes = new AtomicInteger();
        final AtomicReference<String> forbidden = new AtomicReference<>(), expectedTag = new AtomicReference<>();
        final AtomicReference<ParameterWriteRequestDto> request = new AtomicReference<>();
        final AtomicBoolean interactive = new AtomicBoolean(), throwOnWrite = new AtomicBoolean();
        final CountDownLatch writeEntered = new CountDownLatch(1);
        volatile CountDownLatch writeRelease = new CountDownLatch(0);
        volatile int deviceCount = 1, deviceOffset;
        final DspService service = (DspService) Proxy.newProxyInstance(DspService.class.getClassLoader(), new Class<?>[]{DspService.class}, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "getDeviceRegistry" -> new DspDeviceRegistryDto("synthetic", false,
                        java.util.stream.IntStream.range(deviceOffset, deviceOffset + deviceCount).mapToObj(i -> new DspDeviceDefinitionDto(i == 0 ? "main" : "device-" + i, "127.0.0.1", 9000 + i, "auto", false)).toList());
                case "forDsp" -> { if (!args[0].equals("main") && !args[0].toString().startsWith("device-")) throw new DspDeviceNotFoundException("Unknown"); yield proxy; }
                case "getControlState" -> state.get();
                case "getMeters" -> meters;
                case "writeParameterConditional" -> {
                    if (!state.get().etag().equals(args[1])) throw new DspControlConflictException(state.get());
                    request.set((ParameterWriteRequestDto) args[0]); expectedTag.set((String) args[1]); interactive.set((Boolean) args[2]);
                    writes.incrementAndGet(); writeEntered.countDown(); writeRelease.await();
                    if (throwOnWrite.get()) throw new IOException("Synthetic dispatch failed: " + TOKEN);
                    yield result.get();
                }
                case "toString" -> "SyntheticDsp";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> { forbidden.set(method.getName()); throw new AssertionError("Physical operation forbidden: " + method.getName()); }
            };
        });
    }

    private static final class Harness implements AutoCloseable {
        final UUID bridgeId = UUID.randomUUID(), installId = UUID.randomUUID();
        final AtomicReference<UUID> session = new AtomicReference<>(UUID.randomUUID()), lastInstall = new AtomicReference<>();
        final AtomicInteger sessions = new AtomicInteger(), polls = new AtomicInteger(), redirected = new AtomicInteger();
        final AtomicInteger sessionStatus = new AtomicInteger(200), replyStatus = new AtomicInteger(200);
        final AtomicReference<String> authorization = new AtomicReference<>(), redirect = new AtomicReference<>(), nextBody = new AtomicReference<>();
        final AtomicBoolean rejectOldSession = new AtomicBoolean(), blockPoll = new AtomicBoolean(), blockBody = new AtomicBoolean();
        volatile long sessionDelayMillis;
        final CountDownLatch pollEntered = new CountDownLatch(1), pollRelease = new CountDownLatch(1);
        final BlockingQueue<Publication> publications = new LinkedBlockingQueue<>();
        final BlockingQueue<Command> commands = new LinkedBlockingQueue<>();
        final BlockingQueue<Reply> replies = new LinkedBlockingQueue<>();
        final ExecutorService executor = Executors.newCachedThreadPool();
        final HttpServer http;
        Harness() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); http.setExecutor(executor);
            http.createContext("/", this::handle); http.start();
        }
        URI endpoint() { return URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/api/cloud/v1"); }
        Command command(String etag) { return new Command(session.get(), UUID.randomUUID(), "main", etag, System.currentTimeMillis() + 2_000, request()); }
        void handle(HttpExchange exchange) throws IOException {
            try {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                String path = exchange.getRequestURI().getPath();
                if (path.endsWith("/session")) {
                    sessions.incrementAndGet(); lastInstall.set(UUID.fromString(JSON.readTree(exchange.getRequestBody()).get("installId").asText()));
                    if (redirect.get() != null) exchange.getResponseHeaders().set("Location", redirect.get());
                    Session handshake = new Session(session.get(), System.currentTimeMillis());
                    if (sessionDelayMillis > 0) Thread.sleep(sessionDelayMillis);
                    send(exchange, sessionStatus.get(), handshake);
                } else if (path.endsWith("/publish")) {
                    Publication publication = JSON.readValue(exchange.getRequestBody(), Publication.class);
                    if (rejectOldSession.get() && !publication.sessionId().equals(session.get())) send(exchange, 409, Map.of());
                    else { publications.add(publication); send(exchange, 200, Map.of()); }
                } else if (path.endsWith("/next")) {
                    polls.incrementAndGet(); pollEntered.countDown(); if (blockPoll.get()) pollRelease.await(15, TimeUnit.SECONDS);
                    if (blockBody.get()) {
                        exchange.sendResponseHeaders(200, 100); exchange.getResponseBody().write(' '); exchange.getResponseBody().flush();
                        pollRelease.await(20, TimeUnit.SECONDS); return;
                    }
                    if (rejectOldSession.get() && !exchange.getRequestURI().getQuery().equals("sessionId=" + session.get())) { send(exchange, 409, Map.of()); return; }
                    String body = nextBody.getAndSet(null);
                    if (body != null) { sendBytes(exchange, 200, body.getBytes(StandardCharsets.UTF_8)); return; }
                    Command command = commands.poll(50, TimeUnit.MILLISECONDS);
                    if (command == null) sendBytes(exchange, 204, new byte[0]); else send(exchange, 200, command);
                } else if (path.endsWith("/reply")) {
                    replies.add(JSON.readValue(exchange.getRequestBody(), Reply.class));
                    if (replyStatus.get() != 0) send(exchange, replyStatus.get(), Map.of());
                }
                else { redirected.incrementAndGet(); send(exchange, 200, Map.of()); }
            } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        }
        private void send(HttpExchange exchange, int status, Object value) throws IOException { sendBytes(exchange, status, JSON.writeValueAsBytes(value)); }
        private void sendBytes(HttpExchange exchange, int status, byte[] body) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, status == 204 ? -1 : body.length);
            if (status != 204) exchange.getResponseBody().write(body);
        }
        @Override public void close() { pollRelease.countDown(); http.stop(0); executor.shutdownNow(); }
    }
}
