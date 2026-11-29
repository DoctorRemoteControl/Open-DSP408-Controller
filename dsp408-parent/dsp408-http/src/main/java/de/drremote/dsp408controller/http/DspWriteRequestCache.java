package de.drremote.dsp408controller.http;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Servlet-local delivery protection; completed outcomes and failures are retained. */
final class DspWriteRequestCache<T> {
    private static final int CAPACITY = 4096;
    private static final long COMPLETED_TTL_NANOS = TimeUnit.MINUTES.toNanos(2);
    private final Map<String, Entry<T>> entries = new HashMap<>();
    private final LongSupplier clock;

    DspWriteRequestCache() {
        this(System::nanoTime);
    }

    DspWriteRequestCache(LongSupplier clock) {
        this.clock = clock;
    }

    T execute(String key, String dspId, Object request,
                                   WriteOperation<T> operation) throws Exception {
        return execute(key, dspId, null, request, operation);
    }

    T execute(String key, String dspId, Object targetIdentity,
                                   Object request, WriteOperation<T> operation) throws Exception {
        return execute(key, dspId, targetIdentity, null, null, request, operation);
    }

    T execute(String key, String dspId, Object targetIdentity, String instanceId,
                                   String condition, Object request,
                                   WriteOperation<T> operation) throws Exception {
        Entry<T> entry;
        boolean owner;
        synchronized (entries) {
            long now = clock.getAsLong();
            entries.values().removeIf(existing -> existing.completed
                    && now - existing.completedAt >= COMPLETED_TTL_NANOS);
            entry = entries.get(key);
            owner = entry == null;
            if (owner) {
                if (entries.size() >= CAPACITY) {
                    throw new RejectedExecutionException("Write request cache is full. Try again later.");
                }
                entry = new Entry<>(dspId, targetIdentity, instanceId, condition, request);
                entries.put(key, entry);
            } else if (!Objects.equals(entry.dspId, dspId) || entry.targetIdentity != targetIdentity
                    || !Objects.equals(entry.instanceId, instanceId) || !Objects.equals(entry.condition, condition)
                    || !entry.request.equals(request)) {
                throw new IllegalStateException("Idempotency-Key was already used for another write request.");
            }
        }

        // Device I/O and duplicate waiting must never hold the admission lock.
        if (owner) {
            try {
                entry.outcome.complete(Objects.requireNonNull(operation.execute(), "Write result is required."));
            } catch (Exception | Error failure) {
                entry.outcome.completeExceptionally(failure);
            } finally {
                synchronized (entries) {
                    entry.completedAt = clock.getAsLong();
                    entry.completed = true;
                }
            }
        }
        return await(entry.outcome);
    }

    private static <T> T await(CompletableFuture<T> outcome)
            throws Exception {
        try {
            return outcome.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("Unexpected write request failure.", cause);
        }
    }

    @FunctionalInterface
    interface WriteOperation<T> {
        T execute() throws Exception;
    }

    private static final class Entry<T> {
        final String dspId;
        final Object targetIdentity;
        final String instanceId;
        final String condition;
        final Object request;
        final CompletableFuture<T> outcome = new CompletableFuture<>();
        long completedAt;
        boolean completed;

        Entry(String dspId, Object targetIdentity, String instanceId, String condition,
                Object request) {
            this.dspId = dspId;
            this.targetIdentity = targetIdentity;
            this.instanceId = instanceId;
            this.condition = condition;
            this.request = request;
        }
    }
}
