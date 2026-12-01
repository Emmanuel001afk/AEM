package com.aem.store;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Process-wide control channel between the notification shade and whatever is
 * actually doing the work (an in-app download thread, or the transfer activity).
 *
 * Notification actions run in a {@link android.content.BroadcastReceiver}, which
 * has no reference to the download thread or to the activity. Registering the
 * owner here lets a notification tap reach the same method an in-app button
 * calls; if the owner is gone (the user swiped AEM away), the request is held as
 * a pending operation so the restarted owner sees it instead of silently
 * continuing a download the user already cancelled.
 */
public final class AemTransferControl {
    public static final String OP_CANCEL = "cancel";
    public static final String OP_PAUSE = "pause";
    public static final String OP_RESUME = "resume";

    /** Implemented by the object that owns one attempt. */
    public interface Owner {
        void pause(String id);
        void resume(String id);
        void cancel(String id);
    }

    private static final Map<String, Owner> owners = new LinkedHashMap<>();
    private static final Map<String, String> pending = new LinkedHashMap<>();

    private AemTransferControl() { }

    public static synchronized void register(String id, Owner owner) {
        if (id == null || id.isEmpty() || owner == null) return;
        owners.put(id, owner);
        flush(id, owner);
    }

    public static synchronized void unregister(String id, Owner owner) {
        if (id == null) return;
        if (owner == null || owners.get(id) == owner) owners.remove(id);
    }

    /** Deliver an operation to the owner, or remember it for the next owner. */
    public static synchronized void request(String id, String operation) {
        if (id == null || id.isEmpty() || operation == null) return;
        Owner owner = owners.get(id);
        if (owner == null) {
            pending.put(id, operation);
            return;
        }
        deliver(owner, operation, id);
    }

    /** True when something in this process is actively working on the row. */
    public static synchronized boolean isLive(String id) {
        return id != null && owners.containsKey(id);
    }

    public static synchronized Set<String> liveIds() {
        return new HashSet<>(owners.keySet());
    }

    /** Consume a request that arrived while no owner was registered. */
    public static synchronized String takePending(String id) {
        return id == null ? null : pending.remove(id);
    }

    public static synchronized boolean hasPending(String id) {
        return id != null && pending.containsKey(id);
    }

    private static void flush(String id, Owner owner) {
        String operation = pending.remove(id);
        if (operation != null) deliver(owner, operation, id);
    }

    private static void deliver(Owner owner, String operation, String id) {
        try {
            if (OP_CANCEL.equals(operation)) owner.cancel(id);
            else if (OP_PAUSE.equals(operation)) owner.pause(id);
            else if (OP_RESUME.equals(operation)) owner.resume(id);
        } catch (Exception ignored) {
            // The owner is responsible for its own error state; a failed action
            // must never crash the notification surface.
        }
    }
}
