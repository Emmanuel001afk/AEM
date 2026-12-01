package com.aem.store;

public class InstallResultReceiver extends android.content.BroadcastReceiver {
    @Override
    public void onReceive(android.content.Context context, android.content.Intent intent) {
        int status = intent.getIntExtra(
                android.content.pm.PackageInstaller.EXTRA_STATUS,
                android.content.pm.PackageInstaller.STATUS_FAILURE
        );
        String message = intent.getStringExtra(
                android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE
        );

        if (status == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) {
            android.content.Intent confirm =
                    intent.getParcelableExtra(android.content.Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(confirm);
                } catch (Exception e) {
                    android.util.Log.e("AEM_INSTALL", "Unable to launch install confirmation", e);
                }
            }
            return;
        }

        android.util.Log.i("AEM_INSTALL", "status=" + status + " " + message);

        // Write the outcome where the notification and the in-app list read it.
        // This receiver runs after AEM may already have been killed, so it is the
        // only place that can close a row the user last saw as "Installing".
        String activityId = intent.getStringExtra("aem_download_id");
        if (activityId != null && !activityId.isEmpty()) {
            try {
                AemActivityStore store = new AemActivityStore(context);
                AemActivityStore.Row row = store.get(activityId);
                if (row != null && !row.isTerminal()) {
                    if (status == android.content.pm.PackageInstaller.STATUS_SUCCESS) {
                        store.record(AemActivityStore.EVENT_COMPLETED, row, AemActivityStore.ORIGIN_SYSTEM);
                    } else {
                        AemActivityStore.Row failed = row.copy();
                        failed.error = message == null || message.isEmpty() ? "Android rejected the installation" : message;
                        store.record(AemActivityStore.EVENT_FAILED, failed, AemActivityStore.ORIGIN_SYSTEM);
                    }
                    AemNotificationController.publishAll(context, store);
                    AemTransferService.refresh(context);
                }
            } catch (Exception error) {
                android.util.Log.w("AEM_INSTALL", "Unable to record the install result", error);
            }
        }
        android.content.Intent event = new android.content.Intent("com.aem.store.INSTALL_RESULT");
        event.setPackage(context.getPackageName());
        event.putExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, status);
        event.putExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE, message);
        event.putExtra("aem_download_id", intent.getStringExtra("aem_download_id"));
        context.sendBroadcast(event);

        String path = intent.getStringExtra("aem_download_path");
        if (path != null && (status == android.content.pm.PackageInstaller.STATUS_SUCCESS
                || status >= android.content.pm.PackageInstaller.STATUS_FAILURE)) {
            try {
                java.io.File f = new java.io.File(path);
                if (f.exists()) f.delete();
            } catch (Exception ignored) {
            }
        }
    }
}
