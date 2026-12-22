package net.mysterria.delivery.domain.delivery.listener;

import lombok.RequiredArgsConstructor;
import net.mysterria.delivery.MysterriaDelivery;
import net.mysterria.delivery.domain.delivery.service.DeliveryService;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.util.UUID;

@RequiredArgsConstructor
public class PlayerJoinListener implements Listener {

    private final MysterriaDelivery plugin;
    private final DeliveryService deliveryService;

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        UUID playerUuid = event.getPlayer().getUniqueId();
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> deliveryService.deliverQueued(playerUuid), plugin.getConfig().getLong("delivery.delayTicks"));
    }
}
