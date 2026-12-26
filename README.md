# Backup Utils Mod

NeoForge 1.21.1 server-side mod designed to backup specified files on custom intervals and settings. Usefull on server panels with poor backup capabilities

## Build
Use Java 21 and run `./gradlew build` (Windows: `gradlew.bat build`).
The mod JAR is created in `build/libs/`.

## Configuration
On first server start, the mod creates `config/backuputils.json`:

```json
{
  "webhookUrl": "",
  "pingRoleId": "",
  "failuresBeforePing": 3,
  "fileDropPercent": 20,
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

- `files`: server-root-relative file/folder paths and glob patterns (`*`, `?`, `[]`).
- A matched directory is added recursively.
- `time`: interval in hours (minimum 1).
- `limit`: retained ZIP count for this category (minimum 1).
- `mainThread`: `false` runs ZIP I/O on a dedicated background worker while normal world saving continues. `true` temporarily disables world/dimension saving for the duration of that category's backup, while ZIP creation and file copying still run on the background worker. Saving is restored in a `finally`-style completion callback. If multiple `mainThread: true` categories are queued, the mod restores saving and performs a world save between them before pausing saving for the next category.

Archives are written to `backupUtilsStorage/` as `backup-<name>-<yyyyMMdd-HHmmss>.zip`.
Each category gets its own archive. ZIP entries preserve paths relative to the server root.

## Commands (permission level 4)
- `/backuputils reload`: reload the config.
- `/backuputils trigger <name>`: back up one category now and restart its timer.
- `/backuputils trigger <name> persistent`: the same, but the archive name ends in `-persistent` and it is never pruned or counted towards `limit`.

## Alerts
- `webhookUrl`: Discord webhook that receives backup results.
- `pingRoleId`: ID of the role to ping, as a quoted string. Empty disables pings.
- `failuresBeforePing`: ping after this many failures in a row of one category (default 3, `0` disables). One ping per streak; a success resets it.
- `fileDropPercent`: send a silent ping when a category holds at least this percentage fewer files than its previous successful backup (default 20, `0` disables). A category can override it with its own `fileDropPercent`.

Failure counts and file counts are kept in `backupUtilsStorage/alert-state.json`.

## Important consistency note
For Minecraft/NeoForge 1.21.1, `mainThread=true` toggles the per-dimension `noSave` flag while the ZIP is produced on the background worker. This prevents ordinary dimension/chunk saves during the backup; it does not stop server ticks. It also does not freeze arbitrary mod configuration writers or every possible player-data write. Use `mainThread=true` for world-save coordination, not as a guarantee that every external file is immutable. The mod restores each dimension's previous save state after completion and on server stop.

The configuration is read from disk during ticks, so edits are picked up without restarting. If the JSON is temporarily invalid, the scheduler logs an error and retries on a later tick.
