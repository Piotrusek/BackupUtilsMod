# Backup Utils Mod

NeoForge 1.21.1 server-side mod designed to backup only important files without stopping the server. Usefull on pannels without backup options for separate files. 

## Build
Use Java 21 and run `./gradlew build` (Windows: `gradlew.bat build`).

## Configuration
On first server start, the mod creates `config/backuputils.json`:

```json
{
  "webhookUrl": "https://discord.com/api/webhooks/<yourwebhook>",
  "failuresBeforePing": 3,
  "fileDropPercent": 5,
  "pingRoleId": "12345",
  "categories": [
    {
      "name": "configs",
      "files": ["config/*", "configfile.txt"],
      "time": 24,
      "limit": 3,
      "mainThread": false
    }
  ]
}
```
- `webhookUrl`: (optional) - discord webhook where notifications about the status are sent.
- `failuresBeforePing`: if this amount of backups of the same category fail it will send a ping to the configured channel.
- `fileDropPercent`: if the amount of files suddenly decreases by this amount it will send a ping to the configured channel.
- `pingRoleId`: id of a role that gets pinged.
- `files`: server-root-relative file/folder paths and glob patterns (`*`, `?`, `[]`).
- A matched directory is added recursively.
- `time`: interval in hours (minimum 1).
- `limit`: retained ZIP count for this category (minimum 1).
- `mainThread`: `false` runs ZIP I/O on a dedicated background worker while normal world saving continues. `true` temporarily disables world/dimension saving for the duration of that category's backup, while ZIP creation and file copying still run on the background worker. Saving is restored in a `finally`-style completion callback. If multiple `mainThread: true` categories are queued, the mod restores saving and performs a world save between them before pausing saving for the next category.

Archives are written to `backupUtilsStorage/` as `backup-<name>-<yyyyMMdd-HHmmss>.zip`.
Each category gets its own archive. ZIP entries preserve paths relative to the server root.

## Important consistency note
For Minecraft/NeoForge 1.21.1, `mainThread=true` toggles the per-dimension `noSave` flag while the ZIP is produced on the background worker. This prevents ordinary dimension/chunk saves during the backup; it does not stop server ticks. It also does not freeze arbitrary mod configuration writers or every possible player-data write. Use `mainThread=true` for world-save coordination, not as a guarantee that every external file is immutable. The mod restores each dimension's previous save state after completion and on server stop.

The configuration is read from disk during ticks, so edits are picked up without restarting. If the JSON is temporarily invalid, the scheduler logs an error and retries on a later tick.
