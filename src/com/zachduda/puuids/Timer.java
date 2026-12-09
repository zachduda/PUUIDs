package com.zachduda.puuids;

import com.zachduda.puuids.api.OnNewFile;
import com.zachduda.puuids.api.TimerFailed;
import com.zachduda.puuids.api.TimerSaved;
import com.zachduda.puuids.storage.FileStore;
import com.zachduda.puuids.storage.MySQLStorage;
import com.zachduda.puuids.storage.ValueCodec;
import com.zachduda.puuids.storage.Values;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import space.arim.morepaperlib.scheduling.ScheduledTask;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

public class Timer {
    // Ticks between queue runs.
    static volatile long processrate = 10;
    // Player files per batch. A run writes batches until its time budget is used.
    static volatile int sizelimit = 25;

    private static final Main plugin = Main.getPlugin(Main.class);
    // Held while files are written, so shutdown can wait for a run in progress.
    private static final ReentrantLock writing = new ReentrantLock();
    private static final AtomicInteger taskid = new AtomicInteger(1);

    private static final ConcurrentLinkedQueue<PlayerUpdate> updateSystem = new ConcurrentLinkedQueue<>();

    // UUID, plugin, path, data, id
    private static final ConcurrentLinkedQueue<Quartet<String, String, String, Object, Integer>> rawdata = new ConcurrentLinkedQueue<>();
    // size() is O(n), so the depth is tracked separately.
    private static final AtomicInteger rawsize = new AtomicInteger();

    // Changes puuids makes to a file itself, such as the one-time play time sync.
    private static final ConcurrentLinkedQueue<FileFix> fixes = new ConcurrentLinkedQueue<>();

    private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);
    // Session anchors in System.nanoTime(), so a change to the system clock can't skew play time.
    private static final ConcurrentHashMap<UUID, Long> sessions = new ConcurrentHashMap<>();
    // When each online player is next checkpointed, in System.nanoTime().
    private static final ConcurrentHashMap<UUID, Long> checkpoints = new ConcurrentHashMap<>();
    private static volatile long checkpointnanos = TimeUnit.SECONDS.toNanos(300);

    // Batches that couldn't be saved, by UUID.
    private static final Map<String, Batch> retries = new ConcurrentHashMap<>();
    // Batches a run has taken but not finished, by UUID.
    private static final Map<String, Batch> inflight = new ConcurrentHashMap<>();
    // Held to take work from the queues, or change retries and inflight, so shutdown and a run never interleave.
    private static final Object queuelock = new Object();
    private static final long FIRST_BACKOFF_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long MAX_BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long WARN_EVERY_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final long SLOW_BATCH_NANOS = TimeUnit.MILLISECONDS.toNanos(650);
    private static final long SHUTDOWN_WAIT_SECONDS = 30;

    private static final AtomicLong lastslowwarning = new AtomicLong(System.nanoTime() - WARN_EVERY_NANOS);
    // Plugin and path of writes already reported as rejected, so a loop can't flood the console.
    private static final Set<String> rejected = ConcurrentHashMap.newKeySet();

    private static volatile boolean stopping = false;
    private static volatile ScheduledTask timer;
    private static volatile long scheduledrate = -1;

    static synchronized void startTimer() {
        stopping = false;
        final long rate = Math.max(1L, processrate) * 50L;

        if (timer != null) {
            if (rate == scheduledrate) {
                return;
            }
            timer.cancel();
        }

        scheduledrate = rate;
        timer = plugin.mpl.scheduling().asyncScheduler().runAtFixedRate(
                Timer::process, Duration.ofMillis(rate), Duration.ofMillis(rate));
    }

    /**
     * Groups the next batch of work per player file, so each file is loaded and saved once. Player
     * updates, plugin writes and puuids' own fixes all count toward {@code filelimit}. Hold queuelock.
     *
     * @param everything true at shutdown: no limit, and retries are due whatever their backoff.
     */
    private static Map<String, Batch> collect(int filelimit, long now, boolean everything) {
        final Map<String, Batch> work = collectRetries(now, everything);

        final boolean unlimited = everything || filelimit == Integer.MAX_VALUE;

        PlayerUpdate peeked;
        while ((peeked = updateSystem.peek()) != null && fits(work, peeked.uuid, filelimit, unlimited)) {
            final PlayerUpdate update = updateSystem.poll();
            if (update == null) {
                break;
            }
            target(work, update.uuid).addUpdate(update);
        }

        // Keeps one player's backlog from holding a batch open.
        final long oplimit = unlimited ? Long.MAX_VALUE : filelimit * 200L;
        long taken = 0;
        Quartet<String, String, String, Object, Integer> next;
        while (taken < oplimit && (next = rawdata.peek()) != null && fits(work, next.getUUID(), filelimit, unlimited)) {
            final Quartet<String, String, String, Object, Integer> data = rawdata.poll();
            if (data == null) {
                break;
            }
            rawsize.decrementAndGet();
            final Batch batch = target(work, data.getUUID());
            if (data.getData() instanceof Group group) {
                for (Quartet<String, String, String, Object, Integer> item : group.items()) {
                    batch.addSet(item);
                }
                taken += group.items().size();
            } else {
                batch.addSet(data);
                taken++;
            }
        }

        FileFix fix;
        while ((fix = fixes.peek()) != null && fits(work, fix.uuid, filelimit, unlimited)) {
            final FileFix polled = fixes.poll();
            if (polled == null) {
                break;
            }
            target(work, polled.uuid).fixes.add(polled.change);
        }

        return work;
    }

    // Retries go first so newer changes land on top.
    private static Map<String, Batch> collectRetries(long now, boolean everything) {
        final Map<String, Batch> work = new LinkedHashMap<>();
        for (Iterator<Map.Entry<String, Batch>> it = retries.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, Batch> failed = it.next();
            if (everything || failed.getValue().nextattempt - now <= 0) {
                work.put(failed.getKey(), failed.getValue());
                it.remove();
            }
        }
        return work;
    }

    private static boolean fits(Map<String, Batch> work, String uuid, int limit, boolean unlimited) {
        return unlimited || work.containsKey(uuid) || retries.containsKey(uuid) || work.size() < limit;
    }

    // Changes for a file whose earlier changes are waiting on a retry join them, so nothing is saved out of order.
    private static Batch target(Map<String, Batch> work, String uuid) {
        final Batch waiting = retries.get(uuid);
        return waiting != null ? waiting : work.computeIfAbsent(uuid, k -> new Batch());
    }

    private static boolean hasWork(long now) {
        if (!updateSystem.isEmpty() || !rawdata.isEmpty() || !fixes.isEmpty()) {
            return true;
        }
        for (Batch failed : retries.values()) {
            if (failed.nextattempt - now <= 0) {
                return true;
            }
        }
        return false;
    }

    private static void process() {
        if (stopping || plugin.isSavingPaused() || !hasWork(System.nanoTime())) {
            return;
        }

        if (!writing.tryLock()) {
            return; // A previous run is still going; it will pick these up.
        }

        final long start = System.nanoTime();
        try {
            plugin.setQRequests = rawsize.get();
            // Half of each interval: a backlog drains quickly without keeping a thread busy for good.
            final long budget = Math.max(TimeUnit.MILLISECONDS.toNanos(25),
                    TimeUnit.MILLISECONDS.toNanos(Math.max(1L, processrate) * 50L) / 2);

            do {
                final long batchstart = System.nanoTime();
                final Map<String, Batch> work;
                synchronized (queuelock) {
                    if (stopping) {
                        break;
                    }
                    work = collect(sizelimit, batchstart, false);
                    inflight.putAll(work);
                }
                if (work.isEmpty()) {
                    break;
                }
                int files = 0;
                for (Map.Entry<String, Batch> entry : work.entrySet()) {
                    if (stopping) {
                        // The rest stay in inflight, and shutdown saves them before anything newer.
                        break;
                    }
                    save(entry.getKey(), entry.getValue(), true);
                    files++;
                }
                warnIfSlow(files, System.nanoTime() - batchstart);
            } while (!stopping && !plugin.isSavingPaused()
                    && System.nanoTime() - start < budget && hasWork(System.nanoTime()));

            if (!rawdata.isEmpty()) {
                plugin.debug("Save run used its time budget... sending " + rawsize.get() + " other updates to the next run.");
            }
        } catch (Throwable err) {
            // Never let a bad file take the whole pipeline down with it.
            plugin.getLogger().warning("Unexpected error while saving player data: " + err);
            if (plugin.debug) {
                err.printStackTrace();
            }
        } finally {
            writing.unlock();
        }

        plugin.qTimesMS = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static void warnIfSlow(int files, long took) {
        if (took < SLOW_BATCH_NANOS) {
            return;
        }
        final long now = System.nanoTime();
        final long last = lastslowwarning.get();
        if (now - last >= WARN_EVERY_NANOS && lastslowwarning.compareAndSet(last, now)) {
            plugin.getLogger().warning("Saving " + files + " player files took " + TimeUnit.NANOSECONDS.toMillis(took)
                    + "ms. The disk may be slow; lowering Advanced.Max-Processes-Per-Queue spreads the work out.");
        }
    }

    private static void save(String uuid, Batch batch, boolean events) {
        final long timed = plugin.debugStart();
        boolean saved;
        try {
            saved = writeBatch(uuid, batch, events);
            plugin.debugTook("SET save of " + batch.changes() + " queued changes to " + uuid + ".yml", timed);
            if (saved && batch.failing) {
                plugin.getLogger().info("Saved puuids file " + uuid + ".yml after " + batch.attempts
                        + " failed attempts. Nothing was lost.");
            }
        } catch (Throwable err) {
            // One bad value must not take every other player's batch down with it.
            plugin.getLogger().severe("Unexpected error while saving puuids data for " + uuid + " (" + err + "). "
                    + batch.changes() + " queued changes were lost.");
            if (plugin.debug) {
                err.printStackTrace();
            }
            failAll(uuid, batch, err.toString(), events);
            saved = true;
        }

        fireRejected(uuid, batch, events);

        boolean lost = false;
        synchronized (queuelock) {
            inflight.remove(uuid, batch);
            if (!saved) {
                lost = !retryLater(uuid, batch, System.nanoTime());
            }
        }
        if (lost) {
            failAll(uuid, batch, batch.error, events);
        }
    }

    /**
     * Keeps a failed file's changes for later runs instead of losing them. Read and write errors
     * (a full disk, a locked file) are retried for as long as the server runs, with a growing gap
     * between attempts; anything else is given up on. Hold queuelock.
     *
     * @return false if the batch was given up on.
     */
    private static boolean retryLater(String uuid, Batch batch, long now) {
        if (batch.retrynow) {
            // The values that broke the save were dropped; try the rest straight away.
            batch.retrynow = false;
            batch.nextattempt = now;
            retries.put(uuid, batch);
            return true;
        }

        if (!batch.retryable) {
            plugin.getLogger().severe("Unable to save puuids file " + uuid + ".yml (" + batch.error + "). "
                    + batch.changes() + " queued changes were lost.");
            return false;
        }

        batch.attempts++;
        if (!batch.failing) {
            batch.failing = true;
            batch.failedsince = now;
            batch.lastwarned = now;
            plugin.getLogger().warning("Unable to save puuids file " + uuid + ".yml (" + batch.error + "). Its "
                    + batch.changes() + " queued changes are kept in memory and retried until it works.");
        } else if (now - batch.lastwarned >= WARN_EVERY_NANOS) {
            batch.lastwarned = now;
            plugin.getLogger().warning("Still unable to save puuids file " + uuid + ".yml after "
                    + TimeUnit.NANOSECONDS.toSeconds(now - batch.failedsince) + "s (" + batch.error + "). "
                    + batch.changes() + " changes are waiting.");
        }

        final long backoff = Math.min(MAX_BACKOFF_NANOS, FIRST_BACKOFF_NANOS << Math.min(batch.attempts - 1, 6));
        batch.nextattempt = now + backoff;
        retries.put(uuid, batch);
        return true;
    }

    // TimerFailed for every write in a batch that won't be saved.
    private static void failAll(String uuid, Batch batch, String reason, boolean events) {
        if (!events) {
            return;
        }
        for (Write write : batch.sets.values()) {
            fireFailed(uuid, write, reason);
        }
    }

    // TimerFailed for the writes dropped from a batch whose other changes went ahead.
    private static void fireRejected(String uuid, Batch batch, boolean events) {
        if (batch.rejected.isEmpty()) {
            return;
        }
        if (events) {
            for (Map.Entry<Write, String> dropped : batch.rejected.entrySet()) {
                fireFailed(uuid, dropped.getKey(), dropped.getValue());
            }
        }
        batch.rejected.clear();
    }

    private static void fireFailed(String uuid, Write write, String reason) {
        for (int id : write.ids) {
            try {
                Bukkit.getPluginManager().callEvent(new TimerFailed(write.data.getPlugin(), uuid, id, reason));
            } catch (RuntimeException err) {
                plugin.debug("Unable to send TimerFailed for task " + id + ": " + err);
            }
        }
    }

    /** @return false if the file couldn't be read or saved; the batch then says why and whether to retry. */
    private static boolean writeBatch(String uuid, Batch batch, boolean events) {
        final long startset = System.currentTimeMillis();
        final File f = plugin.playerFile(uuid);
        final boolean isnewfile;
        final FileConfiguration setcache;
        final boolean storeips = plugin.storeIPs();
        final PlayerUpdate update = batch.update;

        synchronized (FileStore.lockFor(f)) {
            try {
                // Not loadConfiguration: it returns an empty config for an unreadable file, and saving that would wipe it.
                setcache = FileStore.loadForUpdate(f, plugin.getLogger());
            } catch (IOException | RuntimeException err) {
                batch.fail("unreadable: " + err, true);
                return false;
            }
            isnewfile = !f.exists();

            if (isnewfile && update == null && batch.sets.isEmpty()) {
                // Only puuids' own fixes, for a file that has gone since. Nothing to do.
                return true;
            }

            if (!setcache.contains("UUID")) {
                setcache.set("UUID", uuid);
            }

            for (Consumer<FileConfiguration> fix : batch.fixes) {
                try {
                    fix.accept(setcache);
                } catch (RuntimeException err) {
                    plugin.getLogger().warning("Unable to update " + uuid + ".yml: " + err);
                }
            }

            if (update != null) {
                setcache.set("UUID", update.uuid);
                setcache.set("Username", update.name);
                if (!storeips) {
                    setcache.set("IP", null);
                } else if (update.ip != null) {
                    setcache.set("IP", update.ip);
                }
                setcache.set("Last-On", update.timestamp);

                if (update.playedSeconds > 0) {
                    final long current = setcache.getLong("Time-Played");
                    setcache.set("Time-Played", current + update.playedSeconds);
                }
            }

            for (Iterator<Write> it = batch.sets.values().iterator(); it.hasNext(); ) {
                final Write write = it.next();
                final String full = fullPath(write);
                final Object before = setcache.get(full);
                try {
                    apply(setcache, write, full);
                } catch (RuntimeException err) {
                    // Only this write is dropped; the player's other changes still go ahead.
                    setcache.set(full, before);
                    it.remove();
                    batch.rejected.put(write, err.toString());
                    plugin.getLogger().warning("Dropped " + write.data.getPlugin() + "'s write to '" + write.data.getPath()
                            + "' for " + uuid + ": " + err);
                }
            }

            try {
                FileStore.save(setcache, f);
            } catch (IOException err) {
                batch.fail(err.toString(), true);
                return false;
            } catch (RuntimeException err) {
                // A value that can't be written as YAML. Drop it and keep everything else.
                final int dropped = dropUnwritable(uuid, batch);
                batch.fail(err.toString(), dropped > 0);
                batch.retrynow = dropped > 0;
                return false;
            }

            if (plugin.debug) {
                if (update != null && update.playedSeconds > 0) {
                    plugin.debug("Credited " + setcache.getString("Username") + " with " + update.playedSeconds
                            + "s of play time (total " + setcache.getLong("Time-Played") + "s).");
                }
                for (Write write : batch.sets.values()) {
                    plugin.debug("(" + write.data.getId() + ") " + write.data.getPlugin() + " set " + write.data.getData()
                            + " for " + uuid + " under: " + write.data.getPath());
                }
            }
        }

        mirror(uuid, batch, setcache, isnewfile);

        if (update != null) {
            plugin.setTimes.incrementAndGet();
            plugin.indexName(update.name, uuid);
        }

        if (!batch.sets.isEmpty()) {
            plugin.setTimeMS = (plugin.setTimeMS + System.currentTimeMillis() - startset) / 2;
            plugin.setTimes.addAndGet(batch.sets.size());
        }

        if (!events) {
            return true;
        }

        if (isnewfile && update != null && update.player != null) {
            Bukkit.getPluginManager().callEvent(new OnNewFile(update.player));
        }

        for (Write write : batch.sets.values()) {
            for (int id : write.ids) {
                Bukkit.getServer().getPluginManager().callEvent(new TimerSaved(write.data.getPlugin(), uuid, id));
            }
        }
        return true;
    }

    private static String fullPath(Write write) {
        final String path = write.data.getPath();
        return path == null ? "Plugins." + write.data.getPlugin() : "Plugins." + write.data.getPlugin() + "." + path;
    }

    private static void apply(FileConfiguration setcache, Write write, String full) {
        final Object data = write.data.getData();
        if (write.data.getPath() == null || data == null) {
            setcache.set(full, null);
        } else if (data instanceof ListEdit edit) {
            final List<Object> list = new ArrayList<>(edit.ints() ? setcache.getIntegerList(full) : setcache.getStringList(full));
            if (edit.add()) {
                list.add(edit.element());
            } else {
                list.remove(edit.element());
            }
            setcache.set(full, list);
        } else if (data instanceof Map<?, ?> map) {
            // As a section, the way the file reads it back, so a later write inside it merges the same
            // way whether or not the file was saved in between.
            setcache.createSection(full, map);
        } else {
            setcache.set(full, data);
        }
    }

    // What a write puts in the file, for checking that it can be written as YAML.
    private static Object payload(Write write) {
        final Object data = write.data.getData();
        return data instanceof ListEdit edit ? edit.element() : data;
    }

    // Finds and removes the values that can't be saved, naming each one.
    private static int dropUnwritable(String uuid, Batch batch) {
        int dropped = 0;
        for (Iterator<Write> it = batch.sets.values().iterator(); it.hasNext(); ) {
            final Write write = it.next();
            try {
                ValueCodec.encode(payload(write));
            } catch (RuntimeException unwritable) {
                it.remove();
                dropped++;
                batch.rejected.put(write, "it can't be saved (" + unwritable + ")");
                plugin.getLogger().warning("Dropped " + write.data.getPlugin() + "'s value at '" + write.data.getPath()
                        + "' for " + uuid + ": it can't be saved (" + unwritable + ").");
            }
        }
        return dropped;
    }

    private static void mirror(String uuid, Batch batch, FileConfiguration setcache, boolean isnewfile) {
        final MySQLStorage storage = plugin.getStorage();
        if (storage == null || !storage.isConnected()) {
            return;
        }

        try {
            if (batch.update != null || isnewfile || !batch.fixes.isEmpty()) {
                storage.mirrorPlayer(uuid, setcache.getString("Username"), setcache.getString("IP"),
                        setcache.getLong("Last-On"), setcache.getLong("Time-Played"));
            }

            for (Write write : batch.sets.values()) {
                final String plname = write.data.getPlugin();
                final String path = write.data.getPath();

                if (path == null) {
                    storage.mirrorClear(plname, uuid);
                } else {
                    storage.mirrorSet(plname, uuid, path, at -> setcache.get("Plugins." + plname + "." + at));
                }
            }
        } catch (Exception err) {
            // Mirroring is never allowed to break the file pipeline.
            plugin.getLogger().warning("Unable to queue a MySQL update for " + uuid + ": " + err);
            if (plugin.debug) {
                err.printStackTrace();
            }
        }
    }

    // Sessions and checkpoints -------------------------------------------------------------

    static void setCheckpointSeconds(int seconds) {
        checkpointnanos = TimeUnit.SECONDS.toNanos(Math.max(1, seconds));
    }

    /**
     * Starts counting play time for a player who just joined.
     *
     * @param spread true for players already online when puuids starts, so their first checkpoints are
     *               spread over the interval instead of all falling due together.
     */
    static void startSession(UUID uuid, boolean spread) {
        final long now = System.nanoTime();
        final long interval = checkpointnanos;
        sessions.put(uuid, now);
        checkpoints.put(uuid, now + (spread ? 1L + ThreadLocalRandom.current().nextLong(interval) : interval));
    }

    /** Whether this online player's checkpoint is due. Each is due one interval after their last save. */
    static boolean checkpointDue(UUID uuid, long now) {
        final Long due = checkpoints.get(uuid);
        return due != null && now - due >= 0;
    }

    static long liveSessionSeconds(UUID uuid) {
        final Long anchor = sessions.get(uuid);
        if (anchor == null) {
            return 0;
        }
        return Math.max(0L, (System.nanoTime() - anchor) / NANOS_PER_SECOND);
    }

    static void queuePlayerUpdate(Player p, boolean quit) {
        if (p == null) {
            return;
        }

        final UUID id = p.getUniqueId();
        final long now = System.nanoTime();
        final long[] credited = {0L};
        final boolean[] live = {false};

        sessions.compute(id, (key, anchor) -> {
            if (anchor == null) {
                // Only a join starts a session, so a late checkpoint can't bring one back for a player who left.
                return null;
            }
            live[0] = true;
            final long secs = Math.max(0L, (now - anchor) / NANOS_PER_SECOND);
            credited[0] = secs;
            // Whole seconds only, so the remainder carries over.
            return quit ? null : anchor + (secs * NANOS_PER_SECOND);
        });

        if (quit) {
            checkpoints.remove(id);
        } else {
            if (!live[0]) {
                // They have left (a checkpoint or join task that ran just after the quit); the quit saved everything.
                return;
            }
            checkpoints.computeIfPresent(id, (key, due) -> now + checkpointnanos);
        }

        final String ip = plugin.storeIPs() ? readIP(p) : null;
        updateSystem.add(new PlayerUpdate(p, id.toString(), p.getName(), ip, System.currentTimeMillis(), credited[0], quit));
    }

    private static String readIP(Player p) {
        try {
            final InetSocketAddress address = p.getAddress();
            if (address == null || address.getAddress() == null) {
                return null;
            }
            return address.getAddress().getHostAddress();
        } catch (Exception err) {
            return null;
        }
    }

    // Queueing --------------------------------------------------------------------------

    static int getQSize() {
        return rawsize.get();
    }

    static int queueSet(String pl, String uuid, String location, Object value) {
        final String plname = pl.toUpperCase(Locale.ROOT);
        final Object stored = prepare(plname, uuid, location, value);
        if (stored == REFUSED) {
            return 0;
        }
        final int thisid = taskid.getAndIncrement();
        enqueue(new Quartet<>(uuid, plname, location, stored, thisid));
        return thisid;
    }

    /** Removes everything this plugin saved for the player. */
    static int queueClear(String pl, String uuid) {
        if (!Main.validKey(uuid)) {
            return 0;
        }
        final int thisid = taskid.getAndIncrement();
        enqueue(new Quartet<>(uuid, pl.toUpperCase(Locale.ROOT), null, null, thisid));
        return thisid;
    }

    /**
     * Several writes that are always saved together, in this order, or not at all. Each gets its own task id.
     *
     * @return the id of the last write, or 0 if any of them was refused, in which case none is queued.
     */
    static int queueGroup(String pl, String uuid, Map<String, Object> writes) {
        final String plname = pl.toUpperCase(Locale.ROOT);
        final List<Quartet<String, String, String, Object, Integer>> items = new ArrayList<>(writes.size());
        for (Map.Entry<String, Object> write : writes.entrySet()) {
            final Object stored = prepare(plname, uuid, write.getKey(), write.getValue());
            if (stored == REFUSED) {
                return 0;
            }
            items.add(new Quartet<>(uuid, plname, write.getKey(), stored, 0));
        }
        if (items.isEmpty()) {
            return 0;
        }
        int last = 0;
        final List<Quartet<String, String, String, Object, Integer>> numbered = new ArrayList<>(items.size());
        for (Quartet<String, String, String, Object, Integer> item : items) {
            last = taskid.getAndIncrement();
            numbered.add(new Quartet<>(uuid, plname, item.getPath(), item.getData(), last));
        }
        enqueue(new Quartet<>(uuid, plname, null, new Group(numbered), last));
        return last;
    }

    /** Adds to or removes from the list at a path, applied to the list as it is when the file is saved. */
    static int queueListEdit(String pl, String uuid, String location, Object element, boolean add, boolean ints) {
        final String plname = pl.toUpperCase(Locale.ROOT);
        final Object stored = prepare(plname, uuid, location, element);
        if (stored == REFUSED) {
            return 0;
        }
        final int thisid = taskid.getAndIncrement();
        enqueue(new Quartet<>(uuid, plname, location, new ListEdit(add, stored, ints), thisid));
        return thisid;
    }

    private static final Object REFUSED = new Object();

    // A copy that is safe to save, or REFUSED (with a console warning).
    private static Object prepare(String plname, String uuid, String location, Object value) {
        // The UUID becomes a file name, so reject anything that could escape the Data folder.
        if (!Main.validKey(uuid) || location == null) {
            return REFUSED;
        }
        try {
            if (!Values.validPath(location)) {
                throw new IllegalArgumentException("the path is empty, or has an empty part between dots");
            }
            // Copied so later changes by the caller can't race the writer, and checked so the file stays readable.
            return Values.normalize(value);
        } catch (IllegalArgumentException unsafe) {
            final String what = plname + "." + location;
            if (rejected.size() < 500 && rejected.add(what)) {
                plugin.getLogger().warning("Refused " + plname + "'s write to '" + location + "' for " + uuid + ": "
                        + unsafe.getMessage() + ". Nothing was saved. (Shown once per path.)");
            } else {
                plugin.debug("Refused another write from " + plname + " to '" + location + "': " + unsafe.getMessage());
            }
            return REFUSED;
        }
    }

    private static void enqueue(Quartet<String, String, String, Object, Integer> data) {
        rawdata.add(data);
        rawsize.incrementAndGet();
    }

    /**
     * Queues a change puuids makes to a player file itself. It is applied to the file as it is when
     * written, and skipped if the file no longer exists.
     */
    static void queueFix(String uuid, Consumer<FileConfiguration> change) {
        if (Main.validKey(uuid) && change != null) {
            fixes.add(new FileFix(uuid, change));
        }
    }

    static void stopTimer() {
        stopping = true;
        final ScheduledTask running = timer;
        if (running != null) {
            running.cancel();
            timer = null;
            scheduledrate = -1;
        }

        // An in-flight run stops after the file it is on; waiting for it keeps changes in order.
        boolean locked = waitForWriter();

        // Newer changes for files the stuck run still holds, saved only after its own.
        final Map<String, Batch> deferred = new LinkedHashMap<>();
        if (!locked) {
            plugin.getLogger().warning("A save run was still going after " + SHUTDOWN_WAIT_SECONDS
                    + "s; saving the other players' changes while it finishes.");
            final Map<String, Batch> work;
            synchronized (queuelock) {
                work = collect(Integer.MAX_VALUE, System.nanoTime(), true);
                for (Iterator<Map.Entry<String, Batch>> it = work.entrySet().iterator(); it.hasNext(); ) {
                    final Map.Entry<String, Batch> entry = it.next();
                    if (inflight.containsKey(entry.getKey())) {
                        deferred.put(entry.getKey(), entry.getValue());
                        it.remove();
                    }
                }
            }
            saveLeftovers(work);

            locked = waitForWriter();
            if (!locked) {
                final int stranded;
                synchronized (queuelock) {
                    stranded = inflight.size() + deferred.size();
                }
                plugin.getLogger().severe("The save run is still stuck; the changes for " + stranded
                        + " player files it holds were not saved.");
                sessions.clear();
                checkpoints.clear();
                return;
            }
        }

        try {
            final Map<String, Batch> unfinished;
            final Map<String, Batch> retried;
            synchronized (queuelock) {
                unfinished = new LinkedHashMap<>(inflight);
                inflight.clear();
                retried = collectRetries(System.nanoTime(), true);
            }

            final int leftover = rawsize.get() + updateSystem.size() + fixes.size()
                    + unfinished.size() + retried.size() + deferred.size();
            if (leftover > 0) {
                plugin.getLogger().info("Saving " + leftover + " leftover tasks...");
            }

            // Oldest first: what the last run didn't reach, its failures, then everything queued since.
            saveLeftovers(unfinished);
            saveLeftovers(retried);
            saveLeftovers(deferred);
            final Map<String, Batch> rest;
            synchronized (queuelock) {
                rest = collect(Integer.MAX_VALUE, System.nanoTime(), true);
            }
            saveLeftovers(rest);
        } finally {
            writing.unlock();
        }

        sessions.clear();
        checkpoints.clear();
    }

    private static boolean waitForWriter() {
        try {
            return writing.tryLock(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void saveLeftovers(Map<String, Batch> work) {
        for (Map.Entry<String, Batch> entry : work.entrySet()) {
            final Batch batch = entry.getValue();
            try {
                // No events during shutdown.
                boolean saved = writeBatch(entry.getKey(), batch, false);
                if (!saved && batch.retrynow) {
                    // The values that broke it were dropped; one more try for the rest.
                    batch.retrynow = false;
                    saved = writeBatch(entry.getKey(), batch, false);
                }
                if (!saved) {
                    plugin.getLogger().severe("Unable to save leftover puuids data for " + entry.getKey() + " ("
                            + batch.error + "). " + batch.changes() + " changes were lost.");
                }
            } catch (Throwable err) {
                plugin.getLogger().warning("Unable to save leftover puuids data for " + entry.getKey() + ": " + err);
            }
            batch.rejected.clear();
        }
    }

    // Data ------------------------------------------------------------------------------

    static final class Batch {
        // All of this file's player updates, merged into one.
        private PlayerUpdate update;
        // Plugin writes in the order they were made, by task id.
        final LinkedHashMap<Integer, Write> sets = new LinkedHashMap<>();
        // Writes dropped from the last attempt, with why, for TimerFailed.
        private final Map<Write, String> rejected = new LinkedHashMap<>();
        // Plugin and path -> the ids in sets still writing there.
        private final Map<String, List<Integer>> bykey = new HashMap<>();
        private final List<Consumer<FileConfiguration>> fixes = new ArrayList<>(0);

        private boolean failing;
        private int attempts;
        private long failedsince;
        private long lastwarned;
        private long nextattempt;
        private String error;
        private boolean retryable;
        private boolean retrynow;

        private void addUpdate(PlayerUpdate next) {
            update = update == null ? next : update.then(next);
        }

        /*
          Keeps a batch from growing with every write to the same path, without changing the file it saves.

          A value at a path replaces everything written at or below that path before it, and creates any
          missing parent sections itself, so earlier writes to the same path can go. A removal is kept
          after them instead: Bukkit only creates parent sections when setting a value, so dropping an
          earlier value could change which (empty) sections the file ends up with. A list edit builds on
          what came before it, so it is kept after them too.
         */
        void addSet(Quartet<String, String, String, Object, Integer> data) {
            // A clear of the whole plugin has no path, and a key no real path can have.
            final String key = data.getPath() == null ? data.getPlugin() + '\1' : data.getPlugin() + '\0' + data.getPath();

            if (data.getData() instanceof ListEdit) {
                sets.put(data.getId(), new Write(key, data, List.of()));
                bykey.computeIfAbsent(key, k -> new ArrayList<>(1)).add(data.getId());
                return;
            }

            if (data.getData() != null) {
                final List<Integer> earlier = bykey.remove(key);
                final List<Write> replaced = new ArrayList<>(earlier == null ? 0 : earlier.size());
                if (earlier != null) {
                    for (int id : earlier) {
                        final Write gone = sets.remove(id);
                        if (gone != null) {
                            replaced.add(gone);
                        }
                    }
                }
                sets.put(data.getId(), new Write(key, data, replaced));
                final List<Integer> now = new ArrayList<>(1);
                now.add(data.getId());
                bykey.put(key, now);
                return;
            }

            final Map.Entry<Integer, Write> last = sets.lastEntry();
            if (last != null && last.getValue().key.equals(key) && last.getValue().data.getData() == null) {
                // The same removal again, with nothing in between: one is enough.
                sets.put(last.getKey(), new Write(key, data, List.of(last.getValue())));
                return;
            }
            sets.put(data.getId(), new Write(key, data, List.of()));
            bykey.computeIfAbsent(key, k -> new ArrayList<>(1)).add(data.getId());
        }

        private void fail(String why, boolean canretry) {
            error = why;
            retryable = canretry;
        }

        int changes() {
            return (update == null ? 0 : 1) + sets.size() + fixes.size();
        }
    }

    /** A plugin write, with the ids of earlier writes it made unnecessary. */
    static final class Write {
        private final String key;
        final Quartet<String, String, String, Object, Integer> data;
        // TimerSaved fires for every one of these once the value is on disk.
        final int[] ids;

        private Write(String key, Quartet<String, String, String, Object, Integer> data, List<Write> replaced) {
            this.key = key;
            this.data = data;
            int count = 1;
            for (Write earlier : replaced) {
                count += earlier.ids.length;
            }
            this.ids = new int[count];
            int at = 0;
            for (Write earlier : replaced) {
                System.arraycopy(earlier.ids, 0, this.ids, at, earlier.ids.length);
                at += earlier.ids.length;
            }
            this.ids[at] = data.getId();
        }
    }

    private record FileFix(String uuid, Consumer<FileConfiguration> change) {
    }

    /** Writes queued as one, so they always land in the same save. */
    record Group(List<Quartet<String, String, String, Object, Integer>> items) {
    }

    /** Adds {@code element} to, or removes its first match from, the String or int list at a path. */
    record ListEdit(boolean add, Object element, boolean ints) {
    }

    private static final class PlayerUpdate {
        private final Player player;
        private final String uuid;
        private final String name;
        private final String ip;
        private final long timestamp;
        private final long playedSeconds;
        private final boolean quit;

        private PlayerUpdate(Player player, String uuid, String name, String ip,
                             long timestamp, long playedSeconds, boolean quit) {
            this.player = player;
            this.uuid = uuid;
            this.name = name;
            this.ip = ip;
            this.timestamp = timestamp;
            this.playedSeconds = playedSeconds;
            this.quit = quit;
        }

        /** This update followed by {@code next}: the latest details, with the play time of both. */
        private PlayerUpdate then(PlayerUpdate next) {
            return new PlayerUpdate(player != null ? player : next.player, uuid, next.name,
                    next.ip != null ? next.ip : ip, next.timestamp, playedSeconds + next.playedSeconds, next.quit);
        }
    }
}
