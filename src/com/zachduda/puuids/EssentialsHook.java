package com.zachduda.puuids;

import com.earth2me.essentials.Essentials;
import com.earth2me.essentials.User;
import org.bukkit.Bukkit;

import java.util.Queue;
import java.util.UUID;

/** Kept out of Main so servers without Essentials never load its classes. */
final class EssentialsHook {

    private EssentialsHook() {
    }

    /**
     * Resets the Essentials data of up to {@code limit} queued players. Banned players are skipped
     * because their data file is what keeps them banned. Call on the main thread.
     *
     * @return how many players were reset.
     */
    static int reset(Queue<String> uuids, Main plugin, int limit) {
        final Essentials ess = (Essentials) Bukkit.getPluginManager().getPlugin("Essentials");
        if (ess == null) {
            uuids.clear();
            return 0;
        }

        int cleaned = 0;
        String id;
        for (int taken = 0; taken < limit && (id = uuids.poll()) != null; taken++) {
            try {
                final User user = ess.getUser(UUID.fromString(id));
                if (user == null || user.getBase().isBanned()) {
                    continue;
                }
                user.reset();
                cleaned++;
            } catch (Exception err) {
                plugin.debug("Unable to clean up Essentials data for " + id + ": " + err);
            }
        }
        return cleaned;
    }
}
