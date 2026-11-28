package com.zenotiers.link;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public class ZenoLink extends JavaPlugin implements CommandExecutor, TabCompleter {

    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9]{4,12}");

    private final Map<UUID, Long> lastAttempt = new ConcurrentHashMap<>();
    private HttpClient http;
    private TierTagger tagger;
    private boolean linkEnabled;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        getCommand("link").setExecutor(this);
        getCommand("zenolink").setExecutor(this);
        getCommand("zenolink").setTabCompleter(this);

        checkSecret();

        tagger = new TierTagger(this);
        tagger.enable();
    }

    @Override
    public void onDisable() {
        if (tagger != null) tagger.disable();
    }

    HttpClient http() {
        return http;
    }

    String secret() {
        return getConfig().getString("secret", "");
    }

    private void checkSecret() {
        String secret = secret();
        linkEnabled = !(secret == null || secret.isBlank() || secret.equals("change-me"));
        if (!linkEnabled) {
            getLogger().warning("Set 'secret' in plugins/ZenoLink/config.yml (same as LINK_SECRET in the bot).");
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("zenolink")) {
            return admin(sender, args);
        }
        return link(sender, args);
    }

    // ---------------- /link ----------------

    private boolean link(CommandSender sender, String[] args) {
        if (getConfig().getBoolean("require-online-mode", true) && !Bukkit.getOnlineMode()) {
            sender.sendMessage("Server is in offline mode: /link is disabled. Set require-online-mode: false only if a proxy authenticates players.");
            return true;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can use /link.");
            return true;
        }
        if (!linkEnabled) {
            msg(player, "Linking is disabled on this server right now.", NamedTextColor.RED);
            return true;
        }
        if (args.length != 1 || !CODE.matcher(args[0]).matches()) {
            msg(player, "Usage: /link <code>  (get your code with /link on Discord)", NamedTextColor.RED);
            return true;
        }

        long now = System.currentTimeMillis();
        long wait = getConfig().getLong("cooldown-seconds", 5) * 1000L;
        Long last = lastAttempt.get(player.getUniqueId());
        if (last != null && now - last < wait) {
            msg(player, "Slow down, try again in a few seconds.", NamedTextColor.RED);
            return true;
        }
        lastAttempt.put(player.getUniqueId(), now);

        String code = args[0].toUpperCase(Locale.ROOT);
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        String url = getConfig().getString("api-url", "");
        String secret = secret();

        msg(player, "Checking your code...", NamedTextColor.GRAY);

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            String finalMessage;
            boolean success = false;
            try {
                JsonObject body = new JsonObject();
                body.addProperty("code", code);
                body.addProperty("uuid", uuid.toString());
                body.addProperty("username", name);

                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(8))
                        .header("Content-Type", "application/json")
                        .header("X-Link-Secret", secret)
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() == 401 || response.statusCode() == 403) {
                    getLogger().warning("Bot rejected the secret: check 'secret' in config.yml.");
                    finalMessage = "Linking is misconfigured. Tell an admin.";
                } else {
                    JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
                    success = json.has("success") && json.get("success").getAsBoolean();
                    finalMessage = json.has("message") ? json.get("message").getAsString() : "Unknown response.";
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                finalMessage = "Linking was interrupted. Try again.";
            } catch (Exception e) {
                getLogger().warning("Couldn't reach the bot: " + e.getMessage());
                finalMessage = "Couldn't reach the link service. Try again in a minute.";
            }

            String out = finalMessage;
            boolean ok = success;
            Bukkit.getScheduler().runTask(this, () -> {
                Player p = Bukkit.getPlayer(uuid);
                if (p != null) {
                    msg(p, out, ok ? NamedTextColor.GREEN : NamedTextColor.RED);
                    if (ok) tagger.fetch(p); // pull their tiers right after linking
                }
            });
        });
        return true;
    }

    // ---------------- /zenolink ----------------

    private boolean admin(CommandSender sender, String[] args) {
        if (args.length == 0) {
            sender.sendMessage("/zenolink <reload | refresh [player] | mode <player> <mode|none>>");
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "reload" -> {
                reloadConfig();
                checkSecret();
                tagger.reload();
                sender.sendMessage("ZenoLink reloaded.");
            }
            case "refresh" -> {
                if (args.length >= 2) {
                    Player p = Bukkit.getPlayerExact(args[1]);
                    if (p == null) { sender.sendMessage("Player not online."); return true; }
                    tagger.fetch(p);
                } else {
                    tagger.refreshAll();
                }
                sender.sendMessage("Refreshing tiers...");
            }
            case "mode" -> {
                if (args.length < 3) { sender.sendMessage("/zenolink mode <player> <mode|none>"); return true; }
                Player p = Bukkit.getPlayerExact(args[1]);
                if (p == null) { sender.sendMessage("Player not online."); return true; }
                tagger.setMode(p, args[2].equalsIgnoreCase("none") ? null : args[2].toLowerCase(Locale.ROOT));
            }
            default -> sender.sendMessage("Unknown subcommand.");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            for (String s : List.of("reload", "refresh", "mode")) if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(s);
        } else if (args.length == 2 && !args[0].equalsIgnoreCase("reload")) {
            for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
        } else if (args.length == 3 && args[0].equalsIgnoreCase("mode")) {
            out.add("none");
            if (getConfig().getConfigurationSection("gamemodes") != null) {
                out.addAll(getConfig().getConfigurationSection("gamemodes").getKeys(false));
            }
        }
        return out;
    }

    private void msg(Player p, String text, TextColor color) {
        p.sendMessage(Component.text(text, color));
    }
}
