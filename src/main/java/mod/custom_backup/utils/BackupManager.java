package mod.custom_backup.utils;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class BackupManager {
    private static final Logger LOGGER = backuputilsmod.LOGGER;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build();
    private static final Path CONFIG = Path.of("config", "backuputils.json");
    private static final Path STORAGE = Path.of("backupUtilsStorage");
    private static final Path ALERT_STATE = STORAGE.resolve("alert-state.json");
    private static final int SUPPRESS_NOTIFICATIONS = 1 << 12; // Discord message flag for silent messages
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BackupUtils-Worker"); t.setDaemon(true); return t;
    });
    private static final long CHECK_EVERY = TimeUnit.MINUTES.toMillis(1);
    // When each category was last started, so a failing or still queued backup is not restarted every minute.
    private static final Map<String, Long> LAST_ATTEMPT = new HashMap<>();
    private static long nextCheck = 0;
    private static final Queue<Job> MAIN_THREAD_QUEUE = new ArrayDeque<>();
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final Map<ServerLevel, Boolean> ORIGINAL_NO_SAVE = new IdentityHashMap<>();
    private static volatile MinecraftServer server;
    private static boolean savePausedForBackup = false;

    private BackupManager() {}

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("backuputils")
                .requires(source -> source.hasPermission(4))
                .then(Commands.literal("reload").executes(context -> {
                    try {
                        reloadConfiguration();
                        context.getSource().sendSuccess(
                                () -> Component.literal("BackupUtils configuration reloaded successfully."), true);
                        return 1;
                    } catch (Exception e) {
                        LOGGER.error("Could not reload BackupUtils configuration.", e);
                        context.getSource().sendFailure(Component.literal(
                                "BackupUtils reload failed: " + e.getMessage()));
                        return 0;
                    }
                }))
                .then(Commands.literal("trigger")
                        .then(Commands.argument("name", StringArgumentType.string())
                                .suggests((context, builder) -> SharedSuggestionProvider.suggest(
                                        categoryNames(), builder))
                                .executes(context -> trigger(context.getSource(),
                                        StringArgumentType.getString(context, "name"), false))
                                .then(Commands.literal("persistent")
                                        .executes(context -> trigger(context.getSource(),
                                                StringArgumentType.getString(context, "name"), true))))));
    }

    /** Category names as they have to be typed: quoted when Brigadier cannot read them bare. */
    private static List<String> categoryNames() {
        return readConfigQuietly().categories.stream()
                .map(c -> c.name)
                .filter(name -> name != null && !name.isBlank())
                .map(name -> name.matches("[0-9A-Za-z_.+-]+") ? name
                        : "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                .toList();
    }

    private static int trigger(CommandSourceStack source, String name, boolean persistent) {
        MinecraftServer current = server;
        if (current == null) {
            source.sendFailure(Component.literal("BackupUtils is disabled; check the server log."));
            return 0;
        }
        try {
            Category category = readConfig().categories.stream()
                    .filter(c -> name.equals(c.name))
                    .findFirst().orElse(null);
            if (category == null) {
                source.sendFailure(Component.literal("No backup category named '" + name + "'."));
                return 0;
            }
            validate(category);
            // A manual backup of either kind restarts the automatic timer.
            LAST_ATTEMPT.put(category.name, System.currentTimeMillis());
            startJob(current, new Job(category, persistent));
            source.sendSuccess(() -> Component.literal((persistent ? "Persistent backup" : "Backup")
                    + " of '" + name + "' queued."), true);
            return 1;
        } catch (Exception e) {
            LOGGER.error("Could not trigger backup category '{}'.", name, e);
            source.sendFailure(Component.literal("BackupUtils trigger failed: " + e.getMessage()));
            return 0;
        }
    }

    private static void startJob(MinecraftServer current, Job job) {
        if (job.category().mainThread) {
            MAIN_THREAD_QUEUE.add(job);
        } else {
            WORKER.submit(() -> runSafely(current, job));
        }
    }

    private static synchronized void reloadConfiguration() throws IOException {
        BackupConfig config = readConfig();
        for (Category category : config.categories) validate(category);
        nextCheck = 0; // apply the new settings on the next tick
        LOGGER.info("Reloaded {} backup categories from {}.", config.categories.size(), CONFIG);
    }

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent event) {
        server = event.getServer();
        try {
            Files.createDirectories(CONFIG.getParent());
            Files.createDirectories(STORAGE);
            if (Files.notExists(CONFIG)) {
                Files.writeString(CONFIG, GSON.toJson(defaultConfig()), StandardOpenOption.CREATE_NEW);
                LOGGER.info("Created default {}", CONFIG);
            }
            BackupConfig config = readConfig();
            LAST_ATTEMPT.clear();
            MAIN_THREAD_QUEUE.clear();
            nextCheck = 0;
            for (Category category : config.categories) validate(category);
            LOGGER.info("Loaded {} backup categories.", config.categories.size());
        } catch (Exception e) {
            LOGGER.error("Could not initialize Backup Utils. Backups are disabled.", e);
            server = null;
        }
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        MinecraftServer current = server;
        if (current == null || !RUNNING.compareAndSet(false, true)) return;
        try {
            long now = System.currentTimeMillis();
            if (now >= nextCheck) {
                nextCheck = now + CHECK_EVERY;
                startDueBackups(current, now);
            }
            // Pause world writes only while a mainThread=true category is being copied.
            // ZIP creation itself always runs on the background worker.
            if (!savePausedForBackup) {
                Job queued = MAIN_THREAD_QUEUE.poll();
                if (queued != null) startSavePausedBackup(current, queued);
            }
        } catch (Exception e) {
            LOGGER.error("Backup scheduler error; will retry on a later tick.", e);
        } finally {
            RUNNING.set(false);
        }
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        // Restore the original save flags before vanilla performs shutdown saves.
        restoreWorldSaving();
        savePausedForBackup = false;
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        restoreWorldSaving();
        server = null;
        savePausedForBackup = false;
        MAIN_THREAD_QUEUE.clear();
        LAST_ATTEMPT.clear();
    }

    private static void startDueBackups(MinecraftServer current, long now) throws IOException {
        Path storage = current.getServerDirectory().toAbsolutePath().normalize().resolve(STORAGE);
        for (Category category : readConfig().categories) {
            validate(category);
            long last = Math.max(lastBackupTime(storage, category), LAST_ATTEMPT.getOrDefault(category.name, 0L));
            if (now - last >= TimeUnit.HOURS.toMillis(category.time)) {
                LAST_ATTEMPT.put(category.name, now);
                startJob(current, new Job(category, false));
            }
        }
    }

    /** Time of the newest archive, persistent ones included, taken from its file name; 0 if there is none. */
    private static long lastBackupTime(Path storage, Category category) throws IOException {
        Pattern name = Pattern.compile("backup-" + Pattern.quote(safeName(category))
                + "-(\\d{8}-\\d{6})(?:-\\d+)?(?:-persistent)?\\.zip");
        long newest = 0;
        if (Files.notExists(storage)) return newest;
        try (Stream<Path> files = Files.list(storage)) {
            for (Path file : files.toList()) {
                Matcher match = name.matcher(file.getFileName().toString());
                if (!match.matches()) continue;
                try {
                    newest = Math.max(newest, LocalDateTime.parse(match.group(1), DATE)
                            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
                } catch (DateTimeParseException e) {
                    LOGGER.warn("Ignoring archive with an unreadable date: {}", file.getFileName());
                }
            }
        }
        return newest;
    }

    private static String safeName(Category category) {
        return category.name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static void startSavePausedBackup(MinecraftServer current, Job job) {
        Category category = job.category();
        savePausedForBackup = true;
        ORIGINAL_NO_SAVE.clear();
        for (ServerLevel level : current.getAllLevels()) {
            ORIGINAL_NO_SAVE.put(level, level.noSave);
            level.noSave = true;
        }
        LOGGER.info("World saving paused for backup category '{}'; ZIP work is running in the background.", category.name);

        WORKER.submit(() -> {
            try {
                runSafely(current, job);
            } finally {
                try {
                    current.execute(() -> finishSavePausedBackup(current, category));
                } catch (Exception e) {
                    LOGGER.warn("Could not schedule world-save restoration after backup '{}'.", category.name, e);
                }
            }
        });
    }

    private static void finishSavePausedBackup(MinecraftServer current, Category category) {
        if (server != current) {
            restoreWorldSaving();
            savePausedForBackup = false;
            return;
        }

        restoreWorldSaving();
        savePausedForBackup = false;
        LOGGER.info("World saving re-enabled after backup category '{}'.", category.name);

        // If another save-paused backup is waiting, flush a save between the two jobs.
        if (!MAIN_THREAD_QUEUE.isEmpty()) {
            try {
                current.saveEverything(true, true, true);
            } catch (Exception e) {
                LOGGER.error("Could not save the world between queued backup categories.", e);
            }
        }
    }

    private static void restoreWorldSaving() {
        for (Map.Entry<ServerLevel, Boolean> entry : ORIGINAL_NO_SAVE.entrySet()) {
            try {
                entry.getKey().noSave = entry.getValue();
            } catch (Exception e) {
                LOGGER.warn("Could not restore a world's original save state.", e);
            }
        }
        ORIGINAL_NO_SAVE.clear();
    }

    private static BackupResult createBackup(MinecraftServer current, Job job) throws IOException {
        Category category = job.category();
        Path root = current.getServerDirectory().toAbsolutePath().normalize();
        Path storage = root.resolve(STORAGE).normalize();
        Files.createDirectories(storage);
        String safeName = safeName(category);
        String stem = "backup-" + safeName + "-" + LocalDateTime.now().format(DATE);
        String suffix = (job.persistent() ? "-persistent" : "") + ".zip";
        Path archive = storage.resolve(stem + suffix);
        // Never reuse a name: two backups of one category can start within the same second.
        for (int n = 2; Files.exists(archive); n++) archive = storage.resolve(stem + "-" + n + suffix);
        List<Path> sources = resolveSources(root, category.files);
        if (sources.isEmpty()) {
            throw new IOException("Category matched no files; no archive created.");
        }
        int fileCount;
        // Built under a temporary name so a crash cannot leave a half-written zip that counts as a backup.
        Path partial = storage.resolve(archive.getFileName() + ".tmp");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(partial))) {
            Set<Path> added = new HashSet<>();
            for (Path source : sources) {
                if (Files.isDirectory(source)) {
                    try (Stream<Path> paths = Files.walk(source)) {
                        for (Path file : paths.filter(Files::isRegularFile).toList()) addFile(root, file, zip, added);
                    }
                } else if (Files.isRegularFile(source)) {
                    addFile(root, source, zip, added);
                }
            }
            fileCount = added.size();
        } catch (Exception e) {
            Files.deleteIfExists(partial);
            throw e;
        }
        Files.move(partial, archive);
        prune(storage, safeName, category.limit);
        LOGGER.info("Created backup {} ({} files).", archive.getFileName(), fileCount);
        return new BackupResult(archive.getFileName().toString(), sources.size(), fileCount);
    }

    // Only ever called on WORKER, so the alert state needs no locking.
    private static void runSafely(MinecraftServer current, Job job) {
        Category category = job.category();
        BackupResult result;
        try {
            result = createBackup(current, job);
        } catch (Exception e) {
            LOGGER.error("Backup category '{}' failed.", category.name, e);
            reportFailure(current, category);
            return;
        }
        reportSuccess(current, category, result);
    }

    private static void reportFailure(MinecraftServer current, Category category) {
        BackupConfig config = readConfigQuietly();
        Path stateFile = current.getServerDirectory().toAbsolutePath().resolve(ALERT_STATE);
        Map<String, AlertState> states = readAlertStates(stateFile);
        AlertState state = states.computeIfAbsent(category.name, name -> new AlertState());
        state.failures++;

        String description = "The backup for **" + category.name + "** could not be completed. Check the server log for details."
                + "\nFailures in a row: **" + state.failures + "**";
        // Ping once per failure streak. If delivery fails, try again on the next failure.
        boolean ping = !state.pinged && config.failuresBeforePing > 0 && state.failures >= config.failuresBeforePing
                && validRoleId(config.pingRoleId);
        boolean sent = sendWebhook(config.webhookUrl, "Backup failed", description, 0xE74C3C,
                ping ? config.pingRoleId.trim() : null, false);
        if (ping && sent) state.pinged = true;
        writeAlertStates(stateFile, states);
    }

    private static void reportSuccess(MinecraftServer current, Category category, BackupResult result) {
        BackupConfig config = readConfigQuietly();
        Path stateFile = current.getServerDirectory().toAbsolutePath().resolve(ALERT_STATE);
        Map<String, AlertState> states = readAlertStates(stateFile);
        AlertState state = states.computeIfAbsent(category.name, name -> new AlertState());
        Integer previous = state.lastFileCount;
        state.failures = 0;
        state.pinged = false;
        state.lastFileCount = result.fileCount();
        writeAlertStates(stateFile, states);

        double threshold = category.fileDropPercent != null ? category.fileDropPercent : config.fileDropPercent;
        double drop = previous == null || previous <= 0 ? 0 : (previous - result.fileCount()) * 100.0 / previous;
        boolean dropped = threshold > 0 && drop > 0 && drop >= threshold;

        String description = "A backup for **" + category.name + "** was created successfully.\nArchive: `" + result.archive()
                + "`\nMatched sources: **" + result.sources() + "**\nFiles: **" + result.fileCount() + "**";
        if (dropped) {
            description += String.format(Locale.ROOT, "\n\n**File count dropped by %.1f%%** (%d → %d).",
                    drop, previous, result.fileCount());
            LOGGER.warn("Category '{}' file count dropped from {} to {}.", category.name, previous, result.fileCount());
        }
        String roleId = dropped && validRoleId(config.pingRoleId) ? config.pingRoleId.trim() : null;
        sendWebhook(config.webhookUrl, dropped ? "Backup completed with fewer files" : "Backup completed", description,
                dropped ? 0xF1C40F : 0x2ECC71, roleId, dropped);
    }

    private static boolean validRoleId(String roleId) {
        if (roleId == null || roleId.isBlank()) return false;
        if (roleId.trim().matches("\\d{17,20}")) return true;
        LOGGER.warn("pingRoleId '{}' is not a Discord role ID; no ping sent.", roleId);
        return false;
    }

    private static Map<String, AlertState> readAlertStates(Path file) {
        try {
            if (Files.exists(file)) {
                Map<String, AlertState> states = GSON.fromJson(Files.readString(file),
                        new TypeToken<HashMap<String, AlertState>>() {}.getType());
                if (states != null) return states;
            }
        } catch (Exception e) {
            LOGGER.warn("Could not read {}; alert history starts over.", file, e);
        }
        return new HashMap<>();
    }

    private static void writeAlertStates(Path file, Map<String, AlertState> states) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(states));
        } catch (Exception e) {
            LOGGER.warn("Could not save {}.", file, e);
        }
    }

    private static BackupConfig readConfigQuietly() {
        try {
            return readConfig();
        } catch (Exception e) {
            LOGGER.warn("Could not read alert settings from backup config.", e);
            return new BackupConfig();
        }
    }

    private static boolean sendWebhook(String webhookUrl, String title, String description, int color,
                                       String pingRoleId, boolean silent) {
        if (webhookUrl == null || webhookUrl.isBlank()) return false;
        try {
            URI uri = URI.create(webhookUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) {
                LOGGER.warn("Backup webhook URL must use HTTP or HTTPS.");
                return false;
            }

            JsonObject embed = new JsonObject();
            embed.addProperty("title", (color == 0xE74C3C ? "✕ " : color == 0xF1C40F ? "⚠ " : "✓ ") + title);
            embed.addProperty("description", description);
            embed.addProperty("color", color);
            embed.addProperty("timestamp", java.time.Instant.now().toString());

            JsonObject footer = new JsonObject();
            footer.addProperty("text", "BackupUtils • Minecraft server backups");
            embed.add("footer", footer);

            JsonObject payload = new JsonObject();
            payload.addProperty("username", "BackupUtils");
            payload.add("embeds", new com.google.gson.JsonArray());
            payload.getAsJsonArray("embeds").add(embed);

            // Mentions only notify from "content", not from inside an embed.
            // allowed_mentions limits the message to the configured role.
            JsonObject allowedMentions = new JsonObject();
            allowedMentions.add("parse", new com.google.gson.JsonArray());
            if (pingRoleId != null) {
                payload.addProperty("content", "<@&" + pingRoleId + ">");
                com.google.gson.JsonArray roles = new com.google.gson.JsonArray();
                roles.add(pingRoleId);
                allowedMentions.add("roles", roles);
            }
            payload.add("allowed_mentions", allowedMentions);
            if (silent) payload.addProperty("flags", SUPPRESS_NOTIFICATIONS);

            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(java.time.Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(payload)))
                    .build();
            HttpResponse<Void> response = HTTP.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                LOGGER.warn("Backup webhook returned HTTP {}.", response.statusCode());
                return false;
            }
            return true;
        } catch (Exception e) {
            LOGGER.warn("Could not send backup status webhook: {}", e.getMessage());
            return false;
        }
    }

    private static List<Path> resolveSources(Path root, List<String> patterns) throws IOException {
        LinkedHashSet<Path> found = new LinkedHashSet<>();
        Path storage = root.resolve(STORAGE).normalize();
        for (String raw : patterns) {
            if (raw == null || raw.isBlank()) continue;
            String normalized = raw.replace('\\', '/');
            // Check the text itself: Windows cannot turn a string containing * or ? into a Path.
            if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:.*")
                    || Arrays.asList(normalized.split("/")).contains("..")) {
                LOGGER.warn("Ignoring unsafe backup path: {}", raw);
                continue;
            }
            if (!normalized.contains("*") && !normalized.contains("?") && !normalized.contains("[")) {
                Path candidate = root.resolve(normalized).normalize();
                if (candidate.startsWith(root) && !candidate.startsWith(storage) && Files.exists(candidate)) found.add(candidate);
                continue;
            }
            PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + normalized);
            Path parent = root;
            try (Stream<Path> paths = Files.walk(parent, 8)) {
                paths.filter(p -> !p.startsWith(storage))
                     .filter(p -> matcher.matches(root.relativize(p)))
                     .forEach(found::add);
            }
        }
        return new ArrayList<>(found);
    }

    private static void addFile(Path root, Path file, ZipOutputStream zip, Set<Path> added) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        if (!normalized.startsWith(root) || !added.add(normalized)) return;
        String entry = root.relativize(normalized).toString().replace('\\', '/');
        zip.putNextEntry(new ZipEntry(entry));
        Files.copy(normalized, zip);
        zip.closeEntry();
    }

    private static void prune(Path storage, String safeName, int limit) throws IOException {
        // Automatic-style names only: skips persistent archives and categories whose names share a prefix.
        Pattern rotating = Pattern.compile("backup-" + Pattern.quote(safeName) + "-\\d{8}-\\d{6}(-\\d+)?\\.zip");
        List<Path> archives;
        try (Stream<Path> files = Files.list(storage)) {
            archives = files.filter(Files::isRegularFile)
                    .filter(p -> rotating.matcher(p.getFileName().toString()).matches())
                    .sorted(Comparator.comparingLong(BackupManager::modified).reversed()).toList();
        }
        for (int i = limit; i < archives.size(); i++) Files.deleteIfExists(archives.get(i));
    }

    private static long modified(Path path) {
        try { return Files.getLastModifiedTime(path).toMillis(); }
        catch (IOException e) { return 0L; }
    }

    private static BackupConfig readConfig() throws IOException {
        try {
            BackupConfig config = GSON.fromJson(Files.readString(CONFIG), BackupConfig.class);
            if (config == null || config.categories == null) throw new JsonParseException("Missing categories array");
            return config;
        } catch (JsonParseException e) {
            throw new IOException("Invalid JSON in " + CONFIG + ": " + e.getMessage(), e);
        }
    }

    private static void validate(Category c) {
        if (c.name == null || c.name.isBlank()) throw new IllegalArgumentException("Every category needs a non-empty name.");
        if (c.files == null || c.files.isEmpty()) throw new IllegalArgumentException("Category " + c.name + " needs files.");
        if (c.time < 1) throw new IllegalArgumentException("Category " + c.name + ": time must be at least 1 hour.");
        if (c.limit < 1) throw new IllegalArgumentException("Category " + c.name + ": limit must be at least 1.");
    }

    private static BackupConfig defaultConfig() {
        BackupConfig config = new BackupConfig();
        Category c = new Category();
        c.name = "configs"; c.files = List.of("config/*", "configfile.txt");
        c.time = 24; c.limit = 3; c.mainThread = false;
        config.webhookUrl = "";
        config.pingRoleId = "";
        config.categories = List.of(c);
        return config;
    }

    private static final class BackupConfig {
        String webhookUrl = "";
        String pingRoleId = "";
        int failuresBeforePing = 3;
        double fileDropPercent = 20;
        List<Category> categories = new ArrayList<>();
    }
    private static final class Category {
        String name;
        List<String> files = new ArrayList<>();
        int time = 24;
        int limit = 3;
        boolean mainThread = false;
        Double fileDropPercent; // optional override of the global value
    }
    private static final class AlertState {
        int failures;
        boolean pinged;
        Integer lastFileCount;
    }
    private record Job(Category category, boolean persistent) {}
    private record BackupResult(String archive, int sources, int fileCount) {}
}
