import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import {createRequire} from 'node:module';
const require = createRequire(import.meta.url);
const A = require('../dist-electron/notifications/activity.js');

/** The in-app list is the same rows the notification shade shows. These tests pin the
 * organisation rules — grouping, ordering, what "clear" may delete — and the direction
 * wording, because that is what tells a person whether a file is coming or going. */

const row = (patch = {}) => ({
  id: 'download:com.example#1',
  key: 'download:com.example',
  attempt: 1,
  kind: 'download',
  direction: 'receive',
  peer: '',
  name: 'example.apk',
  size: 1000,
  offset: 0,
  stage: 'transferring',
  state: 'active',
  startedAt: 1000,
  updatedAt: 1000,
  ...patch,
});

test('direction is read from the row, never guessed from the stage', () => {
  assert.equal(A.directionLabel(row({direction: 'send'})), 'Outgoing');
  assert.equal(A.directionLabel(row({direction: 'receive'})), 'Incoming');
  // An upload that has finished is still an upload.
  assert.equal(A.directionLabel(row({direction: 'send', state: 'completed', stage: 'saving'})), 'Outgoing');
  assert.equal(A.activityTitle(row({direction: 'send'})), 'Sending');
  assert.equal(A.activityTitle(row({direction: 'receive'})), 'Receiving');
});

test('a cancelled row is never clearable while another copy still runs', () => {
  const cancelled = row({state: 'cancelled', terminalAt: 1200});
  const live = row({id: 'download:com.example#2', state: 'active'});
  assert.deepEqual(A.clearableIds([cancelled, live]), [cancelled.id]);
  assert.equal(A.canRemove(live), false);
  assert.equal(A.canRemove(cancelled), true);
  assert.deepEqual(A.rowAction(live), {action: 'cancel', label: 'Cancel'});
  assert.deepEqual(A.rowAction(cancelled), {action: 'remove', label: 'Remove from list'});
});

test('a late progress event cannot resurrect a cancelled row in the list', () => {
  const cancelled = row({state: 'cancelled', terminalAt: 1200});
  const late = row({state: 'active', updatedAt: 1300});
  const merged = A.dedupe([cancelled, late]);
  assert.equal(merged.length, 1);
  assert.equal(merged[0].state, 'cancelled');
});

test('live work is grouped above finished work and is never offered for clearing', () => {
  const groups = A.groupActivity([
    row({id: 'a', state: 'completed', terminalAt: 900}),
    row({id: 'b', state: 'active', updatedAt: 1000}),
    row({id: 'c', state: 'failed', terminalAt: 1100}),
  ]);
  assert.deepEqual(groups.map((g) => g.key), ['now', 'failed', 'finished']);
  assert.deepEqual(groups[0].clearableIds, []);
  assert.deepEqual(groups[1].clearableIds, ['c']);
  assert.deepEqual(groups[2].clearableIds, ['a']);
  // Failed work needs a decision, so it outranks plain completions.
  assert.equal(groups[1].rows[0].id, 'c');
});

test('the empty list still explains that nothing is transferring', () => {
  const groups = A.groupActivity([]);
  assert.equal(groups.length, 1);
  assert.equal(groups[0].key, 'now');
  assert.equal(groups[0].subtitle, 'Nothing is transferring');
  assert.deepEqual(groups[0].rows, []);
});

test('rows about the same peer are grouped together, newest group first', () => {
  const groups = A.groupRows([
    row({id: 't1', key: 'transfer:receive:laptop|a.mp4', kind: 'transfer', peer: 'laptop', direction: 'receive', updatedAt: 1000}),
    row({id: 't2', key: 'transfer:receive:laptop|b.mp4', kind: 'transfer', peer: 'laptop', direction: 'receive', updatedAt: 1200}),
    row({id: 'd1', kind: 'download', updatedAt: 1100, peer: ''}),
  ]);
  assert.equal(groups.length, 2);
  assert.equal(groups[0].title, 'Files with laptop');
  assert.deepEqual(groups[0].rows.map((r) => r.id), ['t2', 't1']);
  assert.equal(groups[1].title, 'App downloads');
});

test('progress wording never shows a fake percentage for an unknown size', () => {
  assert.equal(A.activityDetail(row({size: 0, offset: 0})), 'From a nearby device');
  assert.equal(A.activityDetail(row({size: 0, offset: 0, direction: 'send'})), 'To a nearby device');
  assert.equal(A.activityDetail(row({size: 2048, offset: 1024})), '1 KB of 2 KB');
  assert.equal(A.formatBytes(0), '');
  assert.equal(A.formatBytes(1536), '1.5 KB');
  assert.equal(A.formatBytes(1024 * 1024 * 5), '5 MB');
});

test('a cancel explains itself before a generic stage does', () => {
  assert.equal(A.activityDetail(row({state: 'cancelled', stage: 'transferring', detail: 'Cancelled from the notification'})), 'Cancelled from the notification');
  assert.equal(A.activityDetail(row({state: 'failed', error: 'Signature mismatch'})), 'Signature mismatch');
  assert.equal(A.activityDetail(row({state: 'active', stage: 'verifying'})), 'Checking the package signature');
});

test('the renderer and CI copies of the list rules are identical', () => {
  const renderer = fs.readFileSync('src/services/notifications/activity.ts', 'utf8');
  const mirror = fs.readFileSync('electron/notifications/activity.ts', 'utf8');
  assert.equal(mirror, renderer, 'electron/notifications/activity.ts must be a byte-identical copy of src/services/notifications/activity.ts');
});
