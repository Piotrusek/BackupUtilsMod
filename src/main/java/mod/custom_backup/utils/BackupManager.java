package mod.custom_backup.utils;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.minecraft.server.MinecraftServer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerTickEvent;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class BackupManager {
    private static final Logger LOGGER = backuputilsmod.LOGGER;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG = Path.of("config", "backuputils.json");
    private static final Path STORAGE = Path.of("backupUtilsStorage");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BackupUtils-Worker"); t.setDaemon(true); return t;
    });
    private static final Map<String, Long> NEXT_RUN = new HashMap<>();
    private static final Queue<Category> MAIN_THREAD_QUEUE = new ArrayDeque<>();
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static volatile MinecraftServer server;

    private BackupManager() {}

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
            NEXT_RUN.clear();
            MAIN_THREAD_QUEUE.clear();
            long now = System.currentTimeMillis();
            for (Category category : config.categories) {
                validate(category);
                NEXT_RUN.put(category.name, now + TimeUnit.HOURS.toMillis(category.time));
            }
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
            BackupConfig config = readConfig();
            long now = System.currentTimeMillis();
            for (Category category : config.categories) {
                validate(category);
                long due = NEXT_RUN.getOrDefault(category.name, now + TimeUnit.HOURS.toMillis(category.time));
                if (now >= due) {
                    NEXT_RUN.put(category.name, now + TimeUnit.HOURS.toMillis(category.time));
                    if (category.mainThread) {
                        MAIN_THREAD_QUEUE.add(category);
                    } else {
                        WORKER.submit(() -> runSafely(current, category));
                    }
                }
            }
            // One main-thread category per tick, leaving the server free to tick/save between categories.
            Category queued = MAIN_THREAD_QUEUE.poll();
            if (queued != null) runSafely(current, queued);
        } catch (Exception e) {
            LOGGER.error("Backup scheduler error; will retry on a later tick.", e);
        } finally {
            RUNNING.set(false);
        }
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        server = null;
        MAIN_THREAD_QUEUE.clear();
        NEXT_RUN.clear();
    }

    private static void runSafely(MinecraftServer current, Category category) {
        try {
            createBackup(current, category);
        } catch (Exception e) {
            LOGGER.error("Backup category '{}' failed.", category.name, e);
        }
    }

    private static void createBackup(MinecraftServer current, Category category) throws IOException {
        Path root = current.getServerDirectory().toAbsolutePath().normalize();
        Path storage = root.resolve(STORAGE).normalize();
        Files.createDirectories(storage);
        String safeName = category.name.replaceAll("[^A-Za-z0-9._-]", "_");
        Path archive = storage.resolve("backup-" + safeName + "-" + LocalDateTime.now().format(DATE) + ".zip");
        List<Path> sources = resolveSources(root, category.files);
        if (sources.isEmpty()) {
            LOGGER.warn("Category '{}' matched no files; no archive created.", category.name);
            return;
        }
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive, StandardOpenOption.CREATE_NEW))) {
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
        } catch (Exception e) {
            Files.deleteIfExists(archive);
            throw e;
        }
        prune(storage, safeName, category.limit);
        LOGGER.info("Created backup {} ({} source matches).", archive.getFileName(), sources.size());
    }

    private static List<Path> resolveSources(Path root, List<String> patterns) throws IOException {
        LinkedHashSet<Path> found = new LinkedHashSet<>();
        Path storage = root.resolve(STORAGE).normalize();
        for (String raw : patterns) {
            if (raw == null || raw.isBlank()) continue;
            String normalized = raw.replace('\\', '/');
            Path relative = Path.of(normalized).normalize();
            if (relative.isAbsolute() || relative.startsWith("..")) {
                LOGGER.warn("Ignoring unsafe backup path: {}", raw);
                continue;
            }
            if (!normalized.contains("*") && !normalized.contains("?") && !normalized.contains("[")) {
                Path candidate = root.resolve(relative).normalize();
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
        String prefix = "backup-" + safeName + "-";
        List<Path> archives;
        try (Stream<Path> files = Files.list(storage)) {
            archives = files.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().startsWith(prefix) && p.toString().endsWith(".zip"))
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
        config.categories = List.of(c);
        return config;
    }

    private static final class BackupConfig { List<Category> categories = new ArrayList<>(); }
    private static final class Category {
        String name;
        List<String> files = new ArrayList<>();
        int time = 24;
        int limit = 3;
        boolean mainThread = false;
    }
}
