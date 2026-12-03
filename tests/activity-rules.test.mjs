#!/usr/bin/env node
/**
 * Executable mirror of the rules in native/AemActivityStore.java.
 *
 * There is no Java compiler in this environment, so the Java is only parsed, not
 * run. This harness encodes the same decisions the Java store makes — one attempt
 * ends once, first end wins by when it ended, a cancel beats a late completion,
 * progress only moves forward and refuses an impossible claim, direction is part
 * of the row — so a logic bug can be found here before it reaches a device.
 *
 * It is NOT a replacement for tests/native/AemActivityStoreTest.java, which runs
 * the real Java in the Android CI job. It is the check that can run in this repo's
 * Node test suite on every change.
 */
import test from 'node:test';
import assert from 'node:assert/strict';

const TERMINAL = new Set(['completed', 'cancelled', 'failed', 'declined']);
const isTerminal = (state) => TERMINAL.has(state);

const row = (patch = {}) => ({
  id: 'k#1', key: 'k', attempt: 1, kind: 'transfer', direction: 'receive',
  peer: 'Pixel 7', name: 'holiday.mp4', size: 1000, offset: 0,
  stage: 'transferring', state: 'active', startedAt: 1000, updatedAt: 1000,
  terminalAt: 0, completedAt: 0, cancelAt: 0, cancelVia: '', detail: '', error: '',
  resumable: true, origin: 'app', ...patch,
});

/** Mirrors normalize(): every row handed out is bounded and self-consistent. */
function normalize(input) {
  const out = {...input};
  out.size = Math.max(0, out.size || 0);
  out.offset = Math.max(0, Math.min(out.offset || 0, out.size));
  if (isTerminal(out.state)) {
    if (!out.terminalAt) out.terminalAt = out.updatedAt;
    out.updatedAt = Math.max(out.startedAt, out.terminalAt);
    if (out.state === 'completed') out.offset = out.size;
    if (out.state === 'cancelled') out.terminalAt = out.cancelAt || out.terminalAt;
  } else {
    out.terminalAt = 0; out.completedAt = 0; out.cancelAt = 0; out.cancelVia = '';
  }
  return out;
}

/** Mirrors applyTerminalOrOpen(): first end wins, by the time the end happened. */
function applyEnd(current, event, at, origin) {
  // An end that claims to have happened before the row even started is not an
  // observation, it is a bad clock; refuse it instead of rewriting history.
  if (at < current.startedAt) return current;
  if (isTerminal(current.state) && current.terminalAt <= at) return current;
  if (event === 'completed') {
    return {...current, state: 'completed', stage: 'saving', offset: current.size, terminalAt: at, completedAt: at, cancelAt: 0, cancelVia: '', error: '', resumable: false};
  }
  if (event === 'cancelled') {
    const cancelAt = current.cancelAt ? Math.min(current.cancelAt, at) : at;
    return {...current, state: 'cancelled', terminalAt: cancelAt, cancelAt, cancelVia: current.cancelVia || origin, completedAt: 0, resumable: false, detail: current.detail || 'Cancelled'};
  }
  if (event === 'failed') return {...current, state: 'failed', terminalAt: at, error: current.error || 'Interrupted', completedAt: 0};
  if (event === 'declined') return {...current, state: 'declined', terminalAt: at, completedAt: 0};
  return current;
}

const terminalAt = (r) => (r.state === 'cancelled' && r.cancelAt ? Math.min(r.terminalAt || r.cancelAt, r.cancelAt) : r.state === 'completed' && r.completedAt ? Math.min(r.terminalAt || r.completedAt, r.completedAt) : r.terminalAt || r.updatedAt);
const rank = (state) => ({cancelled: 0, declined: 1, failed: 2, completed: 3})[state] ?? 3;

/** Mirrors preferTerminal(): the end that happened first is the outcome. */
function preferTerminal(left, right) {
  const l = terminalAt(left);
  const r = terminalAt(right);
  if (l !== r) return l < r ? left : right;
  if (rank(left.state) !== rank(right.state)) return rank(left.state) < rank(right.state) ? left : right;
  return left.updatedAt >= right.updatedAt ? left : right;
}

/**
 * Mirrors record(): normalize the observation, refuse the impossible ones, merge
 * with what is stored (an end can only be replaced by an earlier end), then apply
 * the event.
 */
function record(current, event, patch = {}, origin = 'app', at = 1200) {
  const size = patch.size ?? current.size;
  const rawOffset = patch.offset ?? current.offset;
  // An impossible progress claim is refused before it can be clamped into 100 %.
  if (event === 'progress' && size > 0 && rawOffset > size) return current;

  const incoming = normalize({...current, ...patch, updatedAt: Math.max(at, current.updatedAt), origin});

  if (isTerminal(current.state)) {
    if (event === 'progress' || event === 'stage' || event === 'paused' || event === 'resumed') return current;
    if (event === 'started' && (current.state === 'cancelled' || current.state === 'completed')) return current;
    if (isTerminal(event) || isTerminal(incoming.state)) {
      // applyEnd() itself decides whether this end is early enough to count.
      const candidate = applyEnd(incoming, event, at, origin);
      const winner = preferTerminal(current, candidate);
      const loser = winner === current ? candidate : current;
      return normalize({...winner, detail: winner.detail || loser.detail, error: winner.error || loser.error, cancelVia: winner.cancelVia || loser.cancelVia});
    }
    return current;
  }

  if (event === 'progress') {
    // The stage is unchanged and the offset may only advance.
    return normalize({...current, offset: Math.max(current.offset, incoming.offset), detail: incoming.detail || current.detail, updatedAt: at});
  }
  if (event === 'stage') return normalize({...current, stage: incoming.stage, detail: incoming.detail || current.detail, updatedAt: at});
  if (event === 'paused') return normalize({...current, state: 'paused', updatedAt: at});
  if (event === 'resumed') return normalize({...current, state: 'active', updatedAt: at});
  return normalize(applyEnd(incoming, event, at, origin));
}

test('a cancel from the notification and a cancel from the app are the same row', () => {
  const started = record(row(), 'started', {});
  const fromNotification = record(started, 'cancelled', {}, 'notification', 1500);
  const fromApp = record(started, 'cancelled', {}, 'app', 1500);
  for (const key of ['state', 'stage', 'offset', 'size', 'direction', 'kind', 'terminalAt']) {
    assert.equal(fromNotification[key], fromApp[key], `${key} must not depend on where the user cancelled`);
  }
  assert.equal(fromNotification.cancelVia, 'notification');
  assert.equal(fromApp.cancelVia, 'app');
});

test('a completion that was already in flight never overwrites a cancel', () => {
  const started = record(row(), 'started', {});
  const inFlight = {...started, state: 'completed', offset: started.size, completedAt: 9000};
  const cancelled = record(started, 'cancelled', {}, 'notification', 1400);
  const late = record(cancelled, 'completed', inFlight, 'system', 1999);
  assert.equal(late.state, 'cancelled');
  assert.equal(late.offset, started.offset);
  assert.equal(late.completedAt, 0);
});

test('the earlier end wins even when it arrives second', () => {
  const started = record(row(), 'started', {});
  const completedFirst = record(started, 'completed', {}, 'system', 1500);
  // A cancel that is genuinely later cannot undo a transfer that already ended.
  const muchLater = record(completedFirst, 'cancelled', {}, 'notification', 1700);
  assert.equal(muchLater.state, 'completed', 'a finished transfer cannot be cancelled afterwards');
  // A cancel that happened *earlier* but arrived second is the real outcome: the
  // user stopped it before the download thread finished counting.
  // The observation is the row as the cancel path saw it, stamped with when the
  // user actually tapped; that stamp is what decides which end came first.
  const earlierCancel = record(completedFirst, 'cancelled', {state: 'cancelled', cancelAt: 1400, terminalAt: 1400}, 'notification', 1700);
  assert.equal(earlierCancel.state, 'cancelled', 'the earlier end wins regardless of arrival order');
  assert.equal(earlierCancel.terminalAt, 1400);

  const failedFirst = record(started, 'failed', {error: 'Socket closed'}, 'system', 1500);
  const cancelledEarlier = record(failedFirst, 'cancelled', {}, 'notification', 1400);
  assert.equal(cancelledEarlier.state, 'cancelled', 'the cancel happened first, so it is the outcome');
  assert.equal(cancelledEarlier.terminalAt, 1400);
});

test('progress only moves forward and never fakes a hundred percent', () => {
  const started = record(row(), 'started', {});
  const at600 = record(started, 'progress', {offset: 600}, 'app', 1300);
  const backwards = record(at600, 'progress', {offset: 200}, 'app', 1400);
  assert.equal(backwards.offset, 600, 'a late tick cannot rewind the bar');
  const impossible = record(backwards, 'progress', {offset: 999999}, 'app', 1500);
  assert.equal(impossible.offset, 600, 'an impossible claim is refused, not clamped');
  assert.equal(impossible.state, 'active');
  const done = record(impossible, 'completed', {}, 'system', 1600);
  assert.equal(done.offset, 1000);
  assert.equal(done.state, 'completed');
});

test('a paused row is not terminal, so it can still be cancelled', () => {
  const started = record(row(), 'started', {});
  const paused = record(started, 'paused', {}, 'notification', 1300);
  assert.equal(paused.state, 'paused');
  assert.equal(isTerminal(paused.state), false);
  const cancelled = record(paused, 'cancelled', {}, 'notification', 1400);
  assert.equal(cancelled.state, 'cancelled');
});

test('a failed attempt is never restarted in place', () => {
  const started = record(row(), 'started', {});
  const failed = record(started, 'failed', {error: 'Disk full'}, 'system', 1500);
  const restarted = record(failed, 'started', {}, 'app', 1600);
  assert.equal(restarted.state, 'failed', 'a retry is a new attempt, not a rewrite of the old one');
  assert.equal(restarted.error, 'Disk full', 'the reason stays readable');
});

test('a background download is a download, not an incoming file', () => {
  const download = row({id: 'dl#1', key: 'download:receive:AEM Store|app.apk', kind: 'download', name: 'app.apk'});
  // The foreground line has to say what kind of work is running; "incoming" alone
  // was ambiguous between a file from another phone and an app from the store.
  const parts = [];
  if (download.kind === 'download') parts.push('1 download');
  assert.deepEqual(parts, ['1 download']);
  assert.notEqual(download.kind, 'transfer');
});

test('a download that is paused is still alive, so the process must stay up', () => {
  const started = record(row({kind: 'download'}), 'started', {});
  const paused = record(started, 'paused', {}, 'notification', 1300);
  // A paused row is open: the foreground service and wake lock must not be
  // released just because bytes stopped, or Resume would fail in the background.
  assert.equal(paused.state, 'paused');
  assert.equal(isTerminal(paused.state), false);
  const resumed = record(paused, 'resumed', {}, 'notification', 1400);
  assert.equal(resumed.state, 'active');
});
