package com.aem.store;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Receives the notification's cancel / pause / resume / open / dismissed taps.
 *
 * The important part is the order: the store is updated *first*, so the row the
 * app reads is already cancelled (or paused, or resumed) before the work owner is
 * told to stop. That is what makes a cancel in the shade and a cancel in the app
 * end in the same place even when the download thread was a millisecond away from
 * reporting success.
 */
public class AemNotificationActionReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        String id = intent.getStringExtra(AemNotificationController.EXTRA_ID);
        if (id == null || id.isEmpty()) return;
        String origin = intent.getStringExtra(AemNotificationController.EXTRA_ORIGIN);
        if (origin == null || origin.isEmpty()) origin = AemActivityStore.ORIGIN_NOTIFICATION;
        AemActivityStore store = new AemActivityStore(context);

        if (AemNotificationController.ACTION_CANCEL.equals(action)) {
            AemActivityStore.Row before = store.get(id);
            // Nothing to cancel once the attempt has ended; leave the result row
            // alone rather than rewriting history, but re-derive the shade so a
            // stale "ongoing" card cannot keep offering a Cancel that does nothing.
            if (before == null || before.isTerminal()) {
                AemNotificationController.publishAll(context, store);
                AemTransferService.refresh(context);
                return;
            }
            store.record(AemActivityStore.EVENT_CANCELLED, before, AemActivityStore.ORIGIN_NOTIFICATION);
            notifyOwner(AemNotificationController.ACTION_CANCEL, id);
            AemNotificationController.publishAll(context, store);
            AemTransferService.refresh(context);
            return;
        }

        if (AemNotificationController.ACTION_PAUSE.equals(action)) {
            AemActivityStore.Row before = store.get(id);
            if (before == null || before.isTerminal()) return;
            store.record(AemActivityStore.EVENT_PAUSED, before, AemActivityStore.ORIGIN_NOTIFICATION);
            notifyOwner(AemNotificationController.ACTION_PAUSE, id);
            AemNotificationController.publishAll(context, store);
            AemTransferService.refresh(context);
            return;
        }

        if (AemNotificationController.ACTION_RESUME.equals(action)) {
            AemActivityStore.Row before = store.get(id);
            if (before == null || before.isTerminal()) return;
            store.record(AemActivityStore.EVENT_RESUMED, before, AemActivityStore.ORIGIN_NOTIFICATION);
            notifyOwner(AemNotificationController.ACTION_RESUME, id);
            AemNotificationController.publishAll(context, store);
            AemTransferService.refresh(context);
            return;
        }

        if (AemNotificationController.ACTION_DISMISS.equals(action)) {
            // Swiping a result away must not delete the history row; it only
            // stops this row from being re-posted on the next publish.
            store.dismissNotification(id);
            return;
        }

        if (AemNotificationController.ACTION_OPEN.equals(action)) {
            String section = intent.getStringExtra(AemNotificationController.EXTRA_SECTION);
            try {
                Intent open = new Intent(context, AemTransferActivity.class);
                open.putExtra("appearance", intent.getStringExtra("appearance"));
                open.putExtra("section", section == null ? "Downloads" : ("transfer".equals(section) ? "Transfer" : "Downloads"));
                open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(open);
            } catch (Exception ignored) {
                // Opening the activity is a convenience; the row is already stored.
            }
        }
    }

    /**
     * Hand the operation to whoever owns the work in this process (the download
     * thread or the transfer screen). If nobody is registered — AEM was killed —
     * the operation stays pending and the restarted owner picks it up, while the
     * durable row has already recorded the decision.
     */
    private static void notifyOwner(String action, String id) {
        String operation = AemNotificationController.ACTION_PAUSE.equals(action) ? AemTransferControl.OP_PAUSE
                : AemNotificationController.ACTION_RESUME.equals(action) ? AemTransferControl.OP_RESUME
                : AemTransferControl.OP_CANCEL;
        AemTransferControl.request(id, operation);
    }
}
