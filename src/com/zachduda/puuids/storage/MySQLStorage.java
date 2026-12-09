package com.zachduda.puuids.storage;

import com.zachduda.puuids.Main;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

public final class MySQLStorage {

    private static final String[] MYSQL_DRIVERS = {"com.mysql.cj.jdbc.Driver", "com.mysql.jdbc.Driver"};
    private static final String MARIADB_DRIVER = "org.mariadb.jdbc.Driver";

    /** Players handled per round trip when importing, so a big database can't eat the heap. */
    private static final int IMPORT_PAGE = 250;
    /** Files read per transaction when exporting. */
    private static final int EXPORT_BATCH = 200;
    /** How long a repeated failure stays quiet in the console. */
    private static final long LOG_MUTE_MS = 60_000L;
    /** How long to leave the database alone after it couldn't be reached. */
    private static final long BACKOFF_MS = 15_000L;
    /** Table names read back from the database, before they go into SQL. */
    private static final Pattern TABLE_NAME = Pattern.compile("[A-Za-z0-9_]{1,64}");

    private final Main plugin;
    private final MySQLSettings settings;
    private final String playerstable;
    private final String registrytable;

    private final LinkedBlockingDeque<Op> queue = new LinkedBlockingDeque<>();
    private final Set<String> ensured = ConcurrentHashMap.newKeySet();
    private final Set<String> longpathwarned = ConcurrentHashMap.newKeySet();
    private final Set<String> badrowwarned = ConcurrentHashMap.newKeySet();
    // Plugin name -> its data table, as registered in the database. Keeps every plugin on its own table.
    private final Map<String, String> tablenames = new ConcurrentHashMap<>();
    // Table names this server made up -> the table another server had already registered for that plugin.
    private final Map<String, String> moved = new ConcurrentHashMap<>();

    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean longtask = new AtomicBoolean();

    private volatile ConnectionPool pool;
    private volatile ScheduledExecutorService worker;
    private volatile boolean connected;
    private volatile String lasterror;
    private volatile long quietuntil;
    private volatile long retryafter;

    public MySQLStorage(Main plugin, MySQLSettings settings) {
        this.plugin = plugin;
        this.settings = settings;
        this.playerstable = Tables.players(settings.prefix);
        this.registrytable = Tables.registry(settings.prefix);
    }

    // Lifecycle ---------------------------------------------------------------------------

    public boolean start() {
        if (!running.compareAndSet(false, true)) {
            return connected;
        }

        final String driver = resolveDriver();
        if (driver == null) {
            plugin.getLogger().severe("MySQL is enabled in your config.yml, but this server has no MySQL JDBC driver.");
            plugin.getLogger().severe("Add a MySQL (or MariaDB) connector to your server, or set MySQL.Enabled to false.");
            running.set(false);
            return false;
        }

        plugin.debug("Using JDBC driver " + driver);
        pool = new ConnectionPool(url(driver), properties(), settings.poolsize, settings.connecttimeout);

        try {
            withConnection(connection -> {
                try (Statement st = connection.createStatement()) {
                    st.executeUpdate(Tables.createPlayers(playerstable));
                    st.executeUpdate(Tables.createRegistry(registrytable));
                }
                widenUsernameColumn(connection);
                tablenames.putAll(readRegistry(connection, 0));
                return null;
            });
        } catch (SQLException | RuntimeException err) {
            plugin.getLogger().severe("Unable to connect to MySQL at " + settings.describe() + ": " + err.getMessage());
            plugin.getLogger().severe("puuids will keep saving to file only. Fix the connection and run /puuids mysql reconnect.");
            lasterror = err.getMessage();
            pool.close();
            pool = null;
            running.set(false);
            return false;
        }

        connected = true;
        lasterror = null;

        final ThreadFactory factory = task -> {
            final Thread thread = new Thread(task, "PUUIDs-MySQL");
            thread.setDaemon(true);
            return thread;
        };
        final ScheduledExecutorService service = Executors.newSingleThreadScheduledExecutor(factory);
        service.scheduleWithFixedDelay(this::flushQuietly, settings.flushms, settings.flushms, TimeUnit.MILLISECONDS);
        worker = service;

        plugin.getLogger().info("Connected to MySQL at " + settings.describe() + ". Player data will be mirrored there.");
        return true;
    }

    private void widenUsernameColumn(Connection connection) {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND COLUMN_NAME='username'")) {
            ps.setString(1, playerstable);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || rs.getLong(1) >= Tables.MAX_USERNAME) {
                    return;
                }
            }
            try (Statement st = connection.createStatement()) {
                st.executeUpdate(Tables.widenUsername(playerstable));
            }
            plugin.debug("Widened the username column of " + playerstable + ".");
        } catch (SQLException err) {
            plugin.getLogger().warning("Unable to widen the username column of " + playerstable
                    + " (names over 16 characters may not mirror): " + err.getMessage());
        }
    }

    public void shutdown() {
        final ScheduledExecutorService service = worker;
        worker = null;

        boolean stopped = true;
        if (service != null) {
            service.shutdown();
            try {
                if (!service.awaitTermination(5, TimeUnit.SECONDS)) {
                    service.shutdownNow();
                    stopped = service.awaitTermination(5, TimeUnit.SECONDS);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                service.shutdownNow();
                stopped = false;
            }
        }

        final int leftover = queue.size();
        if (!stopped) {
            // Flushing here too would send changes alongside the worker's, possibly out of order.
            if (leftover > 0) {
                plugin.getLogger().warning("The MySQL worker didn't stop in time; " + leftover + " queued changes"
                        + " weren't sent. Run /puuids mysql export once MySQL is healthy.");
            }
        } else if (leftover > 0 && connected) {
            plugin.getLogger().info("Sending " + leftover + " leftover changes to MySQL...");
        }

        retryafter = 0; // Don't let an earlier backoff skip the last flush.
        for (int attempt = 0; stopped && attempt < 200 && !queue.isEmpty(); attempt++) {
            final int before = queue.size();
            flushQuietly();
            if (queue.size() >= before) {
                // No progress.
                break;
            }
        }

        final ConnectionPool open = pool;
        pool = null;
        if (open != null) {
            open.close();
        }

        connected = false;
        running.set(false);
        queue.clear();
        ensured.clear();
    }

    public MySQLSettings settings() {
        return settings;
    }

    public boolean isConnected() {
        return connected;
    }

    public int queued() {
        return queue.size();
    }

    public List<String> status() {
        final List<String> lines = new ArrayList<>();
        lines.add("&8&l> &fServer: &e" + settings.describe());
        lines.add("&8&l> &fConnected: " + (connected ? "&a&lYES" : "&c&lNO"));
        lines.add("&8&l> &fQueued Changes: &e" + queue.size());
        lines.add("&8&l> &fChanges Written: &e" + written.get());
        lines.add("&8&l> &fPlugin Tables: &e" + ensured.size());
        if (dropped.get() > 0) {
            lines.add("&8&l> &fDropped Changes: &c" + dropped.get());
        }
        if (lasterror != null) {
            lines.add("&8&l> &6&lLAST ERROR: &f" + lasterror);
        }
        return lines;
    }

    // Mirroring ---------------------------------------------------------------------------

    public void mirrorPlayer(String uuid, String username, String ip, long laston, long timeplayed) {
        if (uuid == null) {
            return;
        }
        enqueue(new Op.Player(playerstable, uuid, username, ip, laston, timeplayed));
    }

    /**
     * Mirrors one plugin write, after the file it belongs to has been saved.
     *
     * @param saved looks up a path under the plugin's section of the saved file.
     */
    public void mirrorSet(String pluginname, String uuid, String path, Function<String, Object> saved) {
        if (uuid == null || pluginname == null || path == null) {
            return;
        }

        if (tooLong(pluginname, path, "mirroring")) {
            return;
        }

        final String table = tableFor(pluginname);
        final Object current = saved.apply(path);

        // A write can turn a parent that held a value into a section, even one that then ends up empty.
        dropParents(table, pluginname, uuid, path, saved);

        if (current == null) {
            // Matches a null in the file: drops the value and everything under it.
            enqueue(new Op.Remove(table, pluginname, uuid, path, true));
            return;
        }

        if (isSection(current)) {
            // Replaces whatever was at the path, a value saved there before included.
            enqueue(new Op.Remove(table, pluginname, uuid, path, true));
            queueLeaves(table, pluginname, uuid, path, current);
            return;
        }

        enqueue(new Op.Remove(table, pluginname, uuid, path, false));
        queueValue(table, pluginname, uuid, path, current);
    }

    // The row at each parent goes unless the saved file still has a value (not a section) there.
    private void dropParents(String table, String pluginname, String uuid, String path, Function<String, Object> saved) {
        for (int dot = path.indexOf('.'); dot > 0; dot = path.indexOf('.', dot + 1)) {
            final String parent = path.substring(0, dot);
            final Object there = saved.apply(parent);
            if (there == null || isSection(there)) {
                enqueue(Op.Remove.exact(table, pluginname, uuid, parent));
            }
        }
    }

    // A section, or a plain map, which the file loads back as one. A serialized object is a single value.
    private static boolean isSection(Object value) {
        return value instanceof ConfigurationSection
                || (value instanceof Map<?, ?> map && !map.containsKey("=="));
    }

    // One row per value, as an export writes them.
    private void queueLeaves(String table, String pluginname, String uuid, String path, Object value) {
        if (value instanceof ConfigurationSection section) {
            for (String key : section.getKeys(false)) {
                queueLeaves(table, pluginname, uuid, path + "." + key, section.get(key));
            }
        } else if (isSection(value)) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                queueLeaves(table, pluginname, uuid, path + "." + entry.getKey(), entry.getValue());
            }
        } else if (value != null) {
            queueValue(table, pluginname, uuid, path, value);
        }
    }

    public void mirrorClear(String pluginname, String uuid) {
        if (uuid == null || pluginname == null) {
            return;
        }
        enqueue(new Op.Clear(tableFor(pluginname), pluginname, uuid));
    }

    /** The table a plugin's values live in: the registered one, or a new name no other plugin uses. */
    private String tableFor(String pluginname) {
        final String known = tablenames.get(pluginname);
        if (known != null) {
            return known;
        }
        synchronized (tablenames) {
            final String again = tablenames.get(pluginname);
            if (again != null) {
                return again;
            }
            String table = Tables.data(settings.prefix, pluginname);
            if (tablenames.containsValue(table)) {
                // Another plugin's name cleans up to the same table name.
                table = Tables.dataUnique(settings.prefix, pluginname);
            }
            tablenames.put(pluginname, table);
            return table;
        }
    }

    private void queueValue(String table, String pluginname, String uuid, String path, Object value) {
        if (tooLong(pluginname, path, "mirroring")) {
            return;
        }
        enqueue(new Op.Set(table, pluginname, uuid, path, ValueCodec.encode(value)));
    }

    private boolean tooLong(String pluginname, String path, String what) {
        if (path.length() <= Op.MAX_PATH) {
            return false;
        }
        if (longpathwarned.size() < 500 && longpathwarned.add(pluginname + "." + path)) {
            plugin.getLogger().warning("Skipping " + pluginname + "'s path '" + path + "' when " + what
                    + " to MySQL: paths over " + Op.MAX_PATH + " characters can't be indexed.");
        }
        return true;
    }

    private void enqueue(Op op) {
        if (!connected) {
            return;
        }

        queue.add(op);

        while (queue.size() > settings.maxqueued) {
            if (queue.poll() == null) {
                break;
            }
            final long total = dropped.incrementAndGet();
            if (total == 1 || quiet()) {
                plugin.getLogger().warning("MySQL is too far behind; dropping queued changes ("
                        + total + " so far). Run /puuids mysql export once it is healthy again.");
            }
        }
    }

    // Writing -----------------------------------------------------------------------------

    private void flushQuietly() {
        try {
            flush();
        } catch (Throwable err) {
            fail("Unexpected error while writing to MySQL", err);
        }
    }

    private void flush() {
        if (!connected || queue.isEmpty() || pool == null) {
            return;
        }

        if (System.currentTimeMillis() < retryafter) {
            return;
        }

        final List<Op> batch = new ArrayList<>(Math.min(queue.size(), 5000));
        Op op;
        while (batch.size() < 5000 && (op = queue.poll()) != null) {
            batch.add(op);
        }

        if (batch.isEmpty()) {
            return;
        }

        final List<Op> ready = reduce(retarget(batch));

        try {
            final int sent = withConnection(connection -> {
                final List<Op> ops = ensureTables(connection, ready);
                apply(connection, ops);
                return ops.size();
            });
            written.addAndGet(sent);
            retryafter = 0;
            lasterror = null;
        } catch (SQLException err) {
            if (connectionProblem(err)) {
                requeue(ready, 0);
                fail("Unable to write " + ready.size() + " changes to MySQL", err);
                return;
            }
            // The database rejected the batch, so retrying it unchanged would fail forever.
            fail("MySQL rejected a batch of " + ready.size() + " changes; sending them one at a time", err);
            isolate(ready);
        }
    }

    private void requeue(List<Op> ops, int from) {
        for (int i = ops.size() - 1; i >= from; i--) {
            queue.addFirst(ops.get(i));
        }
        retryafter = System.currentTimeMillis() + BACKOFF_MS;
    }

    /** Applies a rejected batch change by change, dropping only the ones MySQL refuses. */
    private void isolate(List<Op> ready) {
        final int[] done = {0};
        try {
            withConnection(connection -> {
                for (Op op : ready) {
                    try {
                        // Per change, so a table that can't be created only costs its own changes.
                        final List<Op> one = ensureTables(connection, retarget(Collections.singletonList(op)));
                        apply(connection, one);
                        written.incrementAndGet();
                    } catch (SQLException bad) {
                        if (connectionProblem(bad)) {
                            throw bad;
                        }
                        final long total = dropped.incrementAndGet();
                        if (total <= 20 || quiet()) {
                            plugin.getLogger().warning("Dropped a change MySQL refused (table " + op.table
                                    + ", player " + op.uuid + "): " + bad.getMessage());
                        }
                    }
                    done[0]++;
                }
                return null;
            });
            retryafter = 0;
        } catch (SQLException err) {
            requeue(ready, done[0]);
            fail("Unable to write " + (ready.size() - done[0]) + " changes to MySQL", err);
        }
    }

    /** Whether a failure is about reaching the database rather than what was sent to it. */
    private static boolean connectionProblem(SQLException err) {
        for (Throwable cause = err; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLTransientConnectionException
                    || cause instanceof java.sql.SQLNonTransientConnectionException
                    || cause instanceof java.sql.SQLRecoverableException
                    || cause instanceof java.sql.SQLTimeoutException
                    || cause instanceof java.io.IOException) {
                return true;
            }
            if (cause instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("08")) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    // Ops made before a plugin's table turned out to be registered elsewhere go to the registered one.
    private List<Op> retarget(List<Op> ops) {
        if (moved.isEmpty()) {
            return ops;
        }
        final List<Op> out = new ArrayList<>(ops.size());
        for (Op op : ops) {
            final String to = moved.get(op.table);
            out.add(to == null || op.plugin == null ? op : op.withTable(to));
        }
        return out;
    }

    /** Creates any missing tables, and returns the batch with every op pointed at its registered table. */
    private List<Op> ensureTables(Connection connection, List<Op> batch) throws SQLException {
        final Map<String, String> missing = new LinkedHashMap<>();
        for (Op op : batch) {
            if (op.plugin != null && !ensured.contains(op.table)) {
                missing.put(op.table, op.plugin);
            }
        }

        if (missing.isEmpty()) {
            return batch;
        }

        boolean redirected = false;

        for (Map.Entry<String, String> entry : missing.entrySet()) {
            final String table = entry.getKey();
            final String pluginname = entry.getValue();
            try (Statement st = connection.createStatement()) {
                st.executeUpdate(Tables.createData(table));
            }
            binaryPaths(connection, table);
            // Never repoints an existing entry: another server may have registered this plugin first.
            try (PreparedStatement ps = connection.prepareStatement("INSERT INTO `" + registrytable
                    + "` (`plugin`,`table_name`,`updated`) VALUES (?,?,?)"
                    + " ON DUPLICATE KEY UPDATE `updated`=VALUES(`updated`)")) {
                ps.setString(1, pluginname);
                ps.setString(2, table);
                ps.setLong(3, System.currentTimeMillis());
                ps.executeUpdate();
            }
            final String registered = registeredTable(connection, pluginname);
            if (registered != null && !registered.equals(table)) {
                // Use the registered table from now on, so imports find everything.
                tablenames.put(pluginname, registered);
                moved.put(table, registered);
                redirected = true;
                plugin.getLogger().warning(pluginname + "'s MySQL data is registered under " + registered
                        + ", not " + table + "; new changes will go there.");
            }
            ensured.add(table);
            plugin.debug("MySQL table " + table + " is ready for " + pluginname + ".");
        }

        if (!redirected) {
            return batch;
        }
        // Also makes sure the registered tables exist.
        return ensureTables(connection, reduce(retarget(batch)));
    }

    private String registeredTable(Connection connection, String pluginname) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT `table_name` FROM `" + registrytable + "` WHERE `plugin`=?")) {
            ps.setString(1, pluginname);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                final String table = rs.getString(1);
                return table != null && TABLE_NAME.matcher(table).matches() ? table : null;
            }
        }
    }

    // Tables made by 5.0.0 compared paths ignoring case, so "Home" and "home" were the same row. One-time fix.
    private void binaryPaths(Connection connection, String table) {
        try {
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT COLLATION_NAME FROM information_schema.COLUMNS"
                            + " WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND COLUMN_NAME='path'")) {
                ps.setString(1, table);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || Tables.PATH_COLLATION.equalsIgnoreCase(rs.getString(1))) {
                        return;
                    }
                }
            }
            plugin.getLogger().info("Making paths in MySQL table " + table + " case-sensitive (one time only)...");
            try (Statement st = connection.createStatement()) {
                st.executeUpdate(Tables.binaryPaths(table));
            }
            plugin.getLogger().info("Paths in " + table + " are now case-sensitive.");
        } catch (SQLException err) {
            plugin.getLogger().warning("Unable to make paths in " + table
                    + " case-sensitive (paths that differ only in case may overwrite each other): " + err.getMessage());
        }
    }

    private List<Op> reduce(List<Op> ops) {
        final Map<String, Op.Player> players = new LinkedHashMap<>();
        final Map<String, List<Pending>> bytable = new LinkedHashMap<>();
        final Map<String, Pending> pending = new LinkedHashMap<>();

        for (Op op : ops) {
            if (op instanceof Op.Player) {
                players.put(op.uuid, (Op.Player) op);
                continue;
            }

            final Pending forplayer = pending.computeIfAbsent(op.table + '\0' + op.uuid, key -> {
                final Pending created = new Pending();
                bytable.computeIfAbsent(op.table, k -> new ArrayList<>()).add(created);
                return created;
            });
            forplayer.add(op);
        }

        final List<Op> out = new ArrayList<>(ops.size());
        out.addAll(players.values());

        for (List<Pending> table : bytable.values()) {
            for (Pending entry : table) {
                if (entry.clear != null) {
                    out.add(entry.clear);
                }
            }
            // Removals don't depend on each other's order, so like ones are grouped into one statement.
            final Map<String, List<Op.Remove>> removals = new LinkedHashMap<>();
            for (Pending entry : table) {
                for (Op.Remove remove : entry.removes.values()) {
                    removals.computeIfAbsent(remove.batchKey(), k -> new ArrayList<>()).add(remove);
                }
            }
            for (List<Op.Remove> alike : removals.values()) {
                out.addAll(alike);
            }
            for (Pending entry : table) {
                out.addAll(entry.sets.values());
            }
        }

        return out;
    }

    private static final class Pending {
        private Op.Clear clear;
        private final Map<String, Op.Remove> removes = new LinkedHashMap<>();
        private final Map<String, Op.Set> sets = new LinkedHashMap<>();

        private void add(Op op) {
            if (op instanceof Op.Clear) {
                // Nothing queued before this matters.
                clear = (Op.Clear) op;
                removes.clear();
                sets.clear();
                return;
            }

            if (op instanceof Op.Remove remove) {
                sets.keySet().removeIf(remove::covers);

                if (clear != null) {
                    return;
                }

                if (remove.children) {
                    removes.keySet().removeIf(path -> path.startsWith(remove.path + "."));
                }
                final Op.Remove earlier = removes.get(remove.path);
                // Whatever an earlier removal at the same path deleted still has to go.
                removes.put(remove.path, earlier == null ? remove : remove.and(earlier));
                return;
            }

            final Op.Set set = (Op.Set) op;
            sets.put(set.path, set);
        }
    }

    private void apply(Connection connection, List<Op> batch) throws SQLException {
        final boolean autocommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            int index = 0;
            while (index < batch.size()) {
                final Op first = batch.get(index);
                final String key = first.batchKey();

                try (PreparedStatement ps = connection.prepareStatement(first.sql())) {
                    while (index < batch.size() && batch.get(index).batchKey().equals(key)) {
                        batch.get(index).bind(ps);
                        ps.addBatch();
                        index++;
                    }
                    ps.executeBatch();
                }
            }
            connection.commit();
        } catch (SQLException | RuntimeException err) {
            try {
                connection.rollback();
            } catch (SQLException ignored) {
            }
            throw err;
        } finally {
            try {
                connection.setAutoCommit(autocommit);
            } catch (SQLException ignored) {
            }
        }
    }

    // Export ------------------------------------------------------------------------------

    public void exportAll(Consumer<String> progress, Runnable then) {
        final boolean queued = submit(() -> {
            if (!longtask.compareAndSet(false, true)) {
                progress.accept("&c&lBusy. &fAnother MySQL import or export is already running.");
                finish(then);
                return;
            }

            final long start = System.currentTimeMillis();
            try {
                final File[] files = dataFiles();
                if (files.length == 0) {
                    progress.accept("&6&lNothing To Do. &fThere are no data files to export.");
                    return;
                }

                progress.accept("&7&oExporting " + files.length + " players to MySQL...");

                int exported = 0;
                final List<Op> batch = new ArrayList<>();

                for (File file : files) {
                    final String uuid = file.getName().substring(0, file.getName().length() - 4);
                    if (!Main.validKey(uuid)) {
                        continue;
                    }
                    // Read-only, so a cached copy is fine; the rest are parsed without being cached.
                    final FileConfiguration data = FileStore.peek(file);
                    collect(uuid, data, batch);
                    exported++;

                    if (exported % EXPORT_BATCH == 0) {
                        write(batch);
                        batch.clear();
                        progress.accept("&7&oExported " + exported + " / " + files.length + " players...");
                    }
                }

                write(batch);
                progress.accept("&a&lDone. &fExported &7&l" + exported + "&f players to MySQL in &7&l"
                        + (System.currentTimeMillis() - start) + "ms");
            } catch (SQLException err) {
                fail("Export to MySQL failed", err);
                progress.accept("&c&lFailed. &fMySQL rejected the export: " + err.getMessage());
            } finally {
                longtask.set(false);
                finish(then);
            }
        });

        if (!queued) {
            // Release whoever is waiting.
            finish(then);
        }
    }

    public void clearPluginData(List<String> uuids, Consumer<String> progress) {
        if (uuids == null || uuids.isEmpty()) {
            return;
        }

        final List<String> targets = new ArrayList<>(uuids);
        targets.removeIf(java.util.Objects::isNull);

        submit(() -> {
            try {
                flush();

                final Map<String, String> tables = pluginTables(0);
                for (Map.Entry<String, String> entry : tables.entrySet()) {
                    final String table = entry.getValue();
                    for (int from = 0; from < targets.size(); from += IMPORT_PAGE) {
                        final List<String> page = targets.subList(from, Math.min(targets.size(), from + IMPORT_PAGE));
                        final List<Op> deletes = new ArrayList<>(page.size());
                        for (String uuid : page) {
                            deletes.add(new Op.Clear(table, entry.getKey(), uuid));
                        }
                        write(deletes);
                    }
                }
                progress.accept("&a&lDone. &fCleared the same data out of MySQL.");
            } catch (SQLException err) {
                fail("Unable to clear plugin data from MySQL", err);
                progress.accept("&c&lHeads Up. &fThe files were reset, but MySQL still holds the old data: "
                        + err.getMessage());
            }
        });
    }

    private void collect(String uuid, FileConfiguration data, List<Op> batch) {
        batch.add(new Op.Player(playerstable, uuid,
                data.getString("Username"), data.getString("IP"),
                data.getLong("Last-On"), data.getLong("Time-Played")));

        final ConfigurationSection plugins = data.getConfigurationSection("Plugins");
        if (plugins == null) {
            return;
        }

        for (String pluginname : plugins.getKeys(false)) {
            final ConfigurationSection section = plugins.getConfigurationSection(pluginname);
            if (section == null) {
                continue;
            }

            final String table = tableFor(pluginname);
            // Also removes rows deleted from the file, but only for plugins this file has a
            // section for; other servers' plugins are left alone.
            batch.add(new Op.Clear(table, pluginname, uuid));
            for (String path : section.getKeys(true)) {
                final Object value = section.get(path);
                if (value == null || value instanceof ConfigurationSection) {
                    continue;
                }
                if (tooLong(pluginname, path, "exporting")) {
                    continue;
                }
                batch.add(new Op.Set(table, pluginname, uuid, path, ValueCodec.encode(value)));
            }
        }
    }

    private void write(List<Op> batch) throws SQLException {
        if (batch.isEmpty()) {
            return;
        }
        final List<Op> ready = reduce(retarget(batch));
        final int sent = withConnection(connection -> {
            final List<Op> ops = ensureTables(connection, ready);
            apply(connection, ops);
            return ops.size();
        });
        written.addAndGet(sent);
    }

    // Import ------------------------------------------------------------------------------

    public void importAll(Consumer<String> progress, Runnable then) {
        final boolean queued = submit(() -> {
            if (!longtask.compareAndSet(false, true)) {
                progress.accept("&c&lBusy. &fAnother MySQL import or export is already running.");
                finish(then);
                return;
            }

            final long start = System.currentTimeMillis();
            // Queued changes wait and land on the imported files afterwards.
            plugin.pauseSaving();
            try {
                final Map<String, String> tables = pluginTables(0);
                int imported = 0;
                String cursor = "";

                while (true) {
                    final List<PlayerRow> page = playerPage(cursor);
                    if (page.isEmpty()) {
                        break;
                    }

                    final Map<String, Map<String, Map<String, String>>> values = valuesFor(tables, page, 0);

                    for (PlayerRow row : page) {
                        applyToFile(row, values.get(row.uuid), true);
                        imported++;
                    }

                    cursor = page.getLast().uuid;
                    progress.accept("&7&oImported " + imported + " players...");
                }

                progress.accept("&a&lDone. &fImported &7&l" + imported + "&f players from MySQL in &7&l"
                        + (System.currentTimeMillis() - start) + "ms");
            } catch (SQLException err) {
                fail("Import from MySQL failed", err);
                progress.accept("&c&lFailed. &fMySQL rejected the import: " + err.getMessage());
            } finally {
                plugin.resumeSaving();
                longtask.set(false);
                finish(then);
            }
        });

        if (!queued) {
            finish(then);
        }
    }

    /**
     * Refreshes one player's file from MySQL on the calling thread, for a login that is about to go
     * ahead. Each query waits at most Connection-Timeout-Seconds, and while the database is unreachable
     * this returns straight away, so logins never queue behind a dead connection.
     */
    public void pullPlayerNow(String uuid) {
        if (!connected || !Main.validKey(uuid)) {
            return;
        }
        if (System.currentTimeMillis() < retryafter) {
            plugin.debug("MySQL was unreachable moments ago; using the local file for " + uuid + ".");
            return;
        }

        final int timeout = settings.connecttimeout;
        final long timed = plugin.debugStart();
        try {
            final PlayerRow row = playerRow(uuid, timeout);
            if (row == null) {
                plugin.debug("No MySQL record for " + uuid + " yet.");
                return;
            }
            final Map<String, String> tables = pluginTables(timeout);
            final Map<String, Map<String, Map<String, String>>> values =
                    valuesFor(tables, Collections.singletonList(row), timeout);
            if (applyToFile(row, values.get(uuid), false)) {
                plugin.debug("Refreshed " + uuid + "'s file from MySQL.");
            } else {
                plugin.debug("Kept " + uuid + "'s local file, which is at least as recent as MySQL's copy.");
            }
        } catch (SQLException err) {
            if (connectionProblem(err)) {
                retryafter = System.currentTimeMillis() + BACKOFF_MS;
            }
            fail("Unable to read " + uuid + " from MySQL, so the local file was used", err);
        } finally {
            plugin.debugTook("GET MySQL pull of " + uuid, timed);
        }
    }

    private Map<String, String> pluginTables(int timeout) throws SQLException {
        final Map<String, String> tables = withConnection(connection -> readRegistry(connection, timeout));
        for (Map.Entry<String, String> entry : tables.entrySet()) {
            tablenames.putIfAbsent(entry.getKey(), entry.getValue());
        }
        return tables;
    }

    // Plugin name -> table. Rows that don't hold a usable plugin and table name are skipped.
    private Map<String, String> readRegistry(Connection connection, int timeout) throws SQLException {
        final Map<String, String> tables = new LinkedHashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT `plugin`,`table_name` FROM `" + registrytable + "`")) {
            ps.setQueryTimeout(timeout);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    final String pluginname = rs.getString(1);
                    final String table = rs.getString(2);
                    if (pluginname == null || pluginname.isEmpty() || table == null || !TABLE_NAME.matcher(table).matches()) {
                        warnBadRow("registry entry " + pluginname + " -> " + table);
                        continue;
                    }
                    tables.put(pluginname, table);
                }
            }
        }
        return tables;
    }

    private void warnBadRow(String what) {
        if (badrowwarned.size() < 100 && badrowwarned.add(what)) {
            plugin.getLogger().warning("Ignoring an unusable MySQL " + what + ".");
        }
    }

    private List<PlayerRow> playerPage(String after) throws SQLException {
        return withConnection(connection -> {
            final List<PlayerRow> rows = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT `uuid`,`username`,`ip`,`last_on`,`time_played` FROM `" + playerstable + "`"
                            + " WHERE `uuid` > ? ORDER BY `uuid` ASC LIMIT " + IMPORT_PAGE)) {
                ps.setString(1, after);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new PlayerRow(rs.getString(1), rs.getString(2), rs.getString(3),
                                rs.getLong(4), rs.getLong(5)));
                    }
                }
            }
            return rows;
        });
    }

    private PlayerRow playerRow(String uuid, int timeout) throws SQLException {
        return withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT `uuid`,`username`,`ip`,`last_on`,`time_played` FROM `" + playerstable + "` WHERE `uuid`=?")) {
                ps.setQueryTimeout(timeout);
                ps.setString(1, uuid);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    return new PlayerRow(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getLong(4), rs.getLong(5));
                }
            }
        });
    }

    private Map<String, Map<String, Map<String, String>>> valuesFor(Map<String, String> tables, List<PlayerRow> page,
                                                                    int timeout) throws SQLException {
        final Map<String, Map<String, Map<String, String>>> out = new LinkedHashMap<>();
        if (tables.isEmpty() || page.isEmpty()) {
            return out;
        }

        final StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < page.size(); i++) {
            placeholders.append(i == 0 ? "?" : ",?");
        }

        for (Map.Entry<String, String> entry : tables.entrySet()) {
            final String pluginname = entry.getKey();
            final String table = entry.getValue();

            try {
                withConnection(connection -> {
                    // By path, so parents apply before children.
                    try (PreparedStatement ps = connection.prepareStatement(
                            "SELECT `uuid`,`path`,`value` FROM `" + table + "` WHERE `uuid` IN (" + placeholders
                                    + ") ORDER BY `uuid`,`path`")) {
                        ps.setQueryTimeout(timeout);
                        for (int i = 0; i < page.size(); i++) {
                            ps.setString(i + 1, page.get(i).uuid);
                        }
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                out.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>())
                                        .computeIfAbsent(pluginname, k -> new LinkedHashMap<>())
                                        .put(rs.getString(2), rs.getString(3));
                            }
                        }
                    }
                    return null;
                });
            } catch (SQLException err) {
                // A hand-dropped table shouldn't stop the import.
                plugin.getLogger().warning("Skipping MySQL table " + table + " for " + pluginname + ": " + err.getMessage());
            }
        }

        return out;
    }

    /** @return whether the file was changed. */
    private boolean applyToFile(PlayerRow row, Map<String, Map<String, String>> values, boolean overwritecore) {
        // The uuid becomes a file name, and it comes from the database, so it must not leave the Data folder.
        if (!Main.validKey(row.uuid)) {
            warnBadRow("player row with uuid '" + row.uuid + "'");
            return false;
        }
        final File file = new File(new File(plugin.getDataFolder(), "Data"), row.uuid + ".yml");
        synchronized (FileStore.lockFor(file)) {
            return applyLocked(row, values, overwritecore, file);
        }
    }

    private boolean applyLocked(PlayerRow row, Map<String, Map<String, String>> values, boolean overwritecore, File file) {
        final FileConfiguration data;
        try {
            data = FileStore.loadForUpdate(file, plugin.getLogger());
        } catch (Exception err) {
            plugin.getLogger().warning("Unable to read " + file.getName() + " during a MySQL sync, it was left alone: " + err.getMessage());
            return false;
        }

        // Whichever copy was saved last wins, plugin values included; on a tie the local file does, since plugin
        // writes don't move Last-On and may not have reached MySQL. An import always overwrites.
        final boolean newer = overwritecore || row.laston > data.getLong("Last-On");
        final long localtime = data.getLong("Time-Played");
        if (!newer && row.timeplayed <= localtime) {
            return false;
        }

        data.set("UUID", row.uuid);
        if (newer) {
            if (row.username != null) {
                data.set("Username", row.username);
            }
            if (row.ip != null && plugin.storeIPs()) {
                data.set("IP", row.ip);
            }
            data.set("Last-On", row.laston);
        }
        data.set("Time-Played", overwritecore ? row.timeplayed : Math.max(row.timeplayed, localtime));

        if (values != null && newer) {
            for (Map.Entry<String, Map<String, String>> byplugin : values.entrySet()) {
                for (Map.Entry<String, String> value : byplugin.getValue().entrySet()) {
                    try {
                        data.set("Plugins." + byplugin.getKey() + "." + value.getKey(),
                                ValueCodec.decode(value.getValue()));
                    } catch (Exception err) {
                        plugin.getLogger().warning("Unreadable MySQL value for " + row.uuid + " at "
                                + byplugin.getKey() + "." + value.getKey() + ": " + err.getMessage());
                    }
                }
            }
        }

        try {
            FileStore.save(data, file);
            plugin.indexName(row.username, row.uuid);
            return true;
        } catch (Exception err) {
            plugin.getLogger().warning("Unable to write " + file.getName() + " during a MySQL import: " + err.getMessage());
            return false;
        }
    }

    private File[] dataFiles() {
        final File folder = new File(plugin.getDataFolder(), File.separator + "Data");
        final File[] files = folder.isDirectory()
                ? folder.listFiles((dir, name) -> name.toLowerCase(Locale.ROOT).endsWith(".yml"))
                : null;
        return files == null ? new File[0] : files;
    }

    // Plumbing ----------------------------------------------------------------------------

    private boolean submit(Runnable task) {
        final ScheduledExecutorService service = worker;
        if (service == null) {
            plugin.getLogger().warning("MySQL isn't running; that request was ignored.");
            return false;
        }
        try {
            service.execute(task);
            return true;
        } catch (RejectedExecutionException shuttingdown) {
            plugin.debug("MySQL task rejected, the plugin is shutting down.");
            return false;
        }
    }

    private void finish(Runnable then) {
        if (then == null) {
            return;
        }
        try {
            then.run();
        } catch (Throwable err) {
            plugin.getLogger().warning("Error after a MySQL task finished: " + err);
        }
    }

    private interface SqlTask<T> {
        T run(Connection connection) throws SQLException;
    }

    private <T> T withConnection(SqlTask<T> task) throws SQLException {
        final ConnectionPool open = pool;
        if (open == null) {
            throw new SQLException("The MySQL connection is not open.");
        }

        final Connection connection = open.borrow();
        boolean healthy = false;
        try {
            final T result = task.run(connection);
            healthy = true;
            return result;
        } finally {
            if (healthy) {
                open.release(connection);
            } else {
                open.discard(connection);
            }
        }
    }

    private void fail(String what, Throwable err) {
        lasterror = err.getMessage();
        if (quiet()) {
            plugin.getLogger().warning(what + ": " + err.getMessage());
            if (plugin.isDebug()) {
                err.printStackTrace();
            }
        }
    }

    private boolean quiet() {
        final long now = System.currentTimeMillis();
        if (now < quietuntil) {
            return false;
        }
        quietuntil = now + LOG_MUTE_MS;
        return true;
    }

    private String resolveDriver() {
        for (String candidate : MYSQL_DRIVERS) {
            if (load(candidate)) {
                return candidate;
            }
        }
        return load(MARIADB_DRIVER) ? MARIADB_DRIVER : null;
    }

    private boolean load(String driver) {
        try {
            Class.forName(driver);
            return true;
        } catch (ClassNotFoundException | LinkageError missing) {
            return false;
        }
    }

    private String url(String driver) {
        // MariaDB's connector dropped the jdbc:mysql: scheme in 3.x.
        final String scheme = MARIADB_DRIVER.equals(driver) ? "jdbc:mariadb://" : "jdbc:mysql://";
        return scheme + settings.host + ":" + settings.port + "/" + settings.database;
    }

    private Properties properties() {
        final Properties props = new Properties();
        props.setProperty("user", settings.username);
        props.setProperty("password", settings.password);
        props.setProperty("useSSL", Boolean.toString(settings.usessl));
        props.setProperty("useUnicode", "true");
        props.setProperty("characterEncoding", "utf8");
        // Rewrites JDBC batches as multi-row statements.
        props.setProperty("rewriteBatchedStatements", "true");
        props.setProperty("connectTimeout", Long.toString(settings.connecttimeout * 1000L));
        props.setProperty("socketTimeout", Long.toString(Math.max(30, settings.connecttimeout * 3L) * 1000L));

        for (String pair : settings.extraproperties.split("&")) {
            final int split = pair.indexOf('=');
            if (split > 0) {
                props.setProperty(pair.substring(0, split).trim(), pair.substring(split + 1).trim());
            }
        }

        return props;
    }

    /** One row of the players table. */
    @SuppressWarnings("ClassCanBeRecord")
    private static final class PlayerRow {
        private final String uuid;
        private final String username;
        private final String ip;
        private final long laston;
        private final long timeplayed;

        private PlayerRow(String uuid, String username, String ip, long laston, long timeplayed) {
            this.uuid = uuid;
            this.username = username;
            this.ip = ip;
            this.laston = laston;
            this.timeplayed = timeplayed;
        }
    }
}
