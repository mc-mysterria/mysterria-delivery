package net.mysterria.delivery.domain.announcement.service;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.mysterria.delivery.MysterriaDelivery;
import net.mysterria.delivery.config.DeliveryConfig;
import net.mysterria.delivery.domain.delivery.model.VoteReward;
import net.mysterria.delivery.domain.delivery.model.source.ServiceCategory;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class AnnouncementService {

    private static final String DEFAULT_LANGUAGE = "en";

    private final MysterriaDelivery plugin;
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private Map<String, YamlConfiguration> translations;
    private DeliveryConfig config;

    public AnnouncementService(MysterriaDelivery plugin, DeliveryConfig config) {
        this.plugin = plugin;
        apply(config, readTranslations());
    }

    public void apply(DeliveryConfig config, Map<String, YamlConfiguration> translations) {
        this.config = config;
        this.translations = translations;
    }

    public Map<String, YamlConfiguration> readTranslations() {
        Map<String, YamlConfiguration> translations = new HashMap<>();
        for (String language : new String[]{"en", "uk"}) {
            YamlConfiguration translation = YamlConfiguration.loadConfiguration(new File(plugin.getDataFolder(), "translations/" + language + ".yml"));
            try (Reader defaults = new InputStreamReader(plugin.getResource("translations/" + language + ".yml"), StandardCharsets.UTF_8)) {
                translation.setDefaults(YamlConfiguration.loadConfiguration(defaults));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            translations.put(language, translation);
        }
        return translations;
    }

    public void announcePurchase(Player purchaser, ServiceCategory category, String service) {
        announce(audience(purchaser), "announcement." + category.getTranslationKey(), Map.of("player", purchaser.getName(), "service", String.valueOf(service)));
    }

    public void announceVote(Player voter, VoteReward reward) {
        boolean dailyBonus = "daily_bonus".equals(reward.getSource());
        announce(dailyBonus ? List.of(voter) : audience(voter), dailyBonus ? "announcement.daily_bonus" : "announcement.vote", Map.of("player", voter.getName(), "amount", String.valueOf(reward.getAmount())));
    }

    private Collection<? extends Player> audience(Player subject) {
        return config.isAnnouncementGlobal() ? Bukkit.getOnlinePlayers() : List.of(subject);
    }

    private void announce(Collection<? extends Player> viewers, String key, Map<String, String> placeholders) {
        if (!config.isAnnouncementsEnabled()) {
            return;
        }
        Map<String, Component> messages = new HashMap<>();
        for (Player viewer : viewers) {
            String language = viewer.locale().getLanguage().equals("uk") ? "uk" : DEFAULT_LANGUAGE;
            viewer.sendMessage(messages.computeIfAbsent(language, ignored -> message(language, key, placeholders)));
        }
    }

    private Component message(String language, String key, Map<String, String> placeholders) {
        // the one-argument getString also looks into the jar's defaults, so an older file on the server is enough
        String message = translations.get(language).getString(key);
        if (message == null) {
            message = translations.get(DEFAULT_LANGUAGE).getString("announcement.fallback");
        }
        for (Map.Entry<String, String> placeholder : placeholders.entrySet()) {
            message = message.replace("{" + placeholder.getKey() + "}", miniMessage.escapeTags(placeholder.getValue()));
        }
        return miniMessage.deserialize(message);
    }
}
