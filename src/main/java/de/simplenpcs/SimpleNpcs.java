package de.simplenpcs;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.player.TextureProperty;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityHeadLook;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.retrooper.packetevents.util.SpigotReflectionUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public class SimpleNpcs extends JavaPlugin implements Listener, TabExecutor {

    private static final double VIEW_DISTANCE = 48.0;
    private static final long COOLDOWN_MS = 300;
    /** Eintrag in der Aktionsliste, der eine Wartezeit (in Sekunden) darstellt. */
    private static final String DELAY_PREFIX = "[delay] ";
    /** Index der "Skin-Layer"-Metadaten bei Spieler-Entities ab 1.21.9 (davor 17). */
    private static final int SKIN_LAYERS_INDEX = 16;

    private File dataFile;
    private YamlConfiguration data;
    private final Map<String, Npc> npcs = new ConcurrentHashMap<>();
    private final Map<Integer, Npc> byEntityId = new ConcurrentHashMap<>();
    private final Map<UUID, Long> cooldowns = new ConcurrentHashMap<>();
    private PacketListenerAbstract packetListener;

    // ------------------------------------------------------------------
    // Start / Stop
    // ------------------------------------------------------------------

    @Override
    public void onEnable() {
        dataFile = new File(getDataFolder(), "npcs.yml");
        if (!getDataFolder().exists()) {
            getDataFolder().mkdirs();
        }
        data = YamlConfiguration.loadConfiguration(dataFile);
        loadNpcs();

        Bukkit.getPluginManager().registerEvents(this, this);
        var cmd = getCommand("npc");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }

        packetListener = new PacketListenerAbstract(PacketListenerPriority.NORMAL) {
            @Override
            public void onPacketReceive(PacketReceiveEvent event) {
                handlePacket(event);
            }
        };
        PacketEvents.getAPI().getEventManager().registerListener(packetListener);

        Bukkit.getScheduler().runTaskTimer(this, this::updateVisibility, 20L, 10L);
    }

    @Override
    public void onDisable() {
        if (packetListener != null) {
            PacketEvents.getAPI().getEventManager().unregisterListener(packetListener);
        }
        for (Npc npc : npcs.values()) {
            for (UUID id : npc.viewers) {
                Player p = Bukkit.getPlayer(id);
                if (p != null) {
                    hide(npc, p);
                }
            }
            npc.viewers.clear();
        }
    }

    // ------------------------------------------------------------------
    // Speichern / Laden
    // ------------------------------------------------------------------

    private void loadNpcs() {
        ConfigurationSection root = data.getConfigurationSection("npcs");
        if (root == null) {
            return;
        }
        for (String k : root.getKeys(false)) {
            ConfigurationSection s = root.getConfigurationSection(k);
            if (s == null) continue;
            UUID uuid;
            try {
                uuid = UUID.fromString(s.getString("uuid", ""));
            } catch (IllegalArgumentException ex) {
                uuid = UUID.randomUUID();
            }
            Npc npc = new Npc(k, s.getString("display", k), uuid, SpigotReflectionUtil.generateEntityId());
            npc.worldName = s.getString("world", "world");
            npc.x = s.getDouble("x");
            npc.y = s.getDouble("y");
            npc.z = s.getDouble("z");
            npc.yaw = (float) s.getDouble("yaw");
            npc.pitch = (float) s.getDouble("pitch");
            npc.skinName = s.getString("skin.name");
            npc.skinValue = s.getString("skin.value");
            npc.skinSignature = s.getString("skin.signature");
            npc.commands = new ArrayList<>(s.getStringList("commands"));
            register(npc);
        }
    }

    private void register(Npc npc) {
        npcs.put(npc.key, npc);
        byEntityId.put(npc.entityId, npc);
    }

    private void saveNpc(Npc npc) {
        String p = "npcs." + npc.key;
        data.set(p + ".display", npc.display);
        data.set(p + ".uuid", npc.uuid.toString());
        data.set(p + ".world", npc.worldName);
        data.set(p + ".x", npc.x);
        data.set(p + ".y", npc.y);
        data.set(p + ".z", npc.z);
        data.set(p + ".yaw", (double) npc.yaw);
        data.set(p + ".pitch", (double) npc.pitch);
        data.set(p + ".skin.name", npc.skinName);
        data.set(p + ".skin.value", npc.skinValue);
        data.set(p + ".skin.signature", npc.skinSignature);
        data.set(p + ".commands", npc.commands);
        writeFile();
    }

    private void writeFile() {
        try {
            data.save(dataFile);
        } catch (IOException e) {
            getLogger().severe("npcs.yml konnte nicht gespeichert werden: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Pakete: anzeigen / verstecken
    // ------------------------------------------------------------------

    private void sendPacket(Player player, PacketWrapper<?> wrapper) {
        PacketEvents.getAPI().getPlayerManager().sendPacket(player, wrapper);
    }

    private void show(Npc npc, Player player) {
        Location loc = npc.location();
        if (loc == null) {
            return;
        }

        UserProfile profile = new UserProfile(npc.uuid, npc.profileName());
        if (npc.skinValue != null && !npc.skinValue.isEmpty()) {
            List<TextureProperty> props = new ArrayList<>();
            props.add(new TextureProperty("textures", npc.skinValue, npc.skinSignature));
            profile.setTextureProperties(props);
        }

        // 1) Spieler-Info (nicht in der Tab-Liste auflisten)
        WrapperPlayServerPlayerInfoUpdate.PlayerInfo info = new WrapperPlayServerPlayerInfoUpdate.PlayerInfo(
                profile, false, 0,
                com.github.retrooper.packetevents.protocol.player.GameMode.CREATIVE,
                Component.text(npc.display), null);
        sendPacket(player, new WrapperPlayServerPlayerInfoUpdate(
                EnumSet.of(WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER,
                        WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LISTED),
                info));

        // 2) Entity spawnen
        sendPacket(player, new WrapperPlayServerSpawnEntity(
                npc.entityId, Optional.of(npc.uuid), EntityTypes.PLAYER,
                new Vector3d(npc.x, npc.y, npc.z), npc.pitch, npc.yaw, npc.yaw, 0, Optional.empty()));

        // 3) Alle Skin-Layer (Jacke, Hut, ...) aktivieren
        List<EntityData<?>> meta = new ArrayList<>();
        meta.add(new EntityData<>(SKIN_LAYERS_INDEX, EntityDataTypes.BYTE, (byte) 0x7F));
        sendPacket(player, new WrapperPlayServerEntityMetadata(npc.entityId, meta));

        // 4) Kopfdrehung
        sendPacket(player, new WrapperPlayServerEntityHeadLook(npc.entityId, npc.yaw));
    }

    private void hide(Npc npc, Player player) {
        sendPacket(player, new WrapperPlayServerDestroyEntities(npc.entityId));
        sendPacket(player, new WrapperPlayServerPlayerInfoRemove(npc.uuid));
    }

    /** Zeigt/versteckt NPCs je nach Entfernung. Laeuft alle 10 Ticks. */
    private void updateVisibility() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            boolean ready = p.getTicksLived() >= 20;
            for (Npc npc : npcs.values()) {
                Location l = npc.location();
                boolean inRange = ready && l != null
                        && l.getWorld().equals(p.getWorld())
                        && l.distanceSquared(p.getLocation()) <= VIEW_DISTANCE * VIEW_DISTANCE;
                boolean has = npc.viewers.contains(p.getUniqueId());
                if (inRange && !has) {
                    npc.viewers.add(p.getUniqueId());
                    show(npc, p);
                } else if (!inRange && has) {
                    npc.viewers.remove(p.getUniqueId());
                    hide(npc, p);
                }
            }
        }
    }

    /** Sendet den NPC allen aktuellen Betrachtern neu (nach Skin-/Positionsaenderung). */
    private void refresh(Npc npc) {
        for (UUID id : npc.viewers) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) {
                hide(npc, p);
                show(npc, p);
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        cooldowns.remove(id);
        for (Npc npc : npcs.values()) {
            npc.viewers.remove(id);
        }
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent e) {
        // Der Client vergisst alle Entities -> neu anzeigen lassen
        for (Npc npc : npcs.values()) {
            npc.viewers.remove(e.getPlayer().getUniqueId());
        }
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        for (Npc npc : npcs.values()) {
            npc.viewers.remove(e.getPlayer().getUniqueId());
        }
    }

    // ------------------------------------------------------------------
    // Klicks (Pakete)
    // ------------------------------------------------------------------

    private void handlePacket(PacketReceiveEvent event) {
        if (event.getPacketType() != PacketType.Play.Client.INTERACT_ENTITY) {
            return;
        }
        WrapperPlayClientInteractEntity wrapper = new WrapperPlayClientInteractEntity(event);
        Npc npc = byEntityId.get(wrapper.getEntityId());
        if (npc == null) {
            return;
        }
        WrapperPlayClientInteractEntity.InteractAction action = wrapper.getAction();
        boolean left = action == WrapperPlayClientInteractEntity.InteractAction.ATTACK;
        boolean right = action == WrapperPlayClientInteractEntity.InteractAction.INTERACT
                && wrapper.getHand() == InteractionHand.MAIN_HAND;
        if (!left && !right) {
            return; // INTERACT_AT und Off-Hand ignorieren (sonst doppelt)
        }
        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }
        // Netty-Thread -> auf den Haupt-Thread wechseln
        Bukkit.getScheduler().runTask(this, () -> {
            Player player = Bukkit.getPlayer(playerId);
            if (player != null) {
                trigger(player, npc);
            }
        });
    }

    private void trigger(Player player, Npc npc) {
        long now = System.currentTimeMillis();
        Long last = cooldowns.get(player.getUniqueId());
        if (last != null && now - last < COOLDOWN_MS) {
            return;
        }
        cooldowns.put(player.getUniqueId(), now);

        long delayTicks = 0;
        for (String raw : new ArrayList<>(npc.commands)) {
            if (raw.startsWith(DELAY_PREFIX)) {
                try {
                    double sec = Double.parseDouble(raw.substring(DELAY_PREFIX.length()).trim());
                    delayTicks += Math.round(sec * 20);
                } catch (NumberFormatException ignored) {
                    // kaputter Eintrag -> ignorieren
                }
                continue;
            }
            final String c = raw.replace("%player%", player.getName());
            if (delayTicks <= 0) {
                runEntry(player, c);
            } else {
                Bukkit.getScheduler().runTaskLater(this, () -> runEntry(player, c), delayTicks);
            }
        }
    }

    private void runEntry(Player player, String c) {
        if (!player.isOnline()) {
            return; // Spieler ist waehrend der Wartezeit gegangen
        }
        if (c.startsWith("[player] ")) {
            player.performCommand(c.substring("[player] ".length()));
        } else {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), c);
        }
    }

    // ------------------------------------------------------------------
    // Skin von Mojang laden
    // ------------------------------------------------------------------

    /** Liefert {value, signature} oder null. Callback laeuft auf dem Haupt-Thread. */
    private void fetchSkin(String playerName, Consumer<String[]> callback) {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            String[] result = null;
            try {
                HttpClient client = HttpClient.newHttpClient();
                HttpResponse<String> r1 = client.send(
                        HttpRequest.newBuilder(URI.create("https://api.mojang.com/users/profiles/minecraft/"
                                + URLEncoder.encode(playerName, StandardCharsets.UTF_8)))
                                .timeout(Duration.ofSeconds(10)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (r1.statusCode() == 200) {
                    String id = JsonParser.parseString(r1.body()).getAsJsonObject().get("id").getAsString();
                    HttpResponse<String> r2 = client.send(
                            HttpRequest.newBuilder(URI.create(
                                    "https://sessionserver.mojang.com/session/minecraft/profile/" + id + "?unsigned=false"))
                                    .timeout(Duration.ofSeconds(10)).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    if (r2.statusCode() == 200) {
                        JsonArray props = JsonParser.parseString(r2.body()).getAsJsonObject().getAsJsonArray("properties");
                        for (JsonElement el : props) {
                            JsonObject o = el.getAsJsonObject();
                            if ("textures".equals(o.get("name").getAsString())) {
                                String sig = o.has("signature") ? o.get("signature").getAsString() : null;
                                result = new String[]{o.get("value").getAsString(), sig};
                                break;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // result bleibt null
            }
            final String[] fr = result;
            Bukkit.getScheduler().runTask(this, () -> callback.accept(fr));
        });
    }

    // ------------------------------------------------------------------
    // Befehle
    // ------------------------------------------------------------------

    private void send(CommandSender s, String text, NamedTextColor color) {
        s.sendMessage(Component.text(text, color));
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    /** Liest ein Wort oder einen "Text in Anfuehrungszeichen" am Anfang. {token, rest} */
    private static String[] readToken(String s) {
        s = s.trim();
        if (s.isEmpty()) {
            return new String[]{"", ""};
        }
        if (s.charAt(0) == '"') {
            int end = s.indexOf('"', 1);
            if (end == -1) {
                return new String[]{s.substring(1), ""};
            }
            return new String[]{s.substring(1, end), s.substring(end + 1).trim()};
        }
        int sp = s.indexOf(' ');
        if (sp == -1) {
            return new String[]{s, ""};
        }
        return new String[]{s.substring(0, sp), s.substring(sp + 1).trim()};
    }

    private static String stripQuotes(String s) {
        s = s.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("simplenpcs.admin")) {
            send(sender, "Dazu hast du keine Berechtigung.", NamedTextColor.RED);
            return true;
        }
        if (args.length == 0) {
            sendUsage(sender);
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        String rest = String.join(" ", args).substring(args[0].length()).trim();

        switch (sub) {
            case "create" -> handleCreate(sender, rest);
            case "delete" -> handleDelete(sender, rest);
            case "list" -> handleList(sender);
            case "action" -> handleAction(sender, rest);
            case "skin" -> handleSkin(sender, rest);
            case "move" -> handleMove(sender, rest);
            case "tp" -> handleTp(sender, rest);
            default -> sendUsage(sender);
        }
        return true;
    }

    private void sendUsage(CommandSender s) {
        send(s, "/npc create \"name\"", NamedTextColor.YELLOW);
        send(s, "/npc delete \"name\"", NamedTextColor.YELLOW);
        send(s, "/npc list", NamedTextColor.YELLOW);
        send(s, "/npc skin \"name\" <spielername>", NamedTextColor.YELLOW);
        send(s, "/npc move \"name\"  (zu dir verschieben)", NamedTextColor.YELLOW);
        send(s, "/npc tp \"name\"  (zum NPC teleportieren)", NamedTextColor.YELLOW);
        send(s, "/npc action \"name\" cmd \"befehl\"", NamedTextColor.YELLOW);
        send(s, "/npc action \"name\" delay <sekunden>  (Wartezeit zwischen Befehlen)", NamedTextColor.YELLOW);
        send(s, "/npc action \"name\" list | remove <nr> | clear", NamedTextColor.YELLOW);
        send(s, "Befehle laufen als Konsole, %player% = Spielername. Mit \"[player] \" davor als Spieler.", NamedTextColor.GRAY);
    }

    private Npc requireNpc(CommandSender sender, String name) {
        Npc npc = name.isEmpty() ? null : npcs.get(key(name));
        if (npc == null) {
            send(sender, "NPC \"" + name + "\" nicht gefunden.", NamedTextColor.RED);
        }
        return npc;
    }

    private void handleCreate(CommandSender sender, String rest) {
        if (!(sender instanceof Player player)) {
            send(sender, "Nur Spieler koennen NPCs erstellen.", NamedTextColor.RED);
            return;
        }
        String name = readToken(rest)[0];
        if (name.isEmpty()) {
            send(sender, "Benutzung: /npc create \"name\"", NamedTextColor.YELLOW);
            return;
        }
        if (npcs.containsKey(key(name))) {
            send(sender, "Ein NPC mit dem Namen \"" + name + "\" existiert bereits.", NamedTextColor.RED);
            return;
        }
        Npc npc = new Npc(key(name), name, UUID.randomUUID(), SpigotReflectionUtil.generateEntityId());
        npc.setLocation(player.getLocation());
        register(npc);
        saveNpc(npc);
        updateVisibility();

        send(sender, "NPC \"" + name + "\" wurde erstellt.", NamedTextColor.GREEN);
        if (name.length() > 16) {
            send(sender, "Hinweis: Ueber dem Kopf werden nur die ersten 16 Zeichen angezeigt.", NamedTextColor.GRAY);
        }
        send(sender, "Skin setzen mit /npc skin \"" + name + "\" <spielername>", NamedTextColor.GRAY);
    }

    private void handleDelete(CommandSender sender, String rest) {
        Npc npc = requireNpc(sender, readToken(rest)[0]);
        if (npc == null) return;
        for (UUID id : npc.viewers) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) {
                hide(npc, p);
            }
        }
        npc.viewers.clear();
        npcs.remove(npc.key);
        byEntityId.remove(npc.entityId);
        data.set("npcs." + npc.key, null);
        writeFile();
        send(sender, "NPC \"" + npc.display + "\" wurde geloescht.", NamedTextColor.GREEN);
    }

    private void handleList(CommandSender sender) {
        if (npcs.isEmpty()) {
            send(sender, "Es gibt noch keine NPCs.", NamedTextColor.YELLOW);
            return;
        }
        send(sender, "NPCs:", NamedTextColor.GOLD);
        for (Npc npc : npcs.values()) {
            send(sender, "- " + npc.display + " | Skin: " + (npc.skinName == null ? "keiner" : npc.skinName)
                    + " | " + npc.commands.size() + " Befehle | Welt " + npc.worldName, NamedTextColor.GRAY);
        }
    }

    private void handleSkin(CommandSender sender, String rest) {
        String[] t = readToken(rest);
        Npc npc = requireNpc(sender, t[0]);
        if (npc == null) return;
        String skinPlayer = stripQuotes(t[1]);
        if (skinPlayer.isEmpty()) {
            send(sender, "Benutzung: /npc skin \"name\" <spielername>", NamedTextColor.YELLOW);
            return;
        }
        send(sender, "Lade Skin von " + skinPlayer + " ...", NamedTextColor.GRAY);
        fetchSkin(skinPlayer, result -> {
            if (result == null) {
                send(sender, "Skin von \"" + skinPlayer + "\" konnte nicht geladen werden.", NamedTextColor.RED);
                return;
            }
            if (!npcs.containsKey(npc.key)) {
                return; // inzwischen geloescht
            }
            npc.skinName = skinPlayer;
            npc.skinValue = result[0];
            npc.skinSignature = result[1];
            saveNpc(npc);
            refresh(npc);
            send(sender, "Skin von " + skinPlayer + " wurde gesetzt.", NamedTextColor.GREEN);
        });
    }

    private void handleMove(CommandSender sender, String rest) {
        if (!(sender instanceof Player player)) {
            send(sender, "Nur Spieler koennen NPCs verschieben.", NamedTextColor.RED);
            return;
        }
        Npc npc = requireNpc(sender, readToken(rest)[0]);
        if (npc == null) return;
        npc.setLocation(player.getLocation());
        saveNpc(npc);
        refresh(npc);
        send(sender, "NPC \"" + npc.display + "\" wurde zu dir verschoben.", NamedTextColor.GREEN);
    }

    private void handleTp(CommandSender sender, String rest) {
        if (!(sender instanceof Player player)) {
            send(sender, "Nur Spieler koennen sich teleportieren.", NamedTextColor.RED);
            return;
        }
        Npc npc = requireNpc(sender, readToken(rest)[0]);
        if (npc == null) return;
        Location l = npc.location();
        if (l == null) {
            send(sender, "Die Welt des NPCs ist nicht geladen.", NamedTextColor.RED);
            return;
        }
        player.teleport(l);
    }

    private void handleAction(CommandSender sender, String rest) {
        String[] t1 = readToken(rest);
        Npc npc = requireNpc(sender, t1[0]);
        if (npc == null) return;

        String[] t2 = readToken(t1[1]);
        String action = t2[0].toLowerCase(Locale.ROOT);
        String arg = t2[1];

        switch (action) {
            case "cmd" -> {
                String c = stripQuotes(arg);
                if (c.startsWith("/")) {
                    c = c.substring(1);
                }
                if (c.isEmpty()) {
                    send(sender, "Benutzung: /npc action \"name\" cmd \"befehl\"", NamedTextColor.YELLOW);
                    return;
                }
                npc.commands.add(c);
                saveNpc(npc);
                send(sender, "Befehl hinzugefuegt: " + c, NamedTextColor.GREEN);
            }
            case "delay" -> {
                try {
                    double sec = Double.parseDouble(stripQuotes(arg).replace(',', '.'));
                    if (!(sec > 0 && sec <= 3600)) {
                        throw new NumberFormatException();
                    }
                    String shown = (sec == Math.floor(sec)) ? String.valueOf((long) sec) : String.valueOf(sec);
                    npc.commands.add(DELAY_PREFIX + shown);
                    saveNpc(npc);
                    send(sender, "Wartezeit hinzugefuegt: " + shown + " Sekunden", NamedTextColor.GREEN);
                } catch (NumberFormatException ex) {
                    send(sender, "Benutzung: /npc action \"name\" delay <sekunden> (0.05 bis 3600)", NamedTextColor.YELLOW);
                }
            }
            case "list" -> {
                if (npc.commands.isEmpty()) {
                    send(sender, "Dieser NPC hat keine Befehle.", NamedTextColor.YELLOW);
                    return;
                }
                for (int i = 0; i < npc.commands.size(); i++) {
                    send(sender, (i + 1) + ". " + npc.commands.get(i), NamedTextColor.GRAY);
                }
            }
            case "remove" -> {
                try {
                    int idx = Integer.parseInt(arg.trim()) - 1;
                    if (idx < 0 || idx >= npc.commands.size()) {
                        throw new NumberFormatException();
                    }
                    String removed = npc.commands.remove(idx);
                    saveNpc(npc);
                    send(sender, "Befehl entfernt: " + removed, NamedTextColor.GREEN);
                } catch (NumberFormatException ex) {
                    send(sender, "Ungueltige Nummer. Siehe /npc action \"name\" list", NamedTextColor.RED);
                }
            }
            case "clear" -> {
                npc.commands.clear();
                saveNpc(npc);
                send(sender, "Alle Befehle entfernt.", NamedTextColor.GREEN);
            }
            default -> sendUsage(sender);
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (!sender.hasPermission("simplenpcs.admin")) {
            return out;
        }
        if (args.length == 1) {
            for (String s : List.of("create", "delete", "list", "action", "skin", "move", "tp")) {
                if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(s);
            }
        } else if (args.length == 2 && List.of("delete", "action", "skin", "move", "tp").contains(args[0].toLowerCase(Locale.ROOT))) {
            for (Npc npc : npcs.values()) {
                out.add("\"" + npc.display + "\"");
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("action")) {
            out.addAll(List.of("cmd", "delay", "list", "remove", "clear"));
        }
        return out;
    }
}
