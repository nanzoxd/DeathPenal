package com.relique.deathpanel;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Discord death panel: every death is saved and posted to a staff channel with an inventory picture
 * and buttons to restore it. Settings in discord.yml. Inventory reading/writing happens on the server
 * thread; drawing, files and Discord requests happen off it.
 */
public final class DeathPanel implements Listener {
    private static final int EPHEMERAL = 64;

    private final JavaPlugin plugin;
    private DiscordBot bot;
    private IrpSource store;
    private File restoredFile;
    private YamlConfiguration restored; // record id -> who restored it. Server thread writes.
    private final Map<String, Long> lastPosted = new ConcurrentHashMap<>();
    private ExecutorService worker;
    private final InvRenderer renderer = new InvRenderer();
    private YamlConfiguration cfg;
    private File pendingFile;
    private YamlConfiguration pending;
    private volatile String guildId;
    /** record + action + slots -> when it last ran. Server thread only. Stops double clicks duplicating items. */
    private final Map<String, Long> recent = new HashMap<>();

    public DeathPanel(JavaPlugin plugin) { this.plugin = plugin; }

    public void start() {
        stop();
        File f = new File(plugin.getDataFolder(), "discord.yml");
        if (!f.exists()) plugin.saveResource("discord.yml", false);
        cfg = YamlConfiguration.loadConfiguration(f);
        String token = cfg.getString("bot-token", "").trim();
        String channel = cfg.getString("channel-id", "").trim();
        if (!cfg.getBoolean("enabled", true)) return;

        try {
            store = new IrpSource();
        } catch (ReflectiveOperationException e) {
            plugin.getLogger().severe("InventoryRollbackPlus 1.8.6 is required: " + e);
            return;
        }
        restoredFile = new File(plugin.getDataFolder(), "restored.yml");
        restored = YamlConfiguration.loadConfiguration(restoredFile);
        pendingFile = new File(plugin.getDataFolder(), "pending-restores.yml");
        pending = YamlConfiguration.loadConfiguration(pendingFile);
        worker = Executors.newFixedThreadPool(4);
        Bukkit.getPluginManager().registerEvents(this, plugin);

        if (token.isEmpty() || !channel.matches("\\d+")) {
            plugin.getLogger().info("Discord death panel: set bot-token and channel-id in discord.yml, then /deathpanel reload.");
            return;
        }
        bot = new DiscordBot(token, plugin.getLogger(), this::onDiscord);
        bot.start();
    }

    public void stop() {
        HandlerList.unregisterAll(this);
        if (bot != null) { bot.stop(); bot = null; }
        if (worker != null) {
            worker.shutdown();
            try { worker.awaitTermination(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            worker = null;
        }
    }

    // ----------------------------------------------------------------- Minecraft side

    /** IRP writes the death backup itself; we wait for it to appear and then post it. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent e) {
        if (bot == null) return;
        String uuid = e.getEntity().getUniqueId().toString();
        awaitDeath(uuid, e.getEntity().getName(), System.currentTimeMillis() - 3000, 1);
    }

    private void awaitDeath(String uuid, String name, long since, int attempt) {
        Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, () -> {
            List<String> ids = store.history(uuid, "DEATH");
            long newest = ids.isEmpty() ? 0 : Long.parseLong(ids.get(0).split("~")[2]);
            DeathRecord r = newest >= since && newest > lastPosted.getOrDefault(uuid, 0L) ? store.load(ids.get(0)) : null;
            if (r != null) {
                lastPosted.put(uuid, newest);
                post(r);
            } else if (attempt < 5) {
                awaitDeath(uuid, name, since, attempt + 1);
            } else {
                plugin.getLogger().warning("InventoryRollbackPlus saved no death backup for " + name
                        + " (check the inventoryrollbackplus.deathsave permission).");
            }
        }, 40L);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        List<String> jobs = pending.getStringList(id.toString());
        if (jobs.isEmpty()) return;
        worker.execute(() -> { // reading IRP may block (MySQL)
            List<Runnable> queued = new ArrayList<>();
            for (String job : jobs) {
                String[] a = job.split("\\|", 3); // action|recordId|staff
                DeathRecord r = a.length == 3 ? store.load(a[1]) : null;
                if (r == null) {
                    plugin.getLogger().warning("Dropping queued restore, backup is gone: " + job);
                    continue;
                }
                queued.add(() -> {
                    Player p = Bukkit.getPlayer(id);
                    if (p != null) plugin.getLogger().info("Queued restore for " + p.getName() + ": "
                            + apply(p, r, a[0], List.of(), a[2]));
                });
            }
            runQueued(id, jobs, queued);
        });
    }

    private void runQueued(UUID id, List<String> jobs, List<Runnable> queued) {
        // Wait a moment so other join handlers (inventory sync etc.) finish first.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Player p = Bukkit.getPlayer(id);
            if (p == null || worker == null) return; // stays queued
            // Already done by an earlier task (quick rejoin): never run the same jobs twice.
            if (!jobs.equals(pending.getStringList(id.toString()))) return;
            if (p.isDead()) { runQueued(id, jobs, queued); return; } // try again after respawn
            pending.set(id.toString(), null);
            savePending();
            queued.forEach(Runnable::run);
        }, 40L);
    }

    private void savePending() {
        try { pending.save(pendingFile); } catch (IOException e) { plugin.getLogger().severe("pending-restores.yml: " + e); }
    }

    /** Server thread only. Returns the text shown to the staff member. */
    private String apply(Player p, DeathRecord r, String action, List<Integer> slots, String staff) {
        if (p.isDead()) return "❌ " + p.getName() + " is still on the death screen. Try again after they respawn.";

        // Always make IRP back up the current state first: that is what Undo restores.
        String undoId;
        try {
            undoId = store.backup(p);
        } catch (ReflectiveOperationException e) {
            return "❌ IRP could not back up the current inventory, nothing changed: " + e;
        }
        if (undoId == null && !p.getInventory().isEmpty()) {
            return "❌ IRP saved no backup of the current inventory, so nothing was changed.";
        }

        var inv = p.getInventory();
        String done;
        switch (action) {
            case "full" -> {
                inv.setContents(clone(r.inventory));
                if (!xp(p, r)) return "❌ Items restored, but IRP could not set XP.";
                vitals(p, r);
                done = "inventory, XP, health and hunger";
            }
            case "inv" -> {
                inv.setContents(clone(r.inventory));
                done = "inventory";
            }
            case "xp" -> {
                if (!xp(p, r)) return "❌ IRP could not set XP.";
                done = "XP level " + r.level();
            }
            case "vitals" -> { vitals(p, r); done = "health and hunger"; }
            case "give", "items" -> {
                int n = 0;
                for (int i = 0; i < r.inventory.length; i++) {
                    if (r.inventory[i] == null || (action.equals("items") && !slots.contains(i))) continue;
                    for (ItemStack left : inv.addItem(r.inventory[i].clone()).values()) {
                        p.getWorld().dropItemNaturally(p.getLocation(), left);
                    }
                    n++;
                }
                done = n + " item stack(s), added without overwriting (extras dropped at their feet)";
            }
            case "tp" -> {
                var w = Bukkit.getWorld(r.world);
                if (w == null) return "❌ World " + r.world + " is not loaded.";
                if (!p.teleport(new org.bukkit.Location(w, r.x, r.y, r.z))) return "❌ Teleport was blocked.";
                done = "teleport to the saved spot";
            }
            default -> { return "❌ Unknown action."; }
        }
        p.updateInventory();
        restored.set(r.id.replace('~', '.'), action + " by " + staff);
        try { restored.save(restoredFile); } catch (IOException e) { plugin.getLogger().warning(e.toString()); }
        plugin.getLogger().info("Discord restore: " + staff + " -> " + p.getName() + " " + action + " (record " + r.id + ")");
        p.sendMessage("§aStaff restored your " + (action.equals("tp") ? "location." : "items/stats."));
        log(staff + " restored **" + done + "** for `" + p.getName() + "` (record `" + r.id + "`)");
        return "✅ Restored " + done + " for " + p.getName() + "."
                + (undoId == null ? "" : "\nUndo ID: `" + undoId + "`");
    }

    private static ItemStack[] clone(ItemStack[] in) {
        ItemStack[] out = new ItemStack[in.length];
        for (int i = 0; i < in.length; i++) out[i] = in[i] == null ? null : in[i].clone();
        return out;
    }

    private boolean xp(Player p, DeathRecord r) {
        try {
            store.setTotalXp(p, r.totalXp);
            return true;
        } catch (ReflectiveOperationException e) {
            plugin.getLogger().warning("IRP XP restore failed: " + e);
            return false;
        }
    }

    private static void vitals(Player p, DeathRecord r) {
        var attr = p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
        double max = attr == null ? 20 : attr.getValue();
        // A death backup holds the health from just before the fatal hit, so heal fully instead.
        p.setHealth(!r.type.equals("DEATH") && r.health > 0 ? Math.min(max, r.health) : max);
        p.setFoodLevel(r.food);
        p.setSaturation(r.saturation);
    }

    // ----------------------------------------------------------------- Discord side

    private void log(String text) {
        String ch = cfg.getString("log-channel-id", "").trim();
        if (bot != null && ch.matches("\\d+") && worker != null) {
            DiscordBot b = bot;
            worker.execute(() -> b.rest("POST", "/channels/" + ch + "/messages", message(text), null));
        }
    }

    private void onDiscord(String type, JsonObject d) {
        DiscordBot b = bot;
        ExecutorService w = worker;
        if (b == null || w == null) return;
        if (type.equals("READY")) {
            String app = d.getAsJsonObject("application").get("id").getAsString();
            w.execute(() -> register(b, app));
        } else if (type.equals("INTERACTION_CREATE")) {
            w.execute(() -> {
                try {
                    interaction(b, d);
                } catch (Throwable t) {
                    plugin.getLogger().warning("Discord interaction failed: " + t);
                    t.printStackTrace();
                }
            });
        }
    }

    private void register(DiscordBot b, String app) {
        JsonElement ch = b.rest("GET", "/channels/" + cfg.getString("channel-id").trim(), null, null);
        if (ch == null) return;
        guildId = ch.getAsJsonObject().get("guild_id").getAsString();
        JsonObject opt = obj("type", 3, "name", "player", "description", "Minecraft name");
        opt.addProperty("required", true);
        JsonObject cmd = obj("name", "backups", "description", "Show a player's saved inventories");
        cmd.add("options", arr(opt));
        cmd.addProperty("default_member_permissions", "8"); // hidden from non-admins
        b.rest("PUT", "/applications/" + app + "/guilds/" + guildId + "/commands", arr(cmd), null);
    }

    private void post(DeathRecord r) {
        DiscordBot b = bot;
        if (b == null) return;
        try {
            b.rest("POST", "/channels/" + cfg.getString("channel-id").trim() + "/messages",
                    panel(r, new View()), renderer.inventory(slots(r.inventory)));
        } catch (IOException e) {
            plugin.getLogger().warning("Could not draw inventory: " + e);
        }
    }

    private boolean allowed(JsonObject i) {
        if (guildId == null || !i.has("guild_id") || !i.get("guild_id").getAsString().equals(guildId)) return false;
        JsonObject m = i.getAsJsonObject("member");
        return (Long.parseLong(m.get("permissions").getAsString()) & 8L) != 0; // Administrator only
    }

    private void interaction(DiscordBot b, JsonObject i) throws IOException {
        int type = i.get("type").getAsInt();
        if (type != 2 && type != 3) return;
        String token = i.get("token").getAsString();
        String callback = "/interactions/" + i.get("id").getAsString() + "/" + token + "/callback";
        String edit = "/webhooks/" + i.get("application_id").getAsString() + "/" + token + "/messages/@original";

        if (!allowed(i)) { // private reply, the panel is left alone
            JsonObject no = obj("type", 4);
            JsonObject text = message("❌ Only server Administrators can use the death panel.");
            text.addProperty("flags", EPHEMERAL);
            no.add("data", text);
            b.rest("POST", callback, no, null);
            return;
        }
        // Buttons and menus: type 6 = edit the panel itself. /backups: type 5 = new private panel.
        JsonObject ack = obj("type", type == 3 ? 6 : 5);
        if (type == 2) ack.add("data", obj("flags", EPHEMERAL));
        if (b.rest("POST", callback, ack, null) == null) return;

        JsonObject data = i.getAsJsonObject("data");
        String staff = i.getAsJsonObject("member").getAsJsonObject("user").get("username").getAsString().replace("|", "");

        if (type == 2) {
            String name = data.getAsJsonArray("options").get(0).getAsJsonObject().get("value").getAsString();
            var cached = Bukkit.getOfflinePlayerIfCached(name); // null = never joined this server
            String uuid = cached == null ? null : cached.getUniqueId().toString();
            DeathRecord first = null;
            if (uuid != null) {
                for (String[] c : CATEGORIES) {
                    List<String> ids = store.history(uuid, c[0]);
                    if (!ids.isEmpty()) { first = store.load(ids.get(0)); break; }
                }
            }
            if (first == null) b.rest("PATCH", edit, message("InventoryRollbackPlus has no backups for that player."), null);
            else show(b, edit, first, new View());
            return;
        }

        String[] id = data.get("custom_id").getAsString().split(":");
        String action = id[1];
        DeathRecord r = store.load(id[2]);
        String value = data.has("values") ? data.getAsJsonArray("values").get(0).getAsString() : "";
        View v = new View();

        if (action.equals("time")) { // id[3] = category of the list; value = record id or p:<page>
            if (value.startsWith("p:")) {
                v.type = id[3];
                v.page = Integer.parseInt(value.substring(2));
            } else {
                r = store.load(value);
            }
        }
        if (r == null) {
            JsonObject gone = message("❌ That backup no longer exists. Use /backups.");
            gone.addProperty("flags", EPHEMERAL);
            b.rest("POST", "/webhooks/" + i.get("application_id").getAsString() + "/" + token, gone, null);
            return;
        }

        switch (action) {
            case "cat" -> {
                List<String> ids = store.history(r.uuid, value);
                DeathRecord newest = ids.isEmpty() ? null : store.load(ids.get(0));
                if (newest == null) v.status = "Nothing saved in that category yet.";
                else r = newest;
            }
            case "details" -> v.details = true;
            case "items" -> {
                List<Integer> chosen = new ArrayList<>();
                for (JsonElement e : data.getAsJsonArray("values")) chosen.add(Integer.parseInt(e.getAsString()));
                v.done(run(r, "items", chosen, staff));
            }
            case "ok" -> v.done(run(r, id[3], List.of(), staff));
            case "full", "inv", "xp", "vitals", "give", "tp" -> {
                v.confirm = action;
                v.status = "Restore **" + action + "** to `" + r.name + "`?"
                        + (used(r) == null ? "" : "\n⚠️ Already used: " + used(r) + " (risk of duplicate items).");
            }
            default -> { } // time, back / cancel: just redraw
        }
        show(b, edit, r, v);
    }

    private String used(DeathRecord r) { return restored.getString(r.id.replace('~', '.')); }

    private void show(DiscordBot b, String edit, DeathRecord r, View v) throws IOException {
        b.rest("PATCH", edit, panel(r, v), renderer.inventory(slots(r.inventory)));
    }

    /** Runs a restore on the server thread, or queues it if the player is offline. */
    private String run(DeathRecord r, String action, List<Integer> slots, String staff) {
        var future = Bukkit.getScheduler().callSyncMethod(plugin, () -> {
            String key = r.id + action + slots;
            long now = System.currentTimeMillis();
            Long last = recent.get(key);
            if (last != null && now - last < 10_000) return "⏳ That was just done. Wait a few seconds.";
            recent.put(key, now);
            Player p = Bukkit.getPlayer(UUID.fromString(r.uuid));
            if (p != null) return apply(p, r, action, slots, staff);
            if (action.equals("items")) return "❌ Player is offline. Single items need them online.";
            List<String> jobs = new ArrayList<>(pending.getStringList(r.uuid));
            if (jobs.stream().anyMatch(job -> job.startsWith(action + "|" + r.id + "|"))) {
                return "🕒 That restore is already queued.";
            }
            jobs.add(action + "|" + r.id + "|" + staff);
            pending.set(r.uuid, jobs);
            savePending();
            return "🕒 " + r.name + " is offline. The restore will run when they join.";
        });
        try {
            return future.get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            future.cancel(false); // do not let it run later, after staff have been told it failed
            return "❌ Server did not answer: " + e.getClass().getSimpleName() + ". Check in game before retrying.";
        }
    }

    // ----------------------------------------------------------------- message building

    private static final String[][] CATEGORIES = {
            {"DEATH", "Death", "💀", "died"}, {"JOIN", "Join", "📥", "joined"}, {"QUIT", "Left", "📤", "left"},
            {"WORLD_CHANGE", "World change", "🌍", "changed world"}, {"FORCE", "Backup", "💾", "forced backup"}};

    /** What the panel should show besides the record itself. */
    private static final class View {
        String type, status = "", confirm, undo;
        int page;
        boolean details;

        void done(String result) {
            status = result;
            var m = java.util.regex.Pattern.compile("\nUndo ID: `([^`]+)`").matcher(result);
            if (m.find()) {
                undo = m.group(1);
                status = result.substring(0, m.start());
            }
        }
    }

    /** One Components V2 container, no accent colour (so no side bar). */
    private JsonObject panel(DeathRecord r, View v) {
        String listType = v.type != null ? v.type : r.type;
        JsonArray c = new JsonArray();

        String title = r.name;
        for (String[] cat : CATEGORIES) if (cat[0].equals(r.type)) title = cat[2] + " " + r.name + " · " + cat[3];
        JsonObject head = obj("type", 9);
        head.add("components", arr(text("### " + title + "\n" + cut(r.message, 300))));
        JsonObject thumb = obj("type", 11);
        thumb.add("media", obj("url", "https://mc-heads.net/avatar/" + r.uuid + "/96"));
        head.add("accessory", thumb);
        c.add(head);

        if (v.details) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < r.inventory.length; i++) line(sb, slotName(i), r.inventory[i]);
            c.add(text(sb.length() == 0 ? "Empty." : cut(sb.toString(), 2800)));
        } else {
            c.add(text("**Location** `" + r.world + " " + (int) Math.floor(r.x) + " " + (int) Math.floor(r.y) + " " + (int) Math.floor(r.z) + "`"
                    + "\n**XP** level " + r.level() + " · **Health** " + Math.round(r.health) + " · **Food** " + r.food + "/20"
                    + "\n**Items** " + r.itemCount() + " stacks"
                    + "\n<t:" + r.time / 1000 + ":F> (<t:" + r.time / 1000 + ":R>)"));
        }

        JsonObject picture = new JsonObject();
        picture.add("media", obj("url", "attachment://inv.png"));
        JsonObject gallery = obj("type", 12);
        gallery.add("items", arr(picture));
        c.add(gallery);
        if (!v.status.isEmpty()) c.add(text(cut(v.status, 500)));
        c.add(obj("type", 14));

        String k = ":" + r.id;
        if (v.confirm != null) {
            c.add(row(button("Confirm", 4, "d:ok" + k + ":" + v.confirm), button("Cancel", 2, "d:back" + k)));
        } else {
            c.add(row(button("Full restore", 4, "d:full" + k), button("Inventory", 1, "d:inv" + k),
                    button("XP", 3, "d:xp" + k), button("Health + hunger", 3, "d:vitals" + k)));
            c.add(row(button("Give items", 3, "d:give" + k), button("TP to this spot", 2, "d:tp" + k),
                    v.details ? button("Hide details", 2, "d:back" + k) : button("Item details", 2, "d:details" + k)));
            if (v.undo != null) c.add(row(button("Undo this restore", 2, "d:full:" + v.undo)));
        }

        JsonArray cats = new JsonArray();
        for (String[] cat : CATEGORIES) cats.add(obj("label", cat[2] + " " + cat[1], "value", cat[0]));
        c.add(row(menu("d:cat" + k, "Backup category", cats, 1)));

        List<String> ids = store.history(r.uuid, listType);
        int pages = Math.max(1, (ids.size() + 22) / 23); // 23 saves + newer / older
        int page = Math.max(0, Math.min(v.page, pages - 1));
        JsonArray times = new JsonArray();
        if (page > 0) times.add(obj("label", "⬆ Newer saves", "value", "p:" + (page - 1)));
        for (String rid : ids.subList(Math.min(page * 23, ids.size()), Math.min(page * 23 + 23, ids.size()))) {
            long at = Long.parseLong(rid.split("~")[2]); // no need to read every backup just for its date
            times.add(obj("label", Instant.ofEpochMilli(at).toString().replace('T', ' ').substring(0, 19) + " UTC", "value", rid));
        }
        if (page + 1 < pages) times.add(obj("label", "⬇ Older saves", "value", "p:" + (page + 1)));
        String listName = listType;
        for (String[] cat : CATEGORIES) if (cat[0].equals(listType)) listName = cat[1];
        if (times.size() > 0) c.add(row(menu("d:time" + k + ":" + listType, listName + " history (" + ids.size() + ")", times, 1)));

        List<JsonObject> options = new ArrayList<>();
        for (int i = 0; i < r.inventory.length; i++) {
            ItemStack it = r.inventory[i];
            if (it != null) options.add(obj("label", cut(it.getAmount() + "x " + itemName(it), 100),
                    "description", cut(slotName(i) + " " + enchants(it), 100), "value", Integer.toString(i)));
        }
        for (int from = 0; from < options.size() && v.confirm == null; from += 25) {
            JsonArray part = new JsonArray();
            options.subList(from, Math.min(from + 25, options.size())).forEach(part::add);
            c.add(row(menu("d:items" + k + ":" + from, "Give single items" + (from > 0 ? " (more)" : ""), part, part.size())));
        }

        JsonObject container = obj("type", 17);
        container.add("components", c);
        JsonObject msg = obj("flags", 32768); // IS_COMPONENTS_V2
        msg.add("components", arr(container));
        msg.add("attachments", arr(obj("id", 0, "filename", "inv.png"))); // replaces the old picture
        JsonObject mentions = new JsonObject();
        mentions.add("parse", new JsonArray());
        msg.add("allowed_mentions", mentions);
        return msg;
    }

    private static JsonObject text(String content) { return obj("type", 10, "content", content); }

    private static void line(StringBuilder sb, String where, ItemStack it) {
        if (it == null) return;
        sb.append("**").append(where).append("** ").append(describe(it)).append('\n');
        ItemMeta m = it.getItemMeta();
        if (m instanceof BlockStateMeta bsm && bsm.hasBlockState()
                && bsm.getBlockState() instanceof org.bukkit.block.Container box) {
            for (ItemStack in : box.getInventory().getContents()) {
                if (in != null && !in.getType().isAir()) sb.append("  ↳ ").append(describe(in)).append('\n');
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static String itemName(ItemStack it) {
        ItemMeta m = it.getItemMeta();
        if (m != null && m.hasDisplayName()) return m.getDisplayName().replaceAll("§.", "");
        return it.getType().getKey().getKey().replace('_', ' ');
    }

    private static String enchants(ItemStack it) {
        List<String> out = new ArrayList<>();
        Map<Enchantment, Integer> all = it.getItemMeta() instanceof EnchantmentStorageMeta book
                ? book.getStoredEnchants() : it.getEnchantments(); // enchanted books store them separately
        for (Map.Entry<Enchantment, Integer> en : all.entrySet()) {
            NamespacedKey k = en.getKey().getKey();
            out.add(k.getKey().replace('_', ' ') + " " + en.getValue());
        }
        return String.join(", ", out);
    }

    @SuppressWarnings("deprecation")
    private static String describe(ItemStack it) {
        StringBuilder s = new StringBuilder().append(it.getAmount()).append("x ").append(itemName(it));
        String en = enchants(it);
        if (!en.isEmpty()) s.append(" [").append(en).append(']');
        ItemMeta m = it.getItemMeta();
        int max = it.getType().getMaxDurability();
        if (max > 0 && m instanceof Damageable d) s.append(" (").append(max - d.getDamage()).append('/').append(max).append(')');
        if (m != null && m.hasLore() && m.getLore() != null) {
            s.append(" _").append(String.join(" / ", m.getLore()).replaceAll("§.", "")).append('_');
        }
        return s.toString();
    }

    private static InvRenderer.Slot[] slots(ItemStack[] items) {
        InvRenderer.Slot[] out = new InvRenderer.Slot[items.length];
        for (int i = 0; i < items.length; i++) {
            ItemStack it = items[i];
            if (it == null || it.getType() == Material.AIR) continue;
            int max = it.getType().getMaxDurability();
            double left = max > 0 && it.getItemMeta() instanceof Damageable d ? 1 - d.getDamage() / (double) max : 1;
            out[i] = new InvRenderer.Slot(it.getType().getKey().getKey(), it.getAmount(), left, !it.getEnchantments().isEmpty());
        }
        return out;
    }

    private static String slotName(int i) {
        return switch (i) {
            case 36 -> "Boots";
            case 37 -> "Leggings";
            case 38 -> "Chestplate";
            case 39 -> "Helmet";
            case 40 -> "Off hand";
            default -> i < 9 ? "Hotbar " + (i + 1) : "Slot " + (i + 1);
        };
    }

    private static String cut(String s, int max) { return s.length() <= max ? s : s.substring(0, max - 1) + "…"; }

    /** key, value, key, value... */
    private static JsonObject obj(Object... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] instanceof Number n) o.addProperty((String) kv[i], n);
            else o.addProperty((String) kv[i], String.valueOf(kv[i + 1]));
        }
        return o;
    }

    private static JsonArray arr(JsonElement... items) {
        JsonArray a = new JsonArray();
        for (JsonElement e : items) a.add(e);
        return a;
    }

    /** Text reply that never pings anyone and clears old buttons. */
    private static JsonObject message(String content) {
        JsonObject o = obj("content", cut(content, 1900));
        JsonObject mentions = new JsonObject();
        mentions.add("parse", new JsonArray());
        o.add("allowed_mentions", mentions);
        o.add("components", new JsonArray());
        return o;
    }

    private static JsonObject row(JsonObject... items) {
        JsonObject o = obj("type", 1);
        o.add("components", arr(items));
        return o;
    }

    private static JsonObject button(String label, int style, String id) {
        return obj("type", 2, "style", style, "label", label, "custom_id", id);
    }

    private static JsonObject menu(String id, String placeholder, JsonArray options, int maxValues) {
        JsonObject o = obj("type", 3, "custom_id", id, "placeholder", placeholder, "min_values", 1, "max_values", maxValues);
        o.add("options", options);
        return o;
    }
}
