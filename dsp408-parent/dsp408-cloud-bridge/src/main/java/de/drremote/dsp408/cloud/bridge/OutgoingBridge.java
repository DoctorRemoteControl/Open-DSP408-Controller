package de.drremote.dsp408.cloud.bridge;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.drremote.dsp408.api.*;
import de.drremote.dsp408.cloud.api.CloudModels.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Opt-in, outgoing-only connector. All telemetry comes from cached getters.
 * An uncertain dispatch (including an unconfirmed reply) holds that DSP across
 * cloud reconnections. A new actual runtime instance, or a ready full-cache
 * generation with a later completion time, is required to release the hold.
 * Ordinary control revisions, meter updates and cloud sessions do not release it.
 * At most 32 unresolved device holds are retained; registry churn cannot evict
 * one to grant another write. Commands then fail unavailable until a held DSP
 * presents a full refresh or new runtime identity.
 *
 * <p>The server deadline is checked immediately before entering the existing
 * conditional-write API with interactive admission. That API owns physical I/O;
 * this connector cannot cancel an operation already entered there. Neither a
 * delayed result nor an unknown outcome grants permission to resend a write.</p>
 */
public final class OutgoingBridge implements AutoCloseable {
    private static final int MAX_BODY = 1_048_576;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(12);
    private static final ProxySelector DIRECT = new ProxySelector() {
        @Override public List<Proxy> select(URI uri) { return List.of(Proxy.NO_PROXY); }
        @Override public void connectFailed(URI uri, SocketAddress address, IOException failure) { }
    };
    private final ObjectMapper json = new ObjectMapper(JsonFactory.builder().streamReadConstraints(
            StreamReadConstraints.builder().maxNestingDepth(100).maxStringLength(MAX_BODY).build()).build());
    private final DspService dsp;
    private final URI bridgeEndpoint;
    private final UUID installId;
    private final String token;
    private final ExecutorService workers = Executors.newFixedThreadPool(2, daemonFactory("dsp408-cloud-bridge"));
    private final ExecutorService httpWorkers = Executors.newFixedThreadPool(2, daemonFactory("dsp408-cloud-http"));
    private final HttpClient http;
    private final AtomicBoolean started = new AtomicBoolean(), closed = new AtomicBoolean(), authenticated = new AtomicBoolean(true);
    private final AtomicReference<Generation> current = new AtomicReference<>();
    // Only the poll/dispatch worker accesses these bounded maps.
    private final Map<UUID, Long> seen = new LinkedHashMap<>();
    private final Map<String, Hold> holds = new HashMap<>();

    public OutgoingBridge(DspService dsp, URI endpoint, UUID bridgeId, UUID installId, String token) {
        this.dsp = Objects.requireNonNull(dsp, "DSP service is required.");
        validateEndpoint(endpoint);
        Objects.requireNonNull(bridgeId, "Bridge id is required.");
        this.installId = Objects.requireNonNull(installId, "Installation id is required.");
        if (token == null || token.isBlank() || token.length() > 8192
                || token.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new IllegalArgumentException("A machine credential is required.");
        }
        this.token = token;
        String base = endpoint.toASCIIString().replaceAll("/$", "");
        this.bridgeEndpoint = URI.create(base + "/bridges/" + bridgeId);
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(DIRECT)
                .version(HttpClient.Version.HTTP_1_1).executor(httpWorkers).build();
    }

    /** Starts two independent loops; neither construction nor startup connects a DSP. */
    public void start() {
        if (closed.get()) throw new IllegalStateException("The cloud bridge is closed.");
        if (started.compareAndSet(false, true)) {
            workers.submit(this::publicationLoop);
            workers.submit(this::pollLoop);
        }
    }

    private boolean active() { return !closed.get() && authenticated.get() && !Thread.currentThread().isInterrupted(); }

    private void publicationLoop() {
        while (active()) {
            long tick = System.nanoTime();
            Generation generation = current.get();
            try {
                if (generation == null) {
                    long handshakeStarted = System.nanoTime();
                    Response response = request("/session", Map.of("installId", installId));
                    if (response.status == 401) { stopAuthentication(); break; }
                    if (response.status != 200) { pause(1_000); continue; }
                    Session session = json.readValue(response.body, Session.class);
                    if (session.id() == null || session.serverTimeEpochMs() <= 0) throw new IOException("Invalid cloud session.");
                    // Count the complete handshake round trip against command freshness.
                    // A delayed response must never extend a server-issued deadline.
                    generation = new Generation(session, handshakeStarted);
                    if (!active() || !current.compareAndSet(null, generation)) continue;
                }
                List<String> ids = registeredIds();
                List<ControlStateDto> states = new ArrayList<>();
                List<MeterUpdate> meters = new ArrayList<>();
                Map<String, ControlStateDto> snapshots = new HashMap<>();
                for (String id : ids) {
                    DspService target = dsp.forDsp(id);
                    ControlStateDto state = target.getControlState();
                    snapshots.put(id, state);
                    if (!state.equals(generation.published.get(id))) states.add(state);
                    meters.add(new MeterUpdate(id, target.getMeters()));
                }
                if (current.get() != generation || !active()) continue;
                Publication publication = new Publication(generation.session.id(), ++generation.sequence, ids, states, meters);
                Response response = request("/publish", publication);
                if (handleStatus(generation, response.status)) {
                    generation.published.clear(); generation.published.putAll(snapshots);
                }
            } catch (InterruptedException failure) { Thread.currentThread().interrupt(); break; }
            catch (Exception failure) {
                // Remote payloads, transport errors and DSP diagnostics may contain secrets.
                // They are deliberately never logged or reflected into protocol replies.
                pause(1_000);
            }
            long remaining = 250 - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tick);
            if (remaining > 0) pause(remaining);
        }
    }

    private List<String> registeredIds() {
        return dsp.getDeviceRegistry().devices().stream().map(DspDeviceDefinitionDto::id).distinct().limit(32).toList();
    }

    private void pollLoop() {
        while (active()) {
            Generation generation = current.get();
            if (generation == null) { pause(50); continue; }
            try {
                Response response = request("/next?sessionId=" + generation.session.id(), null);
                if (!handleStatus(generation, response.status)) { pause(250); continue; }
                if (response.status == 204) { pause(25); continue; }
                if (response.status != 200) { pause(1_000); continue; }
                Command command = json.readValue(response.body, Command.class);
                execute(generation, command);
            } catch (InterruptedException failure) { Thread.currentThread().interrupt(); break; }
            catch (Exception failure) { current.compareAndSet(generation, null); pause(1_000); }
        }
    }

    private void execute(Generation generation, Command command) throws InterruptedException {
        if (!active() || current.get() != generation || !generation.session.id().equals(command.sessionId()) || command.id() == null) return;
        long nowNanos = System.nanoTime();
        seen.values().removeIf(until -> until < nowNanos);
        if (seen.containsKey(command.id())) return; // A redelivery is never another write or reply retry.
        if (seen.size() >= 512) { sendReply(generation, error(command, "unavailable", null), null); return; }
        seen.put(command.id(), nowNanos + TimeUnit.SECONDS.toNanos(120));
        if (command.expiresAtEpochMs() <= generation.serverNow()) { sendReply(generation, error(command, "expired", null), null); return; }
        if (command.dspId() == null || command.request() == null || command.expectedEtag() == null
                || !command.expectedEtag().matches("\"[^\"\\r\\n]{1,200}\"")) {
            sendReply(generation, error(command, "unavailable", null), null); return;
        }
        DspService target;
        ControlStateDto before;
        try {
            if (!registeredIds().contains(command.dspId())) throw new IllegalArgumentException();
            target = dsp.forDsp(command.dspId());
            before = target.getControlState();
            if (!before.connected()) { sendReply(generation, error(command, "unavailable", before), null); return; }
        } catch (RuntimeException failure) { sendReply(generation, error(command, "unavailable", null), null); return; }
        Hold held = holds.get(command.dspId());
        if (held != null && !held.releasedBy(before)) { sendReply(generation, error(command, "uncertain", before), null); return; }
        holds.remove(command.dspId());
        // Registry membership may churn. Preserve existing holds rather than evicting
        // one and silently granting permission to write that unresolved device again.
        if (holds.size() >= 32) { sendReply(generation, error(command, "unavailable", before), null); return; }
        if (!before.etag().equals(command.expectedEtag())) { sendReply(generation, error(command, "revision_conflict", before), null); return; }
        // Recheck after cached admission, immediately before invoking the sole mutation API.
        if (!active() || current.get() != generation) return;
        if (command.expiresAtEpochMs() <= generation.serverNow()) { sendReply(generation, error(command, "expired", before), null); return; }
        Hold potentialDispatch = new Hold(before);
        Reply reply;
        try {
            ParameterWriteResultDto result = target.writeParameterConditional(command.request(), command.expectedEtag(), true);
            if (result == null) throw new IOException("No dispatch result.");
            reply = new Reply(command.sessionId(), command.id(), command.dspId(), result, null, null);
            if (result.status() == ParameterWriteStatus.UNCERTAIN || result.transmitted() == null) holds.put(command.dspId(), potentialDispatch);
            if (Boolean.FALSE.equals(result.transmitted())) potentialDispatch = null;
        } catch (DspControlConflictException conflict) { reply = error(command, "revision_conflict", conflict.currentState()); potentialDispatch = null; }
        catch (UnsupportedOperationException unavailable) { reply = error(command, "unavailable", null); potentialDispatch = null; }
        catch (Exception failure) { holds.put(command.dspId(), potentialDispatch); reply = error(command, "uncertain", null); }
        sendReply(generation, reply, potentialDispatch);
    }

    private Reply error(Command command, String code, ControlStateDto state) {
        return new Reply(command.sessionId(), command.id(), command.dspId(), null, code, state);
    }

    private void sendReply(Generation generation, Reply reply, Hold potentialDispatch) throws InterruptedException {
        if (!active() || current.get() != generation) {
            if (potentialDispatch != null) holds.put(reply.dspId(), potentialDispatch);
            return;
        }
        boolean accepted = false;
        try { accepted = handleStatus(generation, request("/reply", reply).status); }
        catch (InterruptedException failure) { throw failure; }
        catch (Exception failure) { /* No reply retry: acceptance may already have happened. */ }
        finally {
            if ((!accepted || current.get() != generation) && potentialDispatch != null) holds.put(reply.dspId(), potentialDispatch);
            if (!accepted) current.compareAndSet(generation, null);
        }
    }

    private boolean handleStatus(Generation generation, int status) {
        if (status == 401) { stopAuthentication(); return false; }
        if (status == 409) { current.compareAndSet(generation, null); return false; }
        return status >= 200 && status < 300;
    }

    private void stopAuthentication() { authenticated.set(false); current.set(null); }

    private Response request(String suffix, Object body) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(bridgeEndpoint.toASCIIString() + suffix))
                .timeout(REQUEST_TIMEOUT).header("Authorization", "Bearer " + token).header("Accept", "application/json");
        if (body == null) builder.GET();
        else {
            LimitedBytes serialized = new LimitedBytes(); json.writeValue(serialized, body);
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(serialized.bytes()));
        }
        CompletableFuture<HttpResponse<byte[]>> operation = http.sendAsync(builder.build(),
                info -> new LimitedSubscriber(info.headers().firstValueAsLong("Content-Length").orElse(-1)));
        try {
            // HttpRequest.timeout alone can expire at headers rather than full body completion.
            HttpResponse<byte[]> response = operation.get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return new Response(response.statusCode(), response.body());
        } catch (TimeoutException timeout) {
            operation.cancel(true);
            throw new HttpTimeoutException("Cloud response timed out.");
        } catch (InterruptedException interrupted) {
            operation.cancel(true); throw interrupted;
        } catch (ExecutionException failure) {
            throw new IOException("Cloud request failed.");
        }
    }

    private static void validateEndpoint(URI endpoint) {
        if (endpoint == null || endpoint.getHost() == null || endpoint.getRawUserInfo() != null
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                || !("/api/cloud/v1".equals(endpoint.getRawPath()) || "/api/cloud/v1/".equals(endpoint.getRawPath()))
                || !("https".equalsIgnoreCase(endpoint.getScheme()) || ("http".equalsIgnoreCase(endpoint.getScheme()) && literalLoopback(endpoint.getHost())))) {
            throw new IllegalArgumentException("Cloud endpoint must use HTTPS and the /api/cloud/v1 base path; HTTP is allowed only for literal loopback.");
        }
    }

    private static boolean literalLoopback(String host) {
        if (host.equals("[::1]") || host.equals("::1") || host.equals("[0:0:0:0:0:0:0:1]")) return true;
        if (!host.matches("127(?:\\.[0-9]{1,3}){3}")) return false;
        return Arrays.stream(host.split("\\.")).allMatch(part -> Integer.parseInt(part) <= 255);
    }

    private static ThreadFactory daemonFactory(String name) {
        AtomicInteger number = new AtomicInteger();
        return task -> { Thread thread = new Thread(task, name + "-" + number.incrementAndGet()); thread.setDaemon(true); return thread; };
    }
    private static void pause(long millis) { try { Thread.sleep(millis); } catch (InterruptedException failure) { Thread.currentThread().interrupt(); } }

    /** Does not wait for HTTP completion or a potentially blocked external DSP provider. */
    @Override public void close() {
        if (closed.compareAndSet(false, true)) {
            current.set(null); workers.shutdownNow(); http.shutdownNow(); httpWorkers.shutdownNow();
        }
    }

    private record Response(int status, byte[] body) { }
    private static final class Generation {
        final Session session;
        final long openedAtNanos;
        final Map<String, ControlStateDto> published = new HashMap<>();
        long sequence;
        Generation(Session session, long openedAtNanos) { this.session = session; this.openedAtNanos = openedAtNanos; }
        long serverNow() { return session.serverTimeEpochMs() + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - openedAtNanos); }
    }
    private record Hold(String instanceId, long generation, Long completedAt) {
        Hold(ControlStateDto state) { this(state.instanceId(), state.settingsCache() == null ? Long.MAX_VALUE : state.settingsCache().generation(),
                state.settingsCache() == null ? null : state.settingsCache().completedAtEpochMs()); }
        boolean releasedBy(ControlStateDto state) {
            if (!instanceId.equals(state.instanceId())) return true;
            SettingsCacheDto cache = state.settingsCache();
            return cache != null && cache.ready() && cache.generation() > generation && cache.completedAtEpochMs() != null
                    && (completedAt == null || cache.completedAtEpochMs() > completedAt);
        }
    }
    private static final class LimitedBytes extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        @Override public void write(int value) throws IOException { check(1); bytes.write(value); }
        @Override public void write(byte[] value, int offset, int length) throws IOException { check(length); bytes.write(value, offset, length); }
        private void check(int count) throws IOException { if (count > MAX_BODY - bytes.size()) throw new IOException("Cloud body exceeds limit."); }
        byte[] bytes() { return bytes.toByteArray(); }
    }
    private static final class LimitedSubscriber implements HttpResponse.BodySubscriber<byte[]> {
        final CompletableFuture<byte[]> body = new CompletableFuture<>();
        final LimitedBytes bytes = new LimitedBytes();
        final long declaredSize;
        Flow.Subscription subscription;
        LimitedSubscriber(long declaredSize) { this.declaredSize = declaredSize; }
        @Override public CompletionStage<byte[]> getBody() { return body; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (declaredSize > MAX_BODY) { subscription.cancel(); body.completeExceptionally(new IOException("Cloud body exceeds limit.")); }
            else subscription.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            try {
                for (ByteBuffer buffer : buffers) {
                    int count = buffer.remaining(); bytes.check(count);
                    byte[] chunk = new byte[count]; buffer.get(chunk); bytes.write(chunk);
                }
                subscription.request(1);
            } catch (IOException failure) { subscription.cancel(); body.completeExceptionally(failure); }
        }
        @Override public void onError(Throwable failure) { body.completeExceptionally(failure); }
        @Override public void onComplete() { body.complete(bytes.bytes()); }
    }
}
