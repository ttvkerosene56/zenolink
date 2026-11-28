package com.zenotiers.link;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shows "<icon><tier> " in front of a player's name (nametag + tab list) for the
 * gamemode they're currently in, using tiers pulled from the bot.
 */
final class TierTagger implements Listener {

    private final ZenoLink plugin;
    private final MiniMessage mm = MiniMessage.miniMessage();
    private final Map<UUID, Map<String, String>> tiers = new ConcurrentHashMap<>();
    private final Map<UUID, String> modes = new ConcurrentHashMap<>();
    private BukkitTask refreshTask;

    TierTagger(ZenoLink plugin) {
        this.plugin = plugin;
    }

    void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        startRefreshTask();
        for (Player p : Bukkit.getOnlinePlayers()) {
            detectWorldMode(p);
            fetch(p);
        }
    }

    void disable() {
        if (refreshTask != null) refreshTask.cancel();
        for (Player p : Bukkit.getOnlinePlayers()) setPrefix(p, null);
    }

    void reload() {
        startRefreshTask();
        for (Player p : Bukkit.getOnlinePlayers()) {
            detectWorldMode(p);
            apply(p);
        }
        refreshAll();
    }

    private void startRefreshTask() {
        if (refreshTask != null) refreshTask.cancel();
        long period = Math.max(30, plugin.getConfig().getLong("tier-refresh-seconds", 300)) * 20L;
        refreshTask = Bukkit.getScheduler().runTaskTimer(plugin, this::refreshAll, period, period);
    }

    void refreshAll() {
        for (Player p : Bukkit.getOnlinePlayers()) fetch(p);
    }

    // ---------------- events ----------------

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        detectWorldMode(e.getPlayer());
        fetch(e.getPlayer());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent e) {
        detectWorldMode(e.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        setPrefix(p, null);
        modes.remove(p.getUniqueId());
        tiers.remove(p.getUniqueId());
    }

    // ---------------- mode ----------------

    /** Set (or clear with null) the gamemode a player is currently playing. */
    void setMode(Player p, String kitOrMode) {
        String mode = kitOrMode == null ? null : resolve(kitOrMode);
        if (mode == null) modes.remove(p.getUniqueId()); // not a tiered gamemode: no tag
        else modes.put(p.getUniqueId(), mode);
        apply(p);
    }

    /** Maps a kit/mode name to a tiered gamemode id from config, or null if it isn't one. */
    private String resolve(String name) {
        ConfigurationSection sec = plugin.getConfig().getConfigurationSection("gamemodes");
        if (sec == null) return null;
        for (String id : sec.getKeys(false)) {
            if (id.equalsIgnoreCase(name)) return id.toLowerCase(Locale.ROOT);
            for (String kit : sec.getStringList(id + ".kits")) {
                if (kit.equalsIgnoreCase(name)) return id.toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    private void detectWorldMode(Player p) {
        ConfigurationSection modesSec = plugin.getConfig().getConfigurationSection("gamemodes");
        if (modesSec == null) return;
        boolean anyWorldMapping = false;
        String world = p.getWorld().getName();
        for (String id : modesSec.getKeys(false)) {
            List<String> worlds = modesSec.getStringList(id + ".worlds");
            if (!worlds.isEmpty()) anyWorldMapping = true;
            for (String w : worlds) {
                if (w.equalsIgnoreCase(world)) {
                    setMode(p, id);
                    return;
                }
            }
        }
        // World mapping is in use but this world isn't mapped (e.g. the lobby): no tag.
        if (anyWorldMapping) setMode(p, null);
    }

    // ---------------- fetching ----------------

    void fetch(Player p) {
        String url = plugin.getConfig().getString("tiers-url", "");
        if (url.isBlank() || url.contains("YOUR-BOT-HOST")) return;
        String secret = plugin.secret();
        UUID id = p.getUniqueId();

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                String full = url + (url.contains("?") ? "&" : "?") + "uuid=" + id;
                HttpRequest req = HttpRequest.newBuilder(URI.create(full))
                        .timeout(Duration.ofSeconds(8))
                        .header("X-Link-Secret", secret)
                        .GET()
                        .build();
                HttpResponse<String> res = plugin.http().send(req, HttpResponse.BodyHandlers.ofString());

                Map<String, String> parsed = new HashMap<>();
                if (res.statusCode() == 404) {
                    // not linked / no tiers: treat as empty
                } else if (res.statusCode() != 200) {
                    plugin.getLogger().warning("Tier lookup for " + p.getName() + " returned HTTP " + res.statusCode());
                    return;
                } else {
                    JsonObject root = JsonParser.parseString(res.body()).getAsJsonObject();
                    if (root.has("tiers") && root.get("tiers").isJsonObject()) {
                        for (Map.Entry<String, JsonElement> en : root.getAsJsonObject("tiers").entrySet()) {
                            if (!en.getValue().isJsonNull()) {
                                parsed.put(en.getKey().toLowerCase(Locale.ROOT),
                                        en.getValue().getAsString().toUpperCase(Locale.ROOT));
                            }
                        }
                    }
                }
                tiers.put(id, parsed);
                Bukkit.getScheduler().runTask(plugin, () -> {
                    Player pl = Bukkit.getPlayer(id);
                    if (pl != null) apply(pl);
                });
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (Exception ex) {
                plugin.getLogger().warning("Couldn't fetch tiers: " + ex.getMessage());
            }
        });
    }

    // ---------------- display ----------------

    private void apply(Player p) {
        String mode = modes.get(p.getUniqueId());
        String tier = null;
        if (mode != null) {
            tier = tiers.getOrDefault(p.getUniqueId(), Map.of()).get(mode);
        }
        if (mode == null || tier == null || tier.isBlank()) {
            setPrefix(p, null);
            return;
        }
        setPrefix(p, format(mode, tier));
    }

    private Component format(String mode, String tier) {
        var cfg = plugin.getConfig();
        String icon = cfg.getString("gamemodes." + mode + ".icon", "");
        String key = tier.length() >= 2 ? tier.substring(0, 2) : tier;
        String color = cfg.getString("tier-colors." + key, cfg.getString("tier-colors.default", ""));
        String template = cfg.getString("tag-format", "{icon}{color}{tier}<reset> ");
        return mm.deserialize(template
                .replace("{icon}", icon)
                .replace("{color}", color)
                .replace("{tier}", mm.escapeTags(tier)));
    }

    private String teamName(Player p) {
        return "zl_" + p.getUniqueId().toString().replace("-", "").substring(0, 12);
    }

    private void setPrefix(Player p, Component prefix) {
        Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
        String name = teamName(p);
        Team team = sb.getTeam(name);
        if (prefix == null) {
            if (team != null) team.unregister();
            return;
        }
        if (team == null) team = sb.registerNewTeam(name);
        if (!team.hasEntry(p.getName())) team.addEntry(p.getName());
        team.prefix(prefix);
    }
}
