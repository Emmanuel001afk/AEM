import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import {createRequire} from 'node:module';
const require = createRequire(import.meta.url);
const A = require('../dist-electron/transfer/activity.js');

/** Every assertion below runs against the electron copy of the model; a separate check at the
 * bottom proves the renderer copy is byte-identical, so the app and the notification layer can
 * never disagree about what a cancelled transfer means. */

const entry = (patch = {}) => ({
  id: 'transfer:receive:laptop|holiday.mp4#1',
  key: 'transfer:receive:laptop|holiday.mp4',
  attempt: 1,
  kind: 'transfer',
  direction: 'receive',
  peer: 'laptop',
  name: 'holiday.mp4',
  size: 1000,
  offset: 0,
  stage: 'transferring',
  state: 'active',
  startedAt: 1000,
  updatedAt: 1000,
  lastOrigin: 'app',
  ...patch,
});

const event = (type, patch = {}, origin = 'app', at = 1100, message) => ({
  type, at, origin, entry: entry({...patch, updatedAt: at}), ...(message === undefined ? {} : {message}),
});

test('the renderer and desktop copies of the activity model are identical', () => {
  const renderer = fs.readFileSync('src/domain/activity.ts', 'utf8');
  const desktop = fs.readFileSync('electron/transfer/activity.ts', 'utf8');
  assert.equal(desktop, renderer, 'electron/transfer/activity.ts must be a byte-identical copy of src/domain/activity.ts');
});

test('a cancel from the notification and a cancel from the app produce the same row', () => {
  const started = A.reduceActivity(undefined, event('started'));
  const fromNotification = A.reduceActivity(started, event('cancelled', {}, 'notification', 1500, 'Cancelled from the notification'));
  const fromApp = A.reduceActivity(started, event('cancelled', {}, 'app', 1500, 'Cancelled in the app'));
  for (const key of ['state', 'stage', 'offset', 'size', 'direction', 'kind', 'terminalAt']) {
    assert.deepEqual(fromNotification[key], fromApp[key], `${key} must not depend on where the user cancelled`);
  }
  assert.equal(fromNotification.cancel.via, 'notification');
  assert.equal(fromApp.cancel.via, 'app');
  assert.equal(A.activityTitle(fromNotification), A.activityTitle(fromApp));
  assert.equal(A.isTerminal(fromNotification.state), true);
});

test('a late completion can never turn a cancelled attempt into a finished one', () => {
  const started = A.reduceActivity(undefined, event('started'));
  const cancelled = A.reduceActivity(started, event('cancelled', {}, 'notification', 1400));
  const lateComplete = A.reduceActivity(cancelled, event('completed', {offset: 1000}, 'system', 1999));
  assert.equal(lateComplete.state, 'cancelled');
  assert.equal(lateComplete.terminalAt, 1400);
  assert.equal(lateComplete.completedAt, undefined);
  assert.equal(A.isTerminal(lateComplete.state), true);
  // The same is true in the other order: a finished transfer is never un-finished.
  const completed = A.reduceActivity(started, event('completed', {offset: 1000}, 'app', 1400));
  assert.equal(A.reduceActivity(completed, event('cancelled', {}, 'notification', 1999)).state, 'completed');
});

test('one attempt has exactly one outcome, decided by the earliest terminal observation', () => {
  const started = A.reduceActivity(undefined, event('started'));
  const failed = A.reduceActivity(started, event('failed', {}, 'system', 1200, 'Wi-Fi dropped'));
  const thenComplete = A.reduceActivity(failed, event('completed', {offset: 1000}, 'app', 5000));
  assert.equal(thenComplete.state, 'failed');
  assert.match(thenComplete.error, /Wi-Fi dropped/);
  const declined = A.reduceActivity(started, event('declined', {}, 'remote', 1300));
  assert.equal(A.reduceActivity(declined, event('completed', {offset: 1000}, 'app', 1400)).state, 'declined');
});

test('progress is monotonic, bounded, and never moves a terminal row', () => {
  let row = A.reduceActivity(undefined, event('started'));
  row = A.reduceActivity(row, event('progress', {offset: 400}, 'app', 1200));
  row = A.reduceActivity(row, event('progress', {offset: 250}, 'app', 1300));
  assert.equal(row.offset, 400, 'an out-of-order progress tick cannot rewind the bar');
  row = A.reduceActivity(row, event('progress', {offset: 9000}, 'app', 1400));
  assert.equal(row.offset, 400, 'an impossible progress tick is ignored, not treated as 100 %');
  assert.equal(A.percentComplete(row), 40);
  row = A.reduceActivity(row, event('cancelled', {offset: 400}, 'app', 1500));
  row = A.reduceActivity(row, event('progress', {offset: 1000}, 'app', 1600));
  assert.equal(row.offset, 400, 'a cancelled row keeps the bytes it actually committed');
  const complete = A.reduceActivity(A.reduceActivity(undefined, event('started')), event('completed', {offset: 10}, 'app', 1400));
  assert.equal(complete.offset, 1000, 'a completed row reports its full size');
  assert.equal(A.percentComplete(complete), 100);
});

test('a retry is a new attempt; a cancelled or finished attempt is never reused', () => {
  const cancelled = A.reduceActivity(undefined, event('started'));
  const closed = A.reduceActivity(cancelled, event('cancelled', {}, 'app', 1200));
  const reopened = A.reduceActivity(closed, event('started', {}, 'app', 1300));
  assert.equal(reopened.state, 'cancelled', 'restarting a cancelled row in place would show a download with no file behind it');
  const retry = A.reduceActivity(undefined, {...event('started', {id: `${closed.key}#2`, attempt: 2}, 'app', 1300)});
  assert.equal(retry.attempt, 2);
  assert.equal(retry.state, 'active');
  const list = A.latestPerKey([closed, retry]);
  assert.equal(list.length, 1, 'a retried row replaces its own history entry');
  assert.equal(list[0].attempt, 2);
});

test('direction and kind are fixed at creation and never inferred later', () => {
  const started = A.reduceActivity(undefined, {
    type: 'started', at: 1000, origin: 'app',
    entry: {...entry({direction: 'receive'})},
  });
  const flipped = A.reduceActivity(started, {
    type: 'progress', at: 1200, origin: 'app',
    entry: {...entry({direction: 'send', kind: 'download', offset: 500})},
  });
  assert.equal(flipped.direction, 'receive');
  assert.equal(flipped.kind, 'transfer');
  assert.equal(A.directionLabel(started), 'Incoming');
  assert.match(A.activityTitle(started), /Receiving/);
  assert.match(A.activityTitle(A.reduceActivity(started, event('completed', {offset: 1000}, 'app', 1500))), /Received/);
  assert.match(A.activityTitle(A.reduceActivity(started, event('cancelled', {}, 'app', 1500))), /Receiving cancelled/);
  const outgoing = A.reduceActivity(undefined, event('started', {direction: 'send', peer: 'phone', name: 'a.apk'}));
  assert.equal(A.directionLabel(outgoing), 'Outgoing');
  assert.match(A.activityTitle(outgoing), /Sending/);
});

test('in-flight callbacks that arrive after the user acted never resurrect a row', () => {
  const started = A.reduceActivity(undefined, event('started'));
  const paused = A.reduceActivity(started, event('paused', {}, 'app', 1100));
  const resumed = A.reduceActivity(paused, event('resumed', {}, 'notification', 1200));
  assert.equal(resumed.state, 'active');
  assert.equal(A.reduceActivity(resumed, event('paused', {}, 'system', 3000)).state, 'paused');
  const cancelled = A.reduceActivity(resumed, event('cancelled', {}, 'notification', 3100));
  assert.equal(A.reduceActivity(cancelled, event('resumed', {}, 'app', 3200)).state, 'cancelled');
  assert.equal(A.reduceActivity(cancelled, event('paused', {}, 'app', 3200)).state, 'cancelled');
});

test('two observers of the same attempt collapse into one honest row', () => {
  const app = entry({offset: 600, updatedAt: 1600, lastOrigin: 'app'});
  const notification = entry({offset: 400, updatedAt: 1500, lastOrigin: 'notification'});
  const merged = A.mergeActivityList([app], [notification]);
  assert.equal(merged.length, 1, 'the same attempt is one row, whichever screen reported it');
  assert.equal(merged[0].offset, 600);
  const appCancelled = A.reduceActivity(app, event('cancelled', {offset: 600}, 'app', 1700));
  const mergedWithCancel = A.mergeActivityList([appCancelled], [entry({offset: 900, updatedAt: 1800})]);
  assert.equal(mergedWithCancel[0].state, 'cancelled', 'a stale "downloading" snapshot cannot overwrite a cancel');
  assert.equal(mergedWithCancel[0].offset, 600, 'cancelled rows keep the committed offset, not the stale one');
  assert.equal(mergedWithCancel[0].cancel.via, 'app', 'the cancel record survives a merge');
});

test('organisation: filters, sorting and summaries separate directions', () => {
  const send = A.reduceActivity(undefined, event('started', {id: 'k1#1', key: 'k1', direction: 'send', peer: 'phone', name: 'photo.jpg', offset: 100, size: 400}));
  const receive = A.reduceActivity(undefined, event('started', {id: 'k2#1', key: 'k2', direction: 'receive', peer: 'laptop', name: 'film.mkv', offset: 0, size: 900}));
  const done = A.reduceActivity(undefined, event('completed', {id: 'k3#1', key: 'k3', direction: 'receive', peer: 'tablet', name: 'notes.txt', offset: 10, size: 10}, 'app', 1200));
  const cancelled = A.reduceActivity(undefined, event('cancelled', {id: 'k4#1', key: 'k4', direction: 'send', peer: 'phone', name: 'big.iso', offset: 5, size: 50}, 'notification', 1300));
  const rows = [send, receive, done, cancelled];
  assert.deepEqual(A.filterActivity(rows, {direction: 'send'}).map(r => r.name).sort(), ['big.iso', 'photo.jpg']);
  assert.deepEqual(A.filterActivity(rows, {state: 'cancelled'}).map(r => r.name), ['big.iso']);
  assert.deepEqual(A.filterActivity(rows, {state: 'active'}).map(r => r.name).sort(), ['film.mkv', 'photo.jpg'], 'active includes paused rows');
  assert.deepEqual(A.filterActivity(rows, {query: 'LAPTOP'}).map(r => r.name), ['film.mkv']);
  const summary = A.summarizeActivity(rows);
  assert.equal(summary.total, 4);
  assert.equal(summary.active, 2);
  assert.equal(summary.completed, 1);
  assert.equal(summary.cancelled, 1);
  assert.equal(summary.sending, 2);
  assert.equal(summary.receiving, 2);
  assert.equal(summary.sendBytes, 100, 'only running rows count towards live progress');
  assert.equal(summary.receiveBytes, 0);
  assert.equal(summary.sendTotalBytes, 400);
  const sorted = A.sortActivity(rows);
  assert.deepEqual(sorted.slice(0, 2).map(r => r.name).sort(), ['film.mkv', 'photo.jpg'], 'running rows come before finished ones');
});

test('retention keeps running work and forgets old finished rows', () => {
  const now = Date.parse('2026-12-01T12:00:00.000Z');
  const open = A.reduceActivity(undefined, event('started', {id: 'open#1', key: 'open', name: 'current.bin'}, 'app', now));
  const oldDone = A.reduceActivity(undefined, event('completed', {id: 'old#1', key: 'old', name: 'old.bin', offset: 10}, 'app', now - 9 * 24 * 3600 * 1000));
  const freshDone = A.reduceActivity(undefined, event('completed', {id: 'fresh#1', key: 'fresh', name: 'fresh.bin', offset: 10}, 'app', now - 1000));
  const pruned = A.pruneActivity([open, oldDone, freshDone], {now, limit: 3});
  assert.deepEqual(pruned.map(r => r.name).sort(), ['current.bin', 'fresh.bin'].sort());
  assert.equal(A.pruneActivity([open, freshDone, oldDone], {now, limit: 2}).length, 2);
  const capped = A.pruneActivity([open, freshDone, oldDone], {now, limit: 1});
  assert.deepEqual(capped.map(r => r.name), ['current.bin'], 'a running row survives the hard cap alone');
  assert.equal(A.pruneActivity([open], {now, limit: 1}).length, 1, 'a running row is never pruned for space');
});

test('the reducer is deterministic for every permutation of the same events', () => {
  const started = event('started', {}, 'app', 1000);
  const progress = event('progress', {offset: 700}, 'app', 1200);
  const cancel = event('cancelled', {offset: 700}, 'notification', 1300);
  const complete = event('completed', {offset: 1000}, 'system', 1400);
  const outcomes = new Set();
  const permutations = [
    [progress, cancel, complete],
    [cancel, progress, complete],
    [complete, progress, cancel],
    [progress, complete, cancel],
    [complete, cancel, progress],
  ];
  for (const order of permutations) {
    const [row] = A.reduceActivityAll([A.reduceActivity(undefined, started)], order);
    outcomes.add(JSON.stringify({state: row.state, terminalAt: row.terminalAt, via: row.cancel?.via, completedAt: row.completedAt ?? null}));
  }
  assert.equal(outcomes.size, 1, 'a cancel at 1300 and a completion at 1400 must always resolve the same way');
  const settled = JSON.parse([...outcomes][0]);
  assert.equal(settled.state, 'cancelled');
  assert.equal(settled.terminalAt, 1300, 'the earliest terminal observation is the one that counts');
  assert.equal(settled.via, 'notification', 'the record names where the cancel happened');
  assert.equal(settled.completedAt, null, 'a cancelled attempt never claims a completion time');
});

test('garbage in never escapes as a broken row', () => {
  const row = A.reduceActivity(undefined, {
    type: 'started', at: Number.NaN, origin: 'system',
    entry: {id: '', key: '', attempt: 0, kind: 'nonsense', direction: 'sideways', peer: '', name: '', size: -5, offset: 9, stage: 'flying', state: 'confused', startedAt: Number.NaN, updatedAt: Number.NaN, lastOrigin: 'system'},
  });
  assert.equal(row.size, 0);
  assert.equal(row.offset, 0, 'a negative size cannot carry a positive offset');
  assert.equal(row.attempt, 1);
  assert.equal(row.kind, 'transfer');
  assert.equal(row.direction, 'receive');
  assert.equal(row.state, 'active');
  assert.equal(row.stage, 'transferring');
  assert.ok(row.name.length > 0 && row.peer.length > 0);
  assert.ok(Number.isFinite(row.startedAt) && Number.isFinite(row.updatedAt));
});
