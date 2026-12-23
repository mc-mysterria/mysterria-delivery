package net.mysterria.delivery.domain.delivery.service;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.model.data.TemporaryNodeMergeStrategy;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.types.InheritanceNode;
import net.luckperms.api.node.types.PermissionNode;
import net.mysterria.delivery.MysterriaDelivery;
import net.mysterria.delivery.config.DeliveryConfig;
import net.mysterria.delivery.domain.announcement.service.AnnouncementService;
import net.mysterria.delivery.domain.delivery.model.DeliveryResult;
import net.mysterria.delivery.domain.delivery.model.PurchaseRequest;
import net.mysterria.delivery.domain.delivery.model.QueuedDelivery;
import net.mysterria.delivery.domain.delivery.model.VoteReward;
import net.mysterria.delivery.domain.delivery.model.source.DeliveryStatus;
import net.mysterria.delivery.domain.delivery.model.source.ServiceCategory;
import net.playavalon.mythicdungeons.api.MythicDungeonsService;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.command.CommandException;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.logging.Level;

@AllArgsConstructor
public class DeliveryService {

    private static final Duration DEFAULT_DURATION = Duration.ofDays(30);
    private static final NamespacedKey ONBOARDING = new NamespacedKey("mysterria", "onboarding");
    private static final long HELD_RECHECK_TICKS = 100;

    private final MysterriaDelivery plugin;
    private final LuckPerms luckPerms;
    private final DeliveryLedger ledger;
    private final AnnouncementService announcements;
    private final Set<UUID> held = new HashSet<>();
    /** Off the queue on disk, or on the way there, but their commands have not run yet. */
    private final Map<String, QueuedDelivery> starting = new LinkedHashMap<>();
    @Getter
    @Setter
    private DeliveryConfig config;

    public CompletableFuture<DeliveryResult> deliverItem(PurchaseRequest request) {
        requirePurchaseId(request.getPurchaseId());
        UUID playerUuid = parseUuid(request.getMinecraftUuid());
        List<String> commands = request.metadataList("commands");
        if (commands.isEmpty()) {
            throw new IllegalArgumentException("No delivery commands in metadata");
        }
        requireAllowed(commands);

        DeliveryResult existing = existingResult(request.getPurchaseId());
        if (existing != null && !(request.isRetry() && existing.getStatus() == DeliveryStatus.QUEUED && !starting.containsKey(request.getPurchaseId()))) {
            return ledger.written().thenApply(saved -> existing);
        }
        if (ledger.isFailed(request.getPurchaseId()) && !request.isRetry()) {
            throw new IllegalStateException("Gave up on " + request.getPurchaseId() + ", staff have to send it again");
        }
        Player player = Bukkit.getPlayer(playerUuid);
        QueuedDelivery waiting = queued(request.getPurchaseId(), playerUuid, request.getNickname(), request, null);
        waiting.setDone(ledger.done(request.getPurchaseId()));
        return player == null || wouldLoseItems(player) ? keepQueued(waiting, player) : start(waiting);
    }

    public CompletableFuture<DeliveryResult> deliverVote(VoteReward reward) {
        requirePurchaseId(reward.getPurchaseId());
        UUID playerUuid = parseUuid(reward.getMinecraftUUID());
        if (reward.getCommand() == null || reward.getCommand().isBlank()) {
            throw new IllegalArgumentException("Vote reward has no command");
        }
        requireAllowed(List.of(reward.getCommand()));

        DeliveryResult existing = existingResult(reward.getPurchaseId());
        if (existing != null) {
            return ledger.written().thenApply(saved -> existing);
        }
        if (ledger.isInterrupted(reward.getPurchaseId())) {
            throw new IllegalStateException("The server stopped during " + reward.getPurchaseId() + ", staff have to check what the player got");
        }
        Player player = Bukkit.getPlayer(playerUuid);
        QueuedDelivery waiting = queued(reward.getPurchaseId(), playerUuid, reward.getPlayer(), null, reward);
        return player == null || wouldLoseItems(player) ? keepQueued(waiting, player) : start(waiting);
    }

    public CompletableFuture<DeliveryResult> deliverSubscription(PurchaseRequest request) {
        String group = request.metadataValue("group");
        if (group == null || group.isBlank()) {
            throw new IllegalArgumentException("No group in metadata");
        }
        return grant(request, duration -> List.of(InheritanceNode.builder(group).expiry(duration).build()));
    }

    public CompletableFuture<DeliveryResult> deliverPermissions(PurchaseRequest request) {
        List<String> permissions = request.metadataList("permissions");
        if (permissions.isEmpty()) {
            throw new IllegalArgumentException("No permissions in metadata");
        }
        return grant(request, duration -> permissions.stream()
                .map(permission -> (Node) PermissionNode.builder(permission).value(true).expiry(duration).build())
                .toList());
    }

    public void deliverQueued(UUID playerUuid) {
        Player player = Bukkit.getPlayer(playerUuid);
        if (player == null) {
            return;
        }
        if (wouldLoseItems(player)) {
            deliverLater(playerUuid);
            return;
        }
        for (QueuedDelivery delivery : ledger.queuedFor(playerUuid)) {
            if (!starting.containsKey(delivery.getPurchaseId())) {
                start(delivery);
            }
        }
    }

    /** Runs a delivery once the disk has it as started; until then a second request for it is answered 'queued'. */
    private CompletableFuture<DeliveryResult> start(QueuedDelivery delivery) {
        boolean wasQueued = ledger.isQueued(delivery.getPurchaseId());
        starting.put(delivery.getPurchaseId(), delivery);
        return ledger.start(delivery)
                .handleAsync((saved, error) -> runStarted(delivery, wasQueued, error), Bukkit.getScheduler().getMainThreadExecutor(plugin))
                .thenCompose(result -> result);
    }

    private CompletableFuture<DeliveryResult> runStarted(QueuedDelivery delivery, boolean wasQueued, Throwable notSaved) {
        try {
            Player player = Bukkit.getPlayer(delivery.getPlayerUuid());
            if (notSaved != null || player == null || wouldLoseItems(player)) {
                return keepQueued(delivery, player);
            }
            return delivery.getPurchaseRequest() != null ? runItem(player, delivery.getPurchaseRequest()) : runVote(player, delivery.getVoteReward());
        } catch (IllegalStateException e) {
            if (wasQueued) {
                retryLater(delivery, e.getMessage());
            } else {
                ledger.cancel(delivery.getPurchaseId());
            }
            return CompletableFuture.failedFuture(e);
        } finally {
            starting.remove(delivery.getPurchaseId());
        }
    }

    private CompletableFuture<DeliveryResult> keepQueued(QueuedDelivery delivery, Player player) {
        if (player != null) {
            deliverLater(delivery.getPlayerUuid());
        }
        return ledger.queue(delivery).thenApply(saved -> DeliveryResult.of(delivery.getPurchaseId(), DeliveryStatus.QUEUED));
    }

    /** Puts back on the queue what was taken off it and never ran. */
    public void shutdown() {
        starting.values().forEach(ledger::queue);
        starting.clear();
    }

    public int queuedCount() {
        return ledger.queuedCount();
    }

    public List<QueuedDelivery> failedDeliveries() {
        return ledger.failed();
    }

    private void deliverLater(UUID playerUuid) {
        if (held.add(playerUuid)) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                held.remove(playerUuid);
                deliverQueued(playerUuid);
            }, HELD_RECHECK_TICKS);
        }
    }

    // Respawning empties the inventory; a dungeon and the prologue put the player's own one back on exit, over anything given inside
    private boolean wouldLoseItems(Player player) {
        if (player.isDead() || player.getPersistentDataContainer().has(ONBOARDING) && Bukkit.getPluginManager().isPluginEnabled("MysterriaOnboarding")) {
            return true;
        }
        return Bukkit.getPluginManager().isPluginEnabled("MythicDungeons")
                && Bukkit.getServicesManager().load(MythicDungeonsService.class).isPlayerInDungeon(player);
    }

    private CompletableFuture<DeliveryResult> grant(PurchaseRequest request, Function<Duration, List<Node>> nodes) {
        requirePurchaseId(request.getPurchaseId());
        UUID playerUuid = parseUuid(request.getMinecraftUuid());
        List<Node> granted = nodes.apply(duration(request));

        DeliveryResult existing = existingResult(request.getPurchaseId());
        if (existing != null) {
            return ledger.written().thenApply(saved -> existing);
        }
        // On disk before the grant, so a crash in between cannot extend it twice.
        // Renewals must extend the running node; plain add() refuses a second temporary node for the same group
        return ledger.markDelivered(request.getPurchaseId())
                .thenCompose(saved -> luckPerms.getUserManager().modifyUser(playerUuid, user -> granted.forEach(node ->
                        user.data().add(node, TemporaryNodeMergeStrategy.ADD_NEW_DURATION_TO_EXISTING))))
                .thenApply(ignored -> {
                    plugin.getLogger().info("Granted " + request.getServiceName() + " (" + request.getPurchaseId() + ") to " + playerUuid);
                    // a refused task here would undo the delivered mark of a grant that went through
                    if (plugin.isEnabled()) {
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            Player player = Bukkit.getPlayer(playerUuid);
                            if (player != null) {
                                announcements.announcePurchase(player, ServiceCategory.fromBackendName(request.getServiceCategory()), request.getServiceName());
                            }
                        });
                    }
                    return DeliveryResult.delivered(request.getPurchaseId(), List.of());
                })
                .exceptionallyCompose(error -> ledger.unmarkDelivered(request.getPurchaseId()).handle((saved, unsaved) -> {
                    throw new CompletionException(new IllegalStateException("Could not grant " + request.getPurchaseId(), error));
                }));
    }

    private CompletableFuture<DeliveryResult> runItem(Player player, PurchaseRequest request) {
        Map<String, String> placeholders = new LinkedHashMap<>();
        placeholders.put("player", player.getName());
        placeholders.put("uuid", player.getUniqueId().toString());
        placeholders.put("quantity", String.valueOf(request.getQuantity() != null ? request.getQuantity() : 1));
        placeholders.put("service_name", String.valueOf(request.getServiceName()));
        if (request.getMetadata() != null) {
            request.getMetadata().forEach((key, value) -> placeholders.putIfAbsent(key, String.valueOf(value)));
        }

        List<String> done = new ArrayList<>(ledger.done(request.getPurchaseId()));
        List<String> missing = request.metadataList("commands").stream().filter(command -> !done.contains(command)).toList();
        List<String> failed = missing.isEmpty() ? List.of() : runCommands(request.getPurchaseId(), missing, placeholders);
        if (failed.size() == missing.size() && !failed.isEmpty()) {
            String reason = "No delivery command succeeded for " + request.getPurchaseId();
            if (!done.isEmpty()) {
                ledger.markFailed(rest(player, request, done), reason);
            }
            throw new IllegalStateException(reason);
        }
        if (!failed.isEmpty()) {
            missing.stream().filter(command -> !failed.contains(command)).forEach(done::add);
            return retryRest(player, request, failed, done);
        }
        CompletableFuture<Void> saved = ledger.markDelivered(request.getPurchaseId());
        DeliveryResult result = DeliveryResult.delivered(request.getPurchaseId(), List.of());
        announcements.announcePurchase(player, ServiceCategory.fromBackendName(request.getServiceCategory()), request.getServiceName());
        return saved.thenApply(ignored -> result);
    }

    private CompletableFuture<DeliveryResult> runVote(Player player, VoteReward reward) {
        if (!runCommands(reward.getPurchaseId(), List.of(reward.getCommand()), Map.of()).isEmpty()) {
            throw new IllegalStateException("The vote command failed for " + reward.getPurchaseId());
        }
        CompletableFuture<Void> saved = ledger.markDelivered(reward.getPurchaseId());
        DeliveryResult result = DeliveryResult.delivered(reward.getPurchaseId(), List.of());
        announcements.announceVote(player, reward.getAmount());
        return saved.thenApply(ignored -> result);
    }

    /** @return the templates whose command failed */
    private List<String> runCommands(String purchaseId, List<String> templates, Map<String, String> placeholders) {
        List<String> failed = new ArrayList<>();
        for (String template : templates) {
            String command = fill(template, placeholders);
            plugin.getLogger().info("Delivering " + purchaseId + ": " + command);
            if (!dispatch(command)) {
                failed.add(template);
            }
        }
        return failed;
    }

    private boolean dispatch(String command) {
        try {
            String[] words = command.strip().replaceFirst("^/", "").split("\\s+");
            // dispatchCommand says true for every command that exists, even when the command itself reports a failure
            if (Bukkit.getCommandMap().getCommand(words[0]) instanceof PluginCommand own) {
                return own.execute(Bukkit.getConsoleSender(), words[0], Arrays.copyOfRange(words, 1, words.length));
            }
            return Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
        } catch (CommandException e) {
            plugin.getLogger().log(Level.SEVERE, "Delivery command failed: " + command, e);
            return false;
        }
    }

    /** Queues only the commands that failed; the player gets them on their next join. */
    private CompletableFuture<DeliveryResult> retryRest(Player player, PurchaseRequest request, List<String> failed, List<String> done) {
        plugin.getLogger().severe("Purchase " + request.getPurchaseId() + " was delivered partially, these commands are retried: " + failed);
        return ledger.queue(rest(player, request, done)).thenApply(saved -> DeliveryResult.of(request.getPurchaseId(), DeliveryStatus.QUEUED));
    }

    private static QueuedDelivery rest(Player player, PurchaseRequest request, List<String> done) {
        QueuedDelivery rest = queued(request.getPurchaseId(), player.getUniqueId(), player.getName(), request, null);
        rest.setDone(done);
        return rest;
    }

    private void retryLater(QueuedDelivery delivery, String reason) {
        delivery.setRetryCount(delivery.getRetryCount() + 1);
        if (delivery.getRetryCount() < config.getMaxRetries()) {
            ledger.queue(delivery);
            return;
        }
        plugin.getLogger().severe("Giving up on " + delivery.getPurchaseId() + " for " + delivery.getPlayerName()
                + " after " + delivery.getRetryCount() + " attempts, it is kept under 'failed' in ledger.json: " + reason);
        ledger.markFailed(delivery, reason);
    }

    private DeliveryResult existingResult(String purchaseId) {
        if (ledger.isDelivered(purchaseId)) {
            return DeliveryResult.of(purchaseId, DeliveryStatus.ALREADY_DELIVERED);
        }
        return ledger.isQueued(purchaseId) ? DeliveryResult.of(purchaseId, DeliveryStatus.QUEUED) : null;
    }

    private void requireAllowed(List<String> commands) {
        commands.stream().filter(command -> !config.isCommandAllowed(command)).findFirst().ifPresent(command -> {
            plugin.getLogger().severe("Rejected delivery command outside delivery.allowed-commands: " + command);
            throw new IllegalArgumentException("Command is not allowed: " + command.split("\\s+", 2)[0]);
        });
    }

    private Duration duration(PurchaseRequest request) {
        if (request.getExpiresAt() != null) {
            try {
                Duration duration = Duration.between(LocalDateTime.now(), LocalDateTime.parse(request.getExpiresAt()));
                if (duration.isNegative() || duration.isZero()) {
                    throw new IllegalArgumentException("expiresAt is in the past");
                }
                return duration;
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("expiresAt is not an ISO date-time");
            }
        }
        String days = request.metadataValue("duration");
        if (days == null) {
            return DEFAULT_DURATION;
        }
        try {
            long parsed = (long) Double.parseDouble(days);
            if (parsed <= 0) {
                throw new IllegalArgumentException("duration must be a positive number of days");
            }
            return Duration.ofDays(parsed);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("duration must be a number of days");
        }
    }

    private static QueuedDelivery queued(String purchaseId, UUID playerUuid, String playerName, PurchaseRequest request, VoteReward vote) {
        return QueuedDelivery.builder()
                .purchaseId(purchaseId)
                .playerUuid(playerUuid)
                .playerName(playerName)
                .purchaseRequest(request)
                .voteReward(vote)
                .queuedAt(Instant.now().toString())
                .build();
    }

    private static String fill(String template, Map<String, String> placeholders) {
        String result = template;
        for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            result = result.replace("{" + entry.getKey() + "}", entry.getValue());
        }
        return result;
    }

    private static void requirePurchaseId(String purchaseId) {
        if (purchaseId == null || purchaseId.isBlank()) {
            throw new IllegalArgumentException("purchaseId is required");
        }
    }

    private static UUID parseUuid(String uuid) {
        try {
            return UUID.fromString(uuid);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("A valid Minecraft UUID is required");
        }
    }
}
