package com.zachduda.puuids.api;

import com.google.common.io.Files;
import com.zachduda.puuids.Main;
import com.zachduda.puuids.storage.FileStore;
import org.bukkit.Location;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * The PUUIDs API. Every method is static.
 * <p>
 * Call {@link #connect(Plugin, APIVersion)} once from your plugin's {@code onEnable()}, then use the
 * {@code set} methods to save values and the {@code get} methods to read them. Players are identified
 * by their UUID as a String ({@code player.getUniqueId().toString()}), and each plugin's values live in
 * their own section of the player's file, under the plugin's name in upper case.
 * <p>
 * Writes are queued and saved off the main thread shortly afterwards, while reads come from the
 * player's file as last saved, usually from memory. A read straight after a write can still return the
 * old value until the save queue reaches it.
 *
 * @see <a href="https://github.com/zachduda/PUUIDs/wiki">PUUIDs documentation</a>
 */
@SuppressWarnings("unused")
public class PUUIDS {
    private static final Main plugin = Main.getPlugin(Main.class);

    /**
     * Registers your plugin with puuids. Required before saving any data, and before {@link #get},
     * {@link #contains}, {@link #getLocation(Plugin, String, String)} and the {@code getAll} methods.
     * <p>
     * Call this once, from {@code onEnable()}. Connections are only accepted while the server is starting
     * up, unless the server owner turns on {@code Advanced.Allow-Post-Startup-Connections}.
     *
     * @param pl   Your plugin, most of the time, you can just put "this"
     * @param vers The API version your plugin was written for. Use {@link APIVersion#V5}.
     * @return true if your plugin is now connected; false if startup has finished, the version is
     *         outdated, or this plugin had already connected.
     */
    public static boolean connect(Plugin pl, APIVersion vers) {
        return plugin.connect(pl, vers);
    }

    /**
     * Returns a players UUID from their Name as a String. The name is matched ignoring case, and only
     * players with a puuids file on this server can be found: nothing is looked up from Mojang.
     * <p>
     * Names puuids has already seen are answered from memory. Any other name makes puuids read every
     * player file first, so avoid looking up unknown names on the main thread of a large server.
     *
     * @param name      The player's username you want the UUID of.
     * @return The UUID of a player as a String, or "0" if no player with that name has a file.
     */
    public static String getUUID(String name) {
        wasGet();
        return plugin.nametoUUID(name);
    }

    /**
     * Returns a players Name from their UUID as a String, as it was when they were last seen.
     *
     * @param uuid The UUID of the player you want the name of.
     * @return The username of a player as a string, or "0" if they have no file.
     */
    public static String getName(String uuid) {
        wasGet();
        return plugin.UUIDtoname(uuid);
    }

    /**
     * Checks whether a player has a puuids data file. Anyone who has joined the server has one, unless
     * it has since been removed by the inactivity clean-up.
     *
     * @param uuid The UUID of the player.
     * @return true if the player has a data file.
     */
    public static boolean hasFile(String uuid) {
        wasGet();
        return plugin.hasPlayedUUID(uuid);
    }

    /**
     * When puuids last saved this player's details. That happens as they join, as they quit, and at a
     * regular checkpoint while they are online, so for an offline player it is roughly when they left.
     *
     * @param uuid The UUID of the player.
     * @return A timestamp in milliseconds since the epoch, or 0 if unknown.
     */
    public static long getLastOn(String uuid) {
        wasGet();
        return plugin.getLastOn(uuid);
    }

    /**
     * @param uuid The UUID of the player.
     * @return The IP address the player last joined from, or "0" if unknown.
     */
    public static String getIP(String uuid) {
        wasGet();
        return plugin.getPlayerIP(uuid);
    }

    /**
     * Total time played on this server, including the current session of an online player.
     *
     * @param uuid The UUID of the player.
     * @return Play time in seconds, or 0 if unknown.
     */
    public static long getPlayTime(String uuid) {
        wasGet();
        return plugin.getPlayTime(uuid);
    }

    /**
     * Play time as a readable string, such as "3 hours, 12 minutes".
     * Stored in seconds.
     *
     * @param uuid The UUID of the player.
     * @return The formatted play time. See {@link #secsToFormatTime(long)}.
     */
    public static String getFormatedPlayTime(String uuid) {
        return secsToFormatTime(getPlayTime(uuid));
    }

    /**
     * Formats a number of seconds, keeping the two largest useful units.
     * For example, 3725 becomes "1 hour, 2 minutes" and 90000 becomes "1 day, 1 hour".
     *
     * @param secs A duration in seconds.
     * @return The formatted duration, or "Nothing Yet!" for zero or less.
     */
    public static String secsToFormatTime(long secs) {
        if (secs <= 0) {
            return "Nothing Yet!";
        }

        if (secs < 60) {
            return plural(secs, "second");
        }

        if (secs < 3600) {
            return join(plural(secs / 60, "minute"), plural(secs % 60, "second"));
        }

        if (secs < 86400) {
            return join(plural(secs / 3600, "hour"), plural((secs % 3600) / 60, "minute"));
        }

        return join(plural(secs / 86400, "day"), plural((secs % 86400) / 3600, "hour"));
    }

    private static String plural(long amount, String unit) {
        if (amount == 0) {
            return null;
        }
        return amount + " " + unit + (amount == 1 ? "" : "s");
    }

    private static String join(String largest, String remainder) {
        if (remainder == null) {
            return largest;
        }
        return largest + ", " + remainder;
    }

    /**
     * Reads a String your plugin saved for this player. Like every getter, it doesn't see values still
     * waiting in the save queue.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path the value was saved under.
     * @return The value, or null if nothing is saved there.
     */
    public static String getString(Plugin pl, String uuid, String location) {
        if (pl == null || location == null) {
            return null;
        }
        String plname = pl.getName();

        FileConfiguration setcache = plugin.readFile(uuid);

        wasGet();
        return setcache.getString("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location);
    }

    /**
     * Reads a boolean your plugin saved for this player.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path the value was saved under.
     * @return The value, or false if nothing is saved there.
     */
    public static boolean getBoolean(Plugin pl, String uuid, String location) {
        if (pl == null || location == null) {
            return false;
        }
        String plname = pl.getName();

        FileConfiguration setcache = plugin.readFile(uuid);

        wasGet();
        return setcache.getBoolean("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location);
    }

    /**
     * Finds every player whose boolean at {@code location} is true. This reads every player file, so call
     * it off the main thread. Requires {@link #connect}.
     *
     * @param pl        Your plugin (usually "this").
     * @param location  The path of the boolean.
     * @param quickmode true to take UUIDs from the file names instead of reading them from each file.
     * @return The usernames (not UUIDs) of the matching players. Empty if your plugin isn't connected.
     */
    public static ArrayList<String> getAllWithBoolean(Plugin pl, String location, boolean quickmode) {
        if (pl == null || location == null) {
            return new ArrayList<>();
        }
        String plname = pl.getName();
        File cache = new File(plugin.getDataFolder(), File.separator + "Data");

        ArrayList<String> allplayers = new ArrayList<>();

        for (String playeruuid : getAllPlayerUUIDs(pl, quickmode)) {
            File f = new File(cache, File.separator + playeruuid + ".yml");
            // Uncached files are parsed without being cached, so a scan doesn't evict files in use.
            FileConfiguration setcache = FileStore.peek(f);

            final String name = setcache.getString("Username");
            // A file with no name yet only holds plugin data, for someone who hasn't joined since.
            if (name != null && setcache.getBoolean("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location)) {
                allplayers.add(name);
            }
        }

        wasGet();
        return allplayers;
    }

    /**
     * Finds every player whose boolean at {@code location} is false or missing. This reads every player
     * file, so call it off the main thread. Requires {@link #connect}.
     *
     * @param pl        Your plugin (usually "this").
     * @param location  The path of the boolean.
     * @param quickmode true to take UUIDs from the file names instead of reading them from each file.
     * @return The usernames (not UUIDs) of the matching players. Empty if your plugin isn't connected.
     */
    public static ArrayList<String> getAllWithoutBoolean(Plugin pl, String location, boolean quickmode) {
        if (pl == null || location == null) {
            return new ArrayList<>();
        }
        String plname = pl.getName();
        File cache = new File(plugin.getDataFolder(), File.separator + "Data");

        ArrayList<String> allplayers = new ArrayList<>();

        for (String playeruuid : getAllPlayerUUIDs(pl, quickmode)) {
            File f = new File(cache, File.separator + playeruuid + ".yml");
            // Uncached files are parsed without being cached, so a scan doesn't evict files in use.
            FileConfiguration setcache = FileStore.peek(f);

            final String name = setcache.getString("Username");
            // A file with no name yet only holds plugin data, for someone who hasn't joined since.
            if (name != null && !setcache.getBoolean("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location)) {
                allplayers.add(name);
            }
        }

        wasGet();
        return allplayers;
    }

    /**
     * Reads an int your plugin saved for this player.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path the value was saved under.
     * @return The value, or 0 if nothing is saved there.
     */
    public static int getInt(Plugin pl, String uuid, String location) {
        if (pl == null || location == null) {
            return 0;
        }
        String plname = pl.getName();

        FileConfiguration setcache = plugin.readFile(uuid);

        wasGet();
        return setcache.getInt("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location);
    }

    /**
     * Reads a double your plugin saved for this player.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path the value was saved under.
     * @return The value, or 0.0 if nothing is saved there.
     */
    public static double getDouble(Plugin pl, String uuid, String location) {
        if (pl == null || location == null) {
            return 0;
        }
        String plname = pl.getName();

        FileConfiguration setcache = plugin.readFile(uuid);

        wasGet();
        return setcache.getDouble("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location);
    }

    /**
     * Reads a long your plugin saved for this player.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path the value was saved under.
     * @return The value, or 0 if nothing is saved there.
     */
    public static long getLong(Plugin pl, String uuid, String location) {
        if (pl == null || location == null) {
            return 0;
        }
        String plname = pl.getName();

        FileConfiguration setcache = plugin.readFile(uuid);

        wasGet();
        return setcache.getLong("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location);
    }

    /**
     * Reads a list your plugin saved for this player, exactly as stored and without casting its elements.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path the list was saved under.
     * @return A copy of the list, including any lists or maps inside it, or null if no list is saved there.
     */
    public static List<?> getNCList(Plugin pl, String uuid, String location) {
        if (pl == null || location == null) {
            return null;
        }
        String plname = pl.getName();

        wasGet();
        // Copied all the way down, because the file may be cached and shared.
        final Object value = plugin.readDetached(uuid, "Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location);
        return value instanceof List<?> list ? list : null;
    }

    /**
     * Reads a list of ints your plugin saved for this player.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path the list was saved under.
     * @return A new, modifiable list. Empty if nothing is saved there.
     */
    public static List<Integer> getIntList(Plugin pl, String uuid, String location) {
        if (pl == null || location == null) {
            return new ArrayList<>();
        }
        String plname = pl.getName();

        FileConfiguration setcache = plugin.readFile(uuid);

        wasGet();
        return setcache.getIntegerList("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location);
    }

    /**
     * Reads an ItemStack your plugin saved for this player.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path the item was saved under.
     * @return The item, or null if nothing is saved there.
     */
    public static ItemStack getItemStack(Plugin pl, String uuid, String location) {
        if (pl == null || location == null) {
            return null;
        }
        String plname = pl.getName();

        FileConfiguration setcache = plugin.readFile(uuid);

        wasGet();
        final ItemStack item = setcache.getItemStack("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location);
        return item == null ? null : item.clone();
    }

    /**
     * Reads a list of Strings your plugin saved for this player.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path the list was saved under.
     * @return A new, modifiable list. Empty if nothing is saved there.
     */
    public static List<String> getStringList(Plugin pl, String uuid, String location) {
        if (pl == null || location == null) {
            return new ArrayList<>();
        }
        String plname = pl.getName();

        FileConfiguration setcache = plugin.readFile(uuid);

        wasGet();
        return setcache.getStringList("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location);
    }

    /**
     * Lists the username of every player with a puuids file. Names come from memory, so this only costs a
     * listing of the Data folder. Requires {@link #connect}.
     *
     * @param pl Your plugin (usually "this").
     * @return The usernames. Empty if your plugin isn't connected.
     */
    public static ArrayList<String> getAllPlayerNames(Plugin pl) {
        ArrayList<String> allplayers = new ArrayList<>();

        if (!plugin.isRegistered(pl)) {
            return allplayers;
        }

        File cache = new File(plugin.getDataFolder(), File.separator + "Data");

        for (File cachefile : listData(cache)) {
            String path = cachefile.getPath();

            if (Files.getFileExtension(path).equalsIgnoreCase("yml")) {
                final String name = plugin.knownFile(new File(path)).name();
                // A file with no name yet only holds plugin data, for someone who hasn't joined since.
                if (name != null) {
                    allplayers.add(name);
                }
            }
        }
        wasGet();
        return allplayers;
    }

    /**
     * Lists the UUID of every player with a puuids file. Requires {@link #connect}.
     *
     * @param pl        Your plugin (usually "this").
     * @param quickmode true to take UUIDs from the file names instead of the files' contents.
     * @return The UUIDs as Strings. Empty if your plugin isn't connected.
     */
    public static ArrayList<String> getAllPlayerUUIDs(Plugin pl, boolean quickmode) {
        ArrayList<String> allplayers = new ArrayList<>();

        if (!plugin.isRegistered(pl)) {
            return allplayers;
        }

        File cache = new File(plugin.getDataFolder(), File.separator + "Data");

        for (File cachefile : listData(cache)) {
            String path = cachefile.getPath();

            if (Files.getFileExtension(path).equalsIgnoreCase("yml")) {
                File f = new File(path);
                final String uuid = quickmode ? null : plugin.knownFile(f).uuid();
                // The file is named after the UUID, so that is the answer when it doesn't say.
                allplayers.add(uuid != null ? uuid : f.getName().substring(0, f.getName().length() - 4));
            }
        }
        wasGet();
        return allplayers;
    }

    /** listFiles() returns null if the folder doesn't exist yet. */
    private static File[] listData(File cache) {
        final File[] files = cache.isDirectory() ? cache.listFiles() : null;
        return files == null ? new File[0] : files;
    }

    /**
     * Saves a location as X, Y, Z, Pitch, World and Yaw under {@code location}.
     *
     * @param pl       Your plugin (usually "this"). Must be authenticated via PUUIDS.connect(this);
     * @param uuid     The UUID of the player as a String.
     * @param location Where under the player file to save as? (Similar to Configuration save paths)
     * @param input    The location to save. It must have a world.
     * @return The task id of the last of those writes, or 0 if the call was rejected, in which case
     *         nothing was saved.
     */
    public static int setLocation(Plugin pl, String uuid, String location, Location input) {
        if (pl == null || uuid == null || location == null || input == null) {
            return 0;
        }

        final boolean withworld = APIVersion.savesWorld(plugin.getAPIVersion(pl));
        // Checked up front, so a location without a world is rejected whole instead of half saved.
        if (withworld && input.getWorld() == null) {
            plugin.debug(pl.getName() + " tried to save a location without a world at '" + location + "'. Nothing was saved.");
            return 0;
        }

        // Queued as one, so the file never holds half a location.
        final Map<String, Object> parts = new LinkedHashMap<>();
        parts.put(location + ".X", input.getX());
        parts.put(location + ".Y", input.getY());
        parts.put(location + ".Z", input.getZ());
        parts.put(location + ".Pitch", input.getPitch());
        if (withworld) {
            parts.put(location + ".World", input.getWorld().getName());
        }
        parts.put(location + ".Yaw", input.getYaw());
        return plugin.setAll(pl, uuid, parts);
    }

    /**
     * Reads a location, ignoring the saved world and using {@code world} instead.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path the location was saved under.
     * @param world    The name of the world to place the location in.
     * @return The location, or null if your plugin isn't connected.
     * @deprecated Since API V4, locations are saved with their world. Use
     *             {@link #getLocation(Plugin, String, String)}.
     */
    @Deprecated
    public static Location getLocation(Plugin pl, String uuid, String location, String world) {
        if (pl == null || uuid == null || location == null) {
            return null;
        }

        String plname = pl.getName();

        if (!plugin.isRegistered(pl)) {
            plugin.debug("Not allowing " + plname + " to access data. They didn't connect properly.");
            return null;
        }

        if(APIVersion.savesWorld(plugin.getAPIVersion(pl))) {
            plugin.getLogger().severe(plname + " should use getLocation() without world string!");
        }

        FileConfiguration setcache = plugin.readFile(uuid);

        double prevx = setcache.getDouble("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location + ".X");
        double prevy = setcache.getDouble("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location + ".Y") + 0.3D;
        double prevz = setcache.getDouble("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location + ".Z");
        float prevpitch = (float) setcache.getDouble("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location + ".Pitch");
        float prevyaw = (float) setcache.getDouble("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location + ".Yaw");
        Location finalloc = new Location(plugin.getServer().getWorld(world), prevx, prevy, prevz, prevyaw, prevpitch);
        wasGet();
        return finalloc;
    }

    /**
     * Reads a location saved with {@link #setLocation}. Y is raised by 0.3 so a player teleported there
     * doesn't clip into the floor. Requires {@link #connect}.
     * <p>
     * Check {@link #contains} first: if no location is saved at that path, this throws a
     * NullPointerException instead of returning null.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path the location was saved under.
     * @return The location, whose world is null if that world isn't loaded. Null if your plugin isn't
     *         connected.
     */
    public static Location getLocation(Plugin pl, String uuid, String location) {
        if (pl == null || uuid == null || location == null) {
            return null;
        }

        String plname = pl.getName();

        if (!plugin.isRegistered(pl)) {
            plugin.debug("Not allowing " + plname + " to access data. They didn't connect properly.");
            return null;
        }

        FileConfiguration setcache = plugin.readFile(uuid);

        double prevx = setcache.getDouble("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location + ".X");
        double prevy = setcache.getDouble("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location + ".Y") + 0.3D;
        double prevz = setcache.getDouble("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location + ".Z");
        float prevpitch = (float) setcache.getDouble("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location + ".Pitch");
        float prevyaw = (float) setcache.getDouble("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location + ".Yaw");
        String world = setcache.getString("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location + ".World");
        Location finalloc = new Location(plugin.getServer().getWorld(Objects.requireNonNull(world)), prevx, prevy, prevz, prevyaw, prevpitch);
        wasGet();
        return finalloc;
    }

    /**
     * Checks whether your plugin has a value, or a section, saved at {@code location} for this player.
     * Requires {@link #connect}.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path to check.
     * @return true if something is saved there; false otherwise, or if your plugin isn't connected.
     */
    public static boolean contains(Plugin pl, String uuid, String location) {
        if (pl == null || uuid == null || location == null) {
            return false;
        }

        String plname = pl.getName();

        if (!plugin.isRegistered(pl)) {
            plugin.debug("Not allowing " + pl.getName() + " to access data. They didn't connect properly.");
            return false;
        }

        FileConfiguration setcache = plugin.readFile(uuid);

        if (setcache.contains("Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location)) {
            return true;
        }

        wasGet();
        return false;
    }

    /**
     * Reads the raw value at {@code location} exactly as loaded from the file: a String, Integer,
     * Boolean, List, ItemStack, ConfigurationSection and so on. Requires {@link #connect}.
     *
     * @param pl       Your plugin (usually "this").
     * @param uuid     The UUID of the player as a String.
     * @param location The path to read.
     * @return The value, or null if nothing is saved there. Returns Boolean.FALSE, not null, if an
     *         argument is null or your plugin isn't connected.
     */
    public static Object get(Plugin pl, String uuid, String location) {
        if (pl == null || uuid == null || location == null) {
            return false;
        }

        String plname = pl.getName();

        if (!plugin.isRegistered(pl)) {
            plugin.debug("Not allowing " + pl.getName() + " to access data. They didn't connect properly.");
            return false;
        }

        wasGet();
        return plugin.readDetached(uuid, "Plugins." + plname.toUpperCase(Locale.ROOT) + "." + location);
    }

    /**
     * Sets a value as null, removing it (and anything nested under it) from the player's file.
     *
     * @param pl       Your plugin (usually "this"). Must be authenticated via PUUIDS.connect(this);
     * @param uuid     The UUID of the player as a String.
     * @param location Where under the player file to save as? (Similar to Configuration save paths)
     * @return The task id of the queued write, or 0 if it was rejected.
     */
    public static int setNull(Plugin pl, String uuid, String location) {
        if (pl == null || uuid == null || location == null) {
            return 0;
        }

        return plugin.set(pl, uuid, location, null);
    }

    /**
     * Removes ALL set values for your plugin from this player's file.
     *
     * @param pl   Your plugin (usually "this"). Must be authenticated via PUUIDS.connect(this);
     * @param uuid The UUID of the player as a String.
     * @return The task id of the queued write, or 0 if it was rejected.
     */
    public static int setNull(Plugin pl, String uuid) {
        if (pl == null || uuid == null) {
            return 0;
        }

        return plugin.set(pl, uuid, null);
    }

    /**
     * Add a string to an existing list.
     * <p>
     * The change is applied to the list as it is when the file is saved, so several calls in a row all
     * take effect, in order, even before the first has been saved.
     *
     * @param pl       Your plugin (usually "this"). Must be authenticated via PUUIDS.connect(this);
     * @param uuid     The UUID of the player as a String.
     * @param location Where under the player file to save as? (Similar to Configuration save paths)
     * @param add      The string you want to add and save to that player file.
     * @return The task id of the queued write, or 0 if it was rejected.
     */
    public static int addToStringList(Plugin pl, String uuid, String location, String add) {
        if (pl == null || uuid == null || location == null) {
            return 0;
        }

        return plugin.editList(pl, uuid, location, add, true, false);
    }

    /**
     * Add a int to an existing int list.
     * <p>
     * The change is applied to the list as it is when the file is saved, so several calls in a row all
     * take effect, in order, even before the first has been saved.
     *
     * @param pl       Your plugin (usually "this"). Must be authenticated via PUUIDS.connect(this);
     * @param uuid     The UUID of the player as a String.
     * @param location Where under the player file to save as? (Similar to Configuration save paths)
     * @param add      The int you want to add and save to that player file.
     * @return The task id of the queued write, or 0 if it was rejected.
     */
    public static int addToIntList(Plugin pl, String uuid, String location, int add) {
        if (pl == null || uuid == null || location == null) {
            return 0;
        }
        return plugin.editList(pl, uuid, location, add, true, true);
    }

    /**
     * Remove a string from an existing list. Only the first matching entry is removed.
     * <p>
     * The change is applied to the list as it is when the file is saved, so several calls in a row all
     * take effect, in order, even before the first has been saved.
     *
     * @param pl       Your plugin (usually "this"). Must be authenticated via PUUIDS.connect(this);
     * @param uuid     The UUID of the player as a String.
     * @param location Where under the player file to save as? (Similar to Configuration save paths)
     * @param add      The string you want to remove and save to that player file.
     * @return The task id of the queued write, or 0 if it was rejected.
     */
    public static int removeFromStringList(Plugin pl, String uuid, String location, String add) {
        if (pl == null || uuid == null || location == null) {
            return 0;
        }
        return plugin.editList(pl, uuid, location, add, false, false);
    }

    /**
     * Remove an int from an existing int list. Only the first matching entry is removed.
     * <p>
     * The change is applied to the list as it is when the file is saved, so several calls in a row all
     * take effect, in order, even before the first has been saved.
     *
     * @param pl       Your plugin (usually "this"). Must be authenticated via PUUIDS.connect(this);
     * @param uuid     The UUID of the player as a String.
     * @param location Where under the player file to save as? (Similar to Configuration save paths)
     * @param add      The int you want to remove and save to that player file.
     * @return The task id of the queued write, or 0 if it was rejected.
     */
    public static int removeFromIntList(Plugin pl, String uuid, String location, int add) {
        if (pl == null || uuid == null || location == null) {
            return 0;
        }

        return plugin.editList(pl, uuid, location, add, false, true);
    }

    /**
     * Set plugin data for your plugin in a player's data file.
     * <p>
     * The write is queued and saved off the main thread shortly afterwards, so this is cheap to call from
     * any thread. Until it is saved, the getters still return the old value. A {@link TimerSaved} event
     * carrying the returned task id is fired once it is on disk, or a {@link TimerFailed} event if it
     * never will be.
     *
     * @param pl       Your plugin (usually "this"). Must be authenticated via PUUIDS.connect(this);
     * @param uuid     The UUID of the player as a String.
     * @param location Where under the player file to save as? (Similar to Configuration save paths)
     * @param input    The value to save: a String, number, boolean, list, map, or ConfigurationSerializable such
     *                 as an ItemStack. UUIDs and enums are saved as their String form. Anything else is
     *                 rejected with a console warning, since Bukkit can't read it back. Null removes the value.
     *                 A map is saved as a section, and a dot in one of its keys nests that key a level
     *                 deeper, as in a path: {@code {"a.b": 1}} reads back as {@code {a: {b: 1}}}. Null keys,
     *                 and keys or paths that are empty or have an empty part between dots, are rejected.
     * @return The task id of the queued write, or 0 if it was rejected (for example, because your plugin
     *         isn't connected, or the value can't be saved).
     */
    public static int set(Plugin pl, String uuid, String location, Object input) {
        if (pl == null || uuid == null || location == null) {
            return 0;
        }

        return plugin.set(pl, uuid, location, input);
    }

    /**
     * Sets default values for already existing files without said value. Can only be executed while connections are being accepted.
     * <p>
     * This checks every player file on the calling thread (files already in memory aren't read again), then
     * queues one write per player that needs the default. On a large server, call it off the main thread.
     *
     * @param pl       Your plugin (usually "this"). Must be authenticated via PUUIDS.connect(this);
     * @param location Where do you want the value to be set?
     * @param input    What to set the default value as?
     * @return true once the defaults have been queued (even if no file needed one); false if called after
     *         startup, if your plugin isn't connected, or if an argument is null.
     */
    public static boolean addToAllWithout(Plugin pl, String location, Object input) {
        if (pl == null || location == null || input == null) {
            return false;
        }

        String plname = pl.getName();

        if (!plugin.allowConnections()) {
            plugin.debug(plname + " tried to set addToAllWithout method AFTER startup, this isn't allowed.");
            return false;
        }

        if (!plugin.isRegistered(pl)) {
            plugin.debug("Not allowing " + pl.getName() + " to access data. They didn't connect properly.");
            return false;
        }

        final File cache = new File(plugin.getDataFolder(), "Data");
        final String path = "Plugins." + Main.pluginKey(pl) + "." + location;

        int total = 0;

        for (File f : listData(cache)) {
            final String name = f.getName();
            if (!name.toLowerCase(Locale.ROOT).endsWith(".yml")) {
                continue;
            }
            // Writes go to the file by its name, so that is the UUID to use.
            final String playeruuid = name.substring(0, name.length() - 4);
            if (!Main.validKey(playeruuid)) {
                continue;
            }
            try {
                // One parse per file at most.
                if (FileStore.peek(f).get(path) == null && plugin.set(pl, playeruuid, location, input) != 0) {
                    total++;
                }
            } catch (Exception err) {
                plugin.debug("Unable to check " + name + " for " + plname + "'s default: " + err);
            }
        }

        if (total != 0) {
            plugin.debug(plname + " updated " + total + " files with their missing values.");
        }
        return true;
    }

    /**
     *  Returns the UUID that was randomly generated on the first run of PUUIDs for this server
     *  (stored as {@code Advanced.UUID} in its config.yml). It stays the same across restarts.
     *
     * @return This server's ID.
     */
    public static String getServerId() {
        return plugin.getServerId();
    }

    private static void wasGet() {
        plugin.getTimes.incrementAndGet();
    }

    /**
     * API versions for {@link #connect(Plugin, APIVersion)}. Always pass the newest one, {@link #V5}.
     * This release also still accepts {@link #V4}; V1 to V3 are rejected.
     */
    @SuppressWarnings("DeprecatedIsStillUsed")
    public enum APIVersion {
        @Deprecated V1,
        @Deprecated V2,
        @Deprecated V3,
        V4,
        V5;

        /**
         * @return true if this version is {@code other} or newer.
         */
        public boolean isAtLeast(APIVersion other) {
            return other != null && this.ordinal() >= other.ordinal();
        }

        /** Locations have been saved with their world since V4. */
        static boolean savesWorld(APIVersion version) {
            return version != null && version.isAtLeast(V4);
        }
    }
}
