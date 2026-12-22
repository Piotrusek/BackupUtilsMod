# Backup Utils Mod

NeoForge 1.21.1 server-side mod based on the supplied template.

## Build
Use Java 21 and run `./gradlew build` (Windows: `gradlew.bat build`).
The mod JAR is created in `build/libs/`.

## Configuration
On first server start, the mod creates `config/backuputils.json`:

```json
{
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
- `mainThread`: `false` runs ZIP I/O on a dedicated background worker; `true` performs the category backup synchronously on the server thread. Main-thread categories are processed one per tick so the server can tick/save between categories.

Archives are written to `backupUtilsStorage/` as `backup-<name>-<yyyyMMdd-HHmmss>.zip`.
Each category gets its own archive. ZIP entries preserve paths relative to the server root.

## Important consistency note
`mainThread=true` serializes file reading with the server tick/save work by doing the backup on the server thread; it does **not** explicitly disable or toggle Minecraft's autosave setting. It can cause a temporary server tick pause for large backups. For normal use, prefer `false`, and stop the server before backing up files that are actively written by third-party mods if strict consistency is required.

The configuration is read from disk during ticks, so edits are picked up without restarting. If the JSON is temporarily invalid, the scheduler logs an error and retries on a later tick.
