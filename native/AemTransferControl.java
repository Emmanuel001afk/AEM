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

    /**
     * Notifications already answered in this process. The UI deletes a finished
     * row as soon as it is removed, so "is this row still alive?" cannot decide
     * whether a tap was already handled; this can, and it keeps a double tap from
     * cancelling a retry that happens to reuse the same id.
     */
    private static final Set<String> handled = new HashSet<>();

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

    /**
     * Deliver an operation to the owner, or remember it for the next owner. Returns
     * true when this call is the one that handled the tap, so the caller knows
     * whether it should still write the store.
     */
    public static synchronized boolean request(String id, String operation) {
        if (id == null || id.isEmpty() || operation == null) return false;
        String token = id + "|" + operation;
        if (!handled.add(token)) return false;
        Owner owner = owners.get(id);
        if (owner == null) {
            pending.put(id, operation);
            return true;
        }
        deliver(owner, operation, id);
        return true;
    }

    /** Forget the handled tokens for a row that has become active again. */
    public static synchronized void reset(String id) {
        if (id == null) return;
        handled.remove(id + "|" + OP_CANCEL);
        handled.remove(id + "|" + OP_PAUSE);
        handled.remove(id + "|" + OP_RESUME);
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
