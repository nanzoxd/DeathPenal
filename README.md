# DeathPanel

A Discord panel for InventoryRollbackPlus (IRP) 1.8.6. It shows IRP's own backups (death, join, left,
world change, forced) and restores them. Paper 1.21.3 or newer, Java 21. IRP is required.

1. Build with `mvn package` or GitHub Actions. Put `DeathPanel.jar` in `plugins/` next to IRP and restart.
2. Create a Discord bot, invite it with scopes `bot` and `applications.commands` and the permissions
   View Channel, Send Messages, Attach Files.
3. Fill in `plugins/DeathPanel/discord.yml`, then `/deathpanel reload`.

New deaths are posted to your channel a few seconds after they happen. `/backups <player>` opens a private
panel. Only server Administrators can use the command or panel. IRP takes a forced backup before every
restore, which is what Undo uses. Ender chests are shown and changed nowhere in this panel.

With keepInventory on, restoring a death duplicates items.
