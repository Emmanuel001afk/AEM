package com.aem.store;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Plain-JVM tests for the cancel / complete / direction rules the notification
 * shade depends on. No Android framework and no JSON library are involved: the
 * store's only dependency is SharedPreferences, which is stubbed in this file.
 *
 * Run (CI does this on every Android build — see tests/native/README.md):
 *
 *   javac -d /tmp/aem-native $(find tests/native/stub -name '*.java') \
 *     native/AemActivityStore.java native/AemTransferControl.java \
 *     tests/native/AemActivityStoreTest.java
 *   java -cp /tmp/aem-native com.aem.store.AemActivityStoreTest
 */
public final class AemActivityStoreTest {
    private static int passed = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        cancelFromNotificationMatchesCancelFromApp();
        cancelledNeverBecomesCompleted();
        completedNeverBecomesCancelled();
        progressIsMonotonicAndBounded();
        directionAndKindAreImmutable();
        retryIsANewAttempt();
        rowsSurviveAndCanBeRemoved();
        finishedNotificationsAreDismissibleButKeepHistory();
        wordingSeparatesIncomingAndOutgoing();
        aNotificationTapIsHandledOnce();
        if (!failures.isEmpty()) {
            System.out.println("FAILED " + failures.size() + " of " + (passed + failures.size()));
            for (String failure : failures) System.out.println("  - " + failure);
            System.exit(1);
        }
        System.out.println("OK " + passed + " activity store tests passed");
    }

    // ------------------------------------------------------------------ fixtures

    private static AemActivityStore store() throws Exception {
        FakeStore.reset();
        return FakeStore.create();
    }

    private static AemActivityStore.Row row(String id, String key, int attempt, String direction, String name, long size, long offset) {
        AemActivityStore.Row row = new AemActivityStore.Row();
        row.id = id;
        row.key = key;
        row.attempt = attempt;
        row.kind = AemActivityStore.KIND_TRANSFER;
        row.direction = direction;
        row.peer = "Pixel 7";
        row.name = name;
        row.size = size;
        row.offset = offset;
        row.state = AemActivityStore.STATE_ACTIVE;
        row.stage = AemActivityStore.STAGE_TRANSFERRING;
        row.startedAt = 1000L;
        row.updatedAt = 1000L;
        return row;
    }

    private static void check(boolean condition, String message) {
        if (condition) {
            passed++;
            return;
        }
        failures.add(message);
    }

    private static void equal(Object expected, Object actual, String message) {
        boolean same = expected == null ? actual == null : expected.equals(actual);
        check(same, message + " (expected " + expected + ", got " + actual + ")");
    }

    // ------------------------------------------------------------------ tests

    private static void cancelFromNotificationMatchesCancelFromApp() throws Exception {
        AemActivityStore fromNotification = store();
        AemActivityStore.Row a = row("k#1", "k", 1, AemActivityStore.DIRECTION_RECEIVE, "holiday.mp4", 1000L, 400L);
        fromNotification.begin(a, AemActivityStore.ORIGIN_APP);
        AemActivityStore.Row cancelledA = fromNotification.record(AemActivityStore.EVENT_CANCELLED, fromNotification.get("k#1"), AemActivityStore.ORIGIN_NOTIFICATION);

        AemActivityStore fromApp = store();
        fromApp.begin(row("k#1", "k", 1, AemActivityStore.DIRECTION_RECEIVE, "holiday.mp4", 1000L, 400L), AemActivityStore.ORIGIN_APP);
        AemActivityStore.Row cancelledB = fromApp.record(AemActivityStore.EVENT_CANCELLED, fromApp.get("k#1"), AemActivityStore.ORIGIN_APP);

        equal(cancelledA.state, cancelledB.state, "cancel state is the same from either surface");
        equal(cancelledA.offset, cancelledB.offset, "a cancel keeps the committed bytes");
        equal(cancelledA.title(), cancelledB.title(), "the notification title does not depend on where you cancelled");
        equal(AemActivityStore.ORIGIN_NOTIFICATION, cancelledA.cancelVia, "the row records that the notification cancelled it");
        equal(AemActivityStore.ORIGIN_APP, cancelledB.cancelVia, "the row records that the app cancelled it");
        check(cancelledA.isTerminal(), "a cancelled row is terminal");
    }

    private static void cancelledNeverBecomesCompleted() throws Exception {
        AemActivityStore store = store();
        store.begin(row("k#1", "k", 1, AemActivityStore.DIRECTION_RECEIVE, "app.apk", 1000L, 300L), AemActivityStore.ORIGIN_APP);
        // The download thread's own last observation, taken before the cancel landed.
        AemActivityStore.Row late = store.get("k#1");
        store.record(AemActivityStore.EVENT_CANCELLED, store.get("k#1"), AemActivityStore.ORIGIN_NOTIFICATION);
        late.state = AemActivityStore.STATE_COMPLETED;
        late.offset = 1000L;
        late.completedAt = System.currentTimeMillis() + 1000L;
        AemActivityStore.Row stored = store.record(AemActivityStore.EVENT_COMPLETED, late, AemActivityStore.ORIGIN_SYSTEM);
        equal(AemActivityStore.STATE_CANCELLED, stored.state, "a completion that arrives after a cancel is refused");
        equal(300L, stored.offset, "a cancelled row keeps its committed offset, not the claimed full size");
        equal(0L, stored.completedAt, "a cancelled row never claims a completion time");
    }

    private static void completedNeverBecomesCancelled() throws Exception {
        AemActivityStore store = store();
        store.begin(row("k#1", "k", 1, AemActivityStore.DIRECTION_SEND, "report.pdf", 500L, 500L), AemActivityStore.ORIGIN_APP);
        store.record(AemActivityStore.EVENT_COMPLETED, store.get("k#1"), AemActivityStore.ORIGIN_APP);
        AemActivityStore.Row after = store.record(AemActivityStore.EVENT_CANCELLED, store.get("k#1"), AemActivityStore.ORIGIN_NOTIFICATION);
        equal(AemActivityStore.STATE_COMPLETED, after.state, "a finished transfer cannot be cancelled afterwards");
        equal(500L, after.offset, "a finished row reports its full size");
        check(after.completedAt > 0L, "a finished row keeps its completion time");
    }

    private static void progressIsMonotonicAndBounded() throws Exception {
        AemActivityStore store = store();
        store.begin(row("k#1", "k", 1, AemActivityStore.DIRECTION_RECEIVE, "big.iso", 1000L, 0L), AemActivityStore.ORIGIN_APP);
        store.record(AemActivityStore.EVENT_PROGRESS, withOffset(store.get("k#1"), 600L), AemActivityStore.ORIGIN_APP);
        store.record(AemActivityStore.EVENT_PROGRESS, withOffset(store.get("k#1"), 200L), AemActivityStore.ORIGIN_APP);
        equal(600L, store.get("k#1").offset, "a late progress tick cannot rewind the bar");
        store.record(AemActivityStore.EVENT_PROGRESS, withOffset(store.get("k#1"), 999_999L), AemActivityStore.ORIGIN_APP);
        equal(600L, store.get("k#1").offset, "an impossible progress claim is ignored, not treated as 100 %");
        equal(60, store.get("k#1").percent(), "the percentage follows the committed bytes");
    }

    private static AemActivityStore.Row withOffset(AemActivityStore.Row row, long offset) {
        AemActivityStore.Row copy = row.copy();
        copy.offset = offset;
        return copy;
    }

    private static void directionAndKindAreImmutable() throws Exception {
        AemActivityStore store = store();
        store.begin(row("k#1", "k", 1, AemActivityStore.DIRECTION_RECEIVE, "photo.jpg", 100L, 0L), AemActivityStore.ORIGIN_APP);
        AemActivityStore.Row flipped = store.get("k#1");
        flipped.direction = AemActivityStore.DIRECTION_SEND;
        flipped.kind = AemActivityStore.KIND_DOWNLOAD;
        store.record(AemActivityStore.EVENT_PROGRESS, flipped, AemActivityStore.ORIGIN_SYSTEM);
        equal(AemActivityStore.DIRECTION_RECEIVE, store.get("k#1").direction, "a later observation cannot flip the direction");
        equal(AemActivityStore.KIND_TRANSFER, store.get("k#1").kind, "a later observation cannot relabel a transfer as a download");
        equal("Receiving", store.get("k#1").title(), "a receive is never announced as a download");
        AemActivityStore.Row sending = store.list().get(0);
        equal("Incoming", sending.isSending() ? "Outgoing" : "Incoming", "the row reports incoming");
    }

    private static void retryIsANewAttempt() throws Exception {
        AemActivityStore store = store();
        store.begin(row("k#1", "k", 1, AemActivityStore.DIRECTION_SEND, "video.mp4", 100L, 10L), AemActivityStore.ORIGIN_APP);
        store.record(AemActivityStore.EVENT_FAILED, store.get("k#1"), AemActivityStore.ORIGIN_SYSTEM);
        AemActivityStore.Row restarted = store.begin(row("k#1", "k", 1, AemActivityStore.DIRECTION_SEND, "video.mp4", 100L, 0L), AemActivityStore.ORIGIN_APP);
        equal(AemActivityStore.STATE_FAILED, restarted.state, "a finished attempt is never restarted in place");
        // A retry is attempt 2 of the same key; the store names it key#2 on its own,
        // so a caller may hand over only the key and attempt.
        AemActivityStore.Row second = row("", "k", 2, AemActivityStore.DIRECTION_SEND, "video.mp4", 100L, 0L);
        AemActivityStore.Row retry = store.begin(second, AemActivityStore.ORIGIN_APP);
        equal("k#2", retry.id, "the retry id is derived from the key and the attempt");
        equal(2, retry.attempt, "a retry is a new attempt");
        equal(AemActivityStore.STATE_ACTIVE, retry.state, "the retry is the row that is running now");
        equal(2, store.list().size(), "both attempts are kept so the failed one is still explained");
    }

    private static void rowsSurviveAndCanBeRemoved() throws Exception {
        AemActivityStore store = store();
        store.begin(row("done#1", "done", 1, AemActivityStore.DIRECTION_RECEIVE, "kept.txt", 10L, 10L), AemActivityStore.ORIGIN_APP);
        store.record(AemActivityStore.EVENT_COMPLETED, store.get("done#1"), AemActivityStore.ORIGIN_APP);
        store.begin(row("open#1", "open", 1, AemActivityStore.DIRECTION_RECEIVE, "running.txt", 10L, 4L), AemActivityStore.ORIGIN_APP);
        AemActivityStore reopened = FakeStore.reload(store);
        equal(2, reopened.list().size(), "rows survive a restart");
        equal(AemActivityStore.STATE_COMPLETED, reopened.get("done#1").state, "a finished row keeps its outcome across a restart");
        check(reopened.remove("done#1"), "a finished row can be removed");
        check(!reopened.remove("open#1"), "a running row is never removed");
        equal(1, reopened.list().size(), "removing one row leaves the rest");
        check(reopened.remove("done#1") == false, "removing twice is a no-op");
    }

    private static void finishedNotificationsAreDismissibleButKeepHistory() throws Exception {
        AemActivityStore store = store();
        store.begin(row("done#1", "done", 1, AemActivityStore.DIRECTION_RECEIVE, "kept.txt", 10L, 10L), AemActivityStore.ORIGIN_APP);
        store.record(AemActivityStore.EVENT_COMPLETED, store.get("done#1"), AemActivityStore.ORIGIN_APP);
        check(!store.isDismissed("done#1"), "a new result is not dismissed");
        store.dismissNotification("done#1");
        check(store.isDismissed("done#1"), "swiping the result away stops the re-post");
        equal(AemActivityStore.STATE_COMPLETED, store.get("done#1").state, "swiping a result never deletes the history row");
        // Swiping a *running* row away is not possible in the shade, and if a result
        // does start running again the dismissal is forgotten so it is shown again.
        store.begin(row("again#1", "again", 1, AemActivityStore.DIRECTION_SEND, "x.txt", 10L, 0L), AemActivityStore.ORIGIN_APP);
        store.record(AemActivityStore.EVENT_PAUSED, store.get("again#1"), AemActivityStore.ORIGIN_NOTIFICATION);
        store.dismissNotification("again#1");
        store.record(AemActivityStore.EVENT_RESUMED, store.get("again#1"), AemActivityStore.ORIGIN_NOTIFICATION);
        check(!store.isDismissed("again#1"), "a row that starts running again is shown again");
    }

    private static void wordingSeparatesIncomingAndOutgoing() throws Exception {
        AemActivityStore store = store();
        AemActivityStore.Row incoming = row("in#1", "in", 1, AemActivityStore.DIRECTION_RECEIVE, "a.bin", 100L, 50L);
        AemActivityStore.Row outgoing = row("out#1", "out", 1, AemActivityStore.DIRECTION_SEND, "b.bin", 100L, 50L);
        outgoing.peer = "Laptop";
        store.begin(incoming, AemActivityStore.ORIGIN_APP);
        store.begin(outgoing, AemActivityStore.ORIGIN_APP);
        equal("Receiving", store.get("in#1").title(), "incoming file wording");
        equal("Sending", store.get("out#1").title(), "outgoing file wording");
        check(store.get("in#1").detailLine().contains("from Pixel 7"), "incoming detail names where it is from");
        check(store.get("out#1").detailLine().contains("to Laptop"), "outgoing detail names where it is going");
        AemActivityStore.Row download = row("dl#1", "dl", 1, AemActivityStore.DIRECTION_RECEIVE, "app.apk", 100L, 10L);
        download.kind = AemActivityStore.KIND_DOWNLOAD;
        store.begin(download, AemActivityStore.ORIGIN_APP);
        equal("Downloading", store.get("dl#1").title(), "a store download says downloading");
        equal("Downloading", store.get("dl#1").title(), "a download is not announced as a transfer");
        AemActivityStore.Row paused = store.get("dl#1");
        store.record(AemActivityStore.EVENT_PAUSED, paused, AemActivityStore.ORIGIN_NOTIFICATION);
        equal("Download paused", store.get("dl#1").title(), "a pause from the notification shows as paused");
        store.record(AemActivityStore.EVENT_CANCELLED, store.get("dl#1"), AemActivityStore.ORIGIN_NOTIFICATION);
        equal("Download cancelled", store.get("dl#1").title(), "a cancel from the notification shows as cancelled");
    }

    private static void aNotificationTapIsHandledOnce() throws Exception {
        // A result notification offers only Dismiss, and goes away with its row, so
        // "is the row still there?" cannot tell the receiver a tap was handled. The
        // control channel remembers the tap instead.
        String id = "double#1";
        AemTransferControl.reset(id);
        check(AemTransferControl.request(id, AemTransferControl.OP_CANCEL), "the first tap is handled");
        check(!AemTransferControl.request(id, AemTransferControl.OP_CANCEL), "a second tap for the same row does nothing");
        AemTransferControl.reset(id);
        check(AemTransferControl.request(id, AemTransferControl.OP_CANCEL), "a retry that reuses the id can be cancelled again");
    }

    // ------------------------------------------------------------------ fake Android surface

    /**
     * The store talks to SharedPreferences and org.json only. Both are faked here
     * with the smallest possible implementation so the logic can be tested without
     * an emulator; the fakes are stored in a map so `reload` can prove persistence.
     */
    static final class FakeStore {
        /** Shared on purpose: a reload must see what the previous instance wrote. */
        private static final MemoryPreferences PREFS = new MemoryPreferences();
        private static final android.content.Context CONTEXT = new android.content.Context(PREFS);

        static AemActivityStore create() {
            return new AemActivityStore(CONTEXT);
        }

        static AemActivityStore reload(AemActivityStore previous) {
            return new AemActivityStore(CONTEXT);
        }

        static void reset() {
            PREFS.clear();
        }
    }

    /** The smallest SharedPreferences that behaves like the real one for this store. */
    static final class MemoryPreferences implements android.content.SharedPreferences {
        private final Map<String, String> values = new LinkedHashMap<>();

        void clear() { values.clear(); }

        @Override public String getString(String key, String fallback) {
            String value = values.get(key);
            return value == null ? fallback : value;
        }

        @Override public android.content.SharedPreferences.Editor edit() {
            return new android.content.SharedPreferences.Editor() {
                @Override public android.content.SharedPreferences.Editor putString(String key, String value) {
                    values.put(key, value);
                    return this;
                }
                @Override public android.content.SharedPreferences.Editor remove(String key) {
                    values.remove(key);
                    return this;
                }
                @Override public boolean commit() { return true; }
                @Override public void apply() { }
            };
        }
    }
}
