package com.relique.deathpanel;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The only place that touches InventoryRollbackPlus (written against 1.8.6). It uses reflection, so
 * building this plugin does not need the IRP jar. Backups are IRP's own: YAML or MySQL, whichever IRP uses.
 */
final class IrpSource {
    private final Class<?> data, logType, saver, restorer, config;

    IrpSource() throws ReflectiveOperationException {
        Plugin irp = Bukkit.getPluginManager().getPlugin("InventoryRollbackPlus");
        if (irp == null) throw new ClassNotFoundException("InventoryRollbackPlus is not installed");
        ClassLoader cl = irp.getClass().getClassLoader();
        String base = "me.danjono.inventoryrollback.";
        data = Class.forName(base + "data.PlayerData", true, cl);
        logType = Class.forName(base + "data.LogType", true, cl);
        saver = Class.forName(base + "inventory.SaveInventory", true, cl);
        restorer = Class.forName(base + "inventory.RestoreInventory", true, cl);
        config = Class.forName(base + "config.ConfigData", true, cl);
    }

    private Object type(String name) {
        for (Object c : logType.getEnumConstants()) if (((Enum<?>) c).name().equals(name)) return c;
        throw new IllegalArgumentException("Unknown IRP backup type " + name);
    }

    private Object open(UUID uuid, String type, long time) throws ReflectiveOperationException {
        return data.getConstructor(UUID.class, logType, Long.class).newInstance(uuid, type(type), time);
    }

    private Object get(Object target, String method) throws ReflectiveOperationException {
        return data.getMethod(method).invoke(target);
    }

    /** Record ids of one category, newest first. */
    List<String> history(String uuid, String type) {
        try {
            Object pd = open(UUID.fromString(uuid), type, 0L);
            var page = data.getMethod("getSelectedPageTimestamps", int.class);
            LinkedHashSet<Long> all = new LinkedHashSet<>();
            for (int n = 1; n <= 40; n++) { // IRP returns one GUI page at a time; stop when nothing new comes
                boolean added = false;
                for (Object t : (List<?>) page.invoke(pd, n)) added |= all.add((Long) t);
                if (!added) break;
            }
            List<String> ids = new ArrayList<>();
            for (Long t : all) ids.add(uuid + "~" + type + "~" + t);
            return ids;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not list InventoryRollbackPlus backups", e);
        }
    }

    /** null if the backup is missing or unreadable. Blocks in MySQL mode, so call off the server thread. */
    DeathRecord load(String id) {
        if (id == null || !id.matches("[0-9a-f\\-]{36}~[A-Z_]+~\\d+")) return null;
        String[] p = id.split("~");
        if (!history(p[0], p[1]).contains(id)) return null;
        try {
            UUID uuid = UUID.fromString(p[0]);
            Object pd = open(uuid, p[1], Long.parseLong(p[2]));
            // YAML is already loaded by the constructor, and IRP never completes this future in YAML mode.
            if (((Enum<?>) config.getMethod("getSaveType").invoke(null)).name().equals("MYSQL")) {
                ((CompletableFuture<?>) get(pd, "getAllBackupData")).get(10, TimeUnit.SECONDS);
            }
            DeathRecord r = new DeathRecord();
            r.id = id;
            r.uuid = p[0];
            r.type = p[1];
            r.time = Long.parseLong(p[2]);
            String name = Bukkit.getOfflinePlayer(uuid).getName();
            r.name = name == null ? p[0].substring(0, 8) : name;
            r.message = text(get(pd, "getDeathReason"));
            r.world = text(get(pd, "getWorld"));
            r.x = (Double) get(pd, "getX");
            r.y = (Double) get(pd, "getY");
            r.z = (Double) get(pd, "getZ");
            r.totalXp = (Float) get(pd, "getXP");
            r.health = (Double) get(pd, "getHealth");
            r.food = (Integer) get(pd, "getFoodLevel");
            r.saturation = (Float) get(pd, "getSaturation");
            copy((ItemStack[]) get(pd, "getMainInventory"), r.inventory, 0);
            // IRP only stores armour separately for very old versions; fill it in if present.
            copy((ItemStack[]) get(pd, "getArmour"), r.inventory, 36);
            return r;
        } catch (Exception e) {
            Bukkit.getLogger().warning("[DeathPanel] Could not read IRP backup " + id + ": " + e);
            return null;
        }
    }

    private static void copy(ItemStack[] from, ItemStack[] into, int offset) {
        if (from == null) return;
        for (int i = 0; i < from.length && offset + i < into.length; i++) {
            if (from[i] != null && !from[i].getType().isAir()) into[offset + i] = from[i];
        }
    }

    private static String text(Object o) { return o == null ? "" : o.toString().replaceAll("§.", ""); }

    /** Makes IRP save the player's current state now (server thread). Returns its record id, or null. */
    String backup(Player p) throws ReflectiveOperationException {
        long before = System.currentTimeMillis();
        Object save = saver.getConstructor(Player.class, logType, EntityDamageEvent.DamageCause.class, String.class)
                .newInstance(p, type("FORCE"), null, null);
        saver.getMethod("snapshotAndSave", PlayerInventory.class, Inventory.class, boolean.class)
                .invoke(save, p.getInventory(), p.getEnderChest(), false); // false = write before returning
        String uuid = p.getUniqueId().toString();
        List<String> ids = history(uuid, "FORCE");
        if (ids.isEmpty() || Long.parseLong(ids.get(0).split("~")[2]) < before - 1000) return null;
        return ids.get(0);
    }

    void setTotalXp(Player p, float total) throws ReflectiveOperationException {
        restorer.getMethod("setTotalExperience", Player.class, float.class).invoke(null, p, total);
    }
}
