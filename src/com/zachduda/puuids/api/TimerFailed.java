package com.zachduda.puuids.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jspecify.annotations.NonNull;

/**
 * Fired asynchronously when a queued write will never be saved: its value or path was refused while
 * saving, or the player's file couldn't be saved in a way that retrying would fix. It fires for every
 * plugin's writes, so check {@link #getPlugin()} before using {@link #getId()}.
 * <p>
 * Writes refused when queued return 0 instead, and get no event. Like {@link TimerSaved}, it isn't
 * fired while puuids shuts down.
 */
public class TimerFailed extends Event {

    private static final HandlerList HANDLERS = new HandlerList();
    private final String plname;
    private final String uuid;
    private final int taskid;
    private final String reason;

    public TimerFailed(String plname, String uuid, int taskid, String reason) {
        super(true);
        this.plname = plname;
        this.uuid = uuid;
        this.taskid = taskid;
        this.reason = reason;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }

    public @NonNull HandlerList getHandlers() {
        return HANDLERS;
    }

    /**
     * @return The name of the plugin that queued the write, in upper case.
     */
    public String getPlugin() {
        return this.plname;
    }

    /**
     * @return The task id that was returned when the write was queued.
     */
    public int getId() {
        return this.taskid;
    }

    /**
     * @return The UUID of the player whose file the write was for.
     */
    public String getUUID() {
        return this.uuid;
    }

    /**
     * @return Why the write wasn't saved, for logging.
     */
    public String getReason() {
        return this.reason;
    }
}
