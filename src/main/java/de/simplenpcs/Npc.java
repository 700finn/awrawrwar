package de.simplenpcs;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Daten eines NPCs. Der NPC existiert nur per Paket, nicht als echte Server-Entity. */
public class Npc {

    public final String key;          // kleingeschriebener Name (Schluessel)
    public String display;            // Anzeigename (max. 16 Zeichen sichtbar)
    public final UUID uuid;
    public final int entityId;

    public String worldName;
    public double x, y, z;
    public float yaw, pitch;

    public String skinName;           // Spielername, von dem der Skin stammt
    public String skinValue;
    public String skinSignature;

    public List<String> commands = new ArrayList<>();

    /** Spieler, denen der NPC gerade angezeigt wird. */
    public final Set<UUID> viewers = ConcurrentHashMap.newKeySet();

    public Npc(String key, String display, UUID uuid, int entityId) {
        this.key = key;
        this.display = display;
        this.uuid = uuid;
        this.entityId = entityId;
    }

    public void setLocation(Location l) {
        this.worldName = l.getWorld().getName();
        this.x = l.getX();
        this.y = l.getY();
        this.z = l.getZ();
        this.yaw = l.getYaw();
        this.pitch = l.getPitch();
    }

    /** Kann null sein, falls die Welt nicht geladen ist. */
    public Location location() {
        World w = Bukkit.getWorld(worldName);
        if (w == null) {
            return null;
        }
        return new Location(w, x, y, z, yaw, pitch);
    }

    /** Name im Spielerprofil (Minecraft erlaubt maximal 16 Zeichen). */
    public String profileName() {
        return display.length() > 16 ? display.substring(0, 16) : display;
    }
}
