package com.relique.deathpanel;

import org.bukkit.inventory.ItemStack;

/** One InventoryRollbackPlus backup, read for display and restore. id is uuid~TYPE~timestamp. */
final class DeathRecord {
    String id, uuid, type, name, message = "", world = "";
    long time;
    double x, y, z, health;
    float totalXp, saturation;
    int food;
    ItemStack[] inventory = new ItemStack[41]; // 0-35 storage, 36-39 boots..helmet, 40 off hand

    int itemCount() {
        int n = 0;
        for (ItemStack i : inventory) if (i != null) n++;
        return n;
    }

    /** Vanilla level for a total amount of experience points, for display. */
    int level() {
        double p = Math.max(0, totalXp);
        if (p <= 352) return (int) (Math.sqrt(p + 9) - 3);
        if (p <= 1507) return (int) (8.1 + Math.sqrt(0.4 * (p - 195.975)));
        return (int) (18.0556 + Math.sqrt(0.2222 * (p - 752.9861)));
    }
}
