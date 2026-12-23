package net.mysterria.delivery.domain.delivery.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonIOException;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.ToNumberPolicy;
import com.google.gson.reflect.TypeToken;
import lombok.Data;
import lombok.NoArgsConstructor;
import net.mysterria.delivery.domain.delivery.model.QueuedDelivery;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * What was queued, delivered and given up on. The maps change at once, on the calling thread; one writer thread puts each
 * change into ledger.json, and the returned future completes when it is there.
 */
public class DeliveryLedger {

    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE)
            .create();

    private static final String INTERRUPTED = "The server stopped while this was being delivered: check what the player got, then send it again";

    private final Path file;
    private final Logger logger;
    private final State state;
    /** What ledger.json holds; guarded by itself, and never touched on the server thread while the server runs. */
    private final JsonObject disk;
    private final Queue<Consumer<JsonObject>> changes = new ConcurrentLinkedQueue<>();
    private final ExecutorService writer = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("MysterriaDelivery-ledger").factory());
    private boolean unsaved;

    public DeliveryLedger(File dataFolder, Logger logger) {
        this.file = dataFolder.toPath().resolve("ledger.json");
        this.logger = logger;
        this.state = load(dataFolder.toPath());
        this.disk = GSON.toJsonTree(state).getAsJsonObject();
        try {
            save();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to save the delivery ledger", e);
        }
        retireLegacyQueue(dataFolder.toPath());
    }

    public synchronized boolean isDelivered(String purchaseId) {
        return state.delivered.containsKey(purchaseId);
    }

    public synchronized boolean isQueued(String purchaseId) {
        return state.queued.containsKey(purchaseId);
    }

    public synchronized boolean isFailed(String purchaseId) {
        return state.failed.containsKey(purchaseId);
    }

    /** The commands of a purchase that worked in an earlier, incomplete delivery. */
    public synchronized List<String> done(String purchaseId) {
        QueuedDelivery earlier = state.queued.getOrDefault(purchaseId, state.failed.get(purchaseId));
        return earlier == null || earlier.getDone() == null ? List.of() : earlier.getDone();
    }

    public synchronized CompletableFuture<Void> queue(QueuedDelivery delivery) {
        String purchaseId = delivery.getPurchaseId();
        state.failed.remove(purchaseId);
        state.queued.put(purchaseId, delivery);
        JsonElement entry = GSON.toJsonTree(delivery);
        return write(file -> {
            file.getAsJsonObject("failed").remove(purchaseId);
            file.getAsJsonObject("queued").add(purchaseId, entry);
        });
    }

    /** The server stopped in the middle of it, so nobody knows what the player got. */
    public synchronized boolean isInterrupted(String purchaseId) {
        QueuedDelivery failed = state.failed.get(purchaseId);
        return failed != null && INTERRUPTED.equals(failed.getFailureReason());
    }

    /**
     * Takes a delivery off the queue on disk before its commands run, so a crash in the middle cannot deliver it twice.
     * It waits under 'failed' there, so that crash does not lose it either. In memory it is queued until its outcome is recorded.
     */
    public synchronized CompletableFuture<Void> start(QueuedDelivery delivery) {
        String purchaseId = delivery.getPurchaseId();
        JsonObject entry = GSON.toJsonTree(delivery).getAsJsonObject();
        entry.addProperty("failureReason", INTERRUPTED);
        state.queued.put(purchaseId, delivery);
        return write(file -> {
            file.getAsJsonObject("queued").remove(purchaseId);
            file.getAsJsonObject("failed").add(purchaseId, entry);
        });
    }

    /** Undoes the start of a delivery that was not queued before and gave the player nothing. */
    public synchronized CompletableFuture<Void> cancel(String purchaseId) {
        state.queued.remove(purchaseId);
        QueuedDelivery failed = state.failed.get(purchaseId);
        JsonElement entry = failed == null ? null : GSON.toJsonTree(failed);
        return write(file -> {
            file.getAsJsonObject("failed").remove(purchaseId);
            if (entry != null) {
                file.getAsJsonObject("failed").add(purchaseId, entry);
            }
        });
    }

    public synchronized List<QueuedDelivery> queuedFor(UUID playerUuid) {
        return state.queued.values().stream().filter(delivery -> delivery.getPlayerUuid().equals(playerUuid)).toList();
    }

    public synchronized CompletableFuture<Void> markDelivered(String purchaseId) {
        String at = Instant.now().toString();
        state.queued.remove(purchaseId);
        state.failed.remove(purchaseId);
        state.delivered.put(purchaseId, at);
        return write(file -> {
            file.getAsJsonObject("queued").remove(purchaseId);
            file.getAsJsonObject("failed").remove(purchaseId);
            file.getAsJsonObject("delivered").addProperty(purchaseId, at);
        });
    }

    public synchronized CompletableFuture<Void> unmarkDelivered(String purchaseId) {
        state.delivered.remove(purchaseId);
        return write(file -> file.getAsJsonObject("delivered").remove(purchaseId));
    }

    public synchronized CompletableFuture<Void> markFailed(QueuedDelivery delivery, String reason) {
        String purchaseId = delivery.getPurchaseId();
        delivery.setFailureReason(reason);
        state.queued.remove(purchaseId);
        state.failed.put(purchaseId, delivery);
        JsonElement entry = GSON.toJsonTree(delivery);
        return write(file -> {
            file.getAsJsonObject("queued").remove(purchaseId);
            file.getAsJsonObject("failed").add(purchaseId, entry);
        });
    }

    public synchronized int queuedCount() {
        return state.queued.size();
    }

    public synchronized List<QueuedDelivery> failed() {
        return List.copyOf(state.failed.values());
    }

    /** Waits for every change to reach the disk; later ones are written by their caller. */
    public void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(30, TimeUnit.SECONDS)) {
                logger.severe("ledger.json was still being written after 30 s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        flush();
    }

    // called under the lock, so the changes reach the file in the order they were made
    private CompletableFuture<Void> write(Consumer<JsonObject> change) {
        changes.add(change);
        return written();
    }

    /** Completes once every change made so far is on disk. */
    public CompletableFuture<Void> written() {
        try {
            return CompletableFuture.runAsync(this::flush, writer);
        } catch (RejectedExecutionException closed) {
            return CompletableFuture.runAsync(this::flush, Runnable::run);
        }
    }

    /** Writes all waiting changes at once; what a failed write left behind goes with the next one. */
    private void flush() {
        synchronized (disk) {
            for (Consumer<JsonObject> change = changes.poll(); change != null; change = changes.poll()) {
                change.accept(disk);
                unsaved = true;
            }
            if (!unsaved) {
                return;
            }
            try {
                save();
                unsaved = false;
            } catch (IOException | JsonIOException e) {
                logger.log(Level.SEVERE, "Failed to save the delivery ledger", e);
                throw new IllegalStateException("Failed to save the delivery ledger", e);
            }
        }
    }

    private void save() throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling("ledger.json.tmp");
        try (Writer out = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
            GSON.toJson(disk, out);
        }
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private State load(Path dataFolder) {
        if (Files.exists(file)) {
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                State loaded = GSON.fromJson(reader, State.class);
                return loaded != null ? loaded : new State();
            } catch (IOException | JsonParseException e) {
                throw new IllegalStateException("ledger.json is unreadable, fix or restore it before starting: " + e.getMessage(), e);
            }
        }

        State migrated = new State();
        Path legacyQueue = dataFolder.resolve("queue.json");
        if (Files.exists(legacyQueue)) {
            try (Reader reader = Files.newBufferedReader(legacyQueue, StandardCharsets.UTF_8)) {
                List<QueuedDelivery> queued = GSON.fromJson(reader, new TypeToken<List<QueuedDelivery>>() {}.getType());
                if (queued != null) {
                    queued.forEach(delivery -> migrated.queued.put(delivery.getPurchaseId(), delivery));
                }
                logger.info("Migrated " + migrated.queued.size() + " queued deliveries from queue.json");
            } catch (IOException | JsonParseException e) {
                throw new IllegalStateException("queue.json is unreadable, fix or remove it before starting: " + e.getMessage(), e);
            }
        }
        return migrated;
    }

    private void retireLegacyQueue(Path dataFolder) {
        Path legacyQueue = dataFolder.resolve("queue.json");
        if (Files.exists(legacyQueue)) {
            try {
                Files.move(legacyQueue, dataFolder.resolve("queue.json.migrated"), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to retire queue.json", e);
            }
        }
    }

    @Data
    @NoArgsConstructor
    private static class State {
        private Map<String, QueuedDelivery> queued = new LinkedHashMap<>();
        private Map<String, String> delivered = new LinkedHashMap<>();
        private Map<String, QueuedDelivery> failed = new LinkedHashMap<>();
    }
}
