import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import {createRequire} from 'node:module';
const require = createRequire(import.meta.url);
const L = require('../dist-electron/transfer/linkFailure.js');

/** Why the transfer looked device-selective: the sender refused to run unless the
 * receiver won the group-owner negotiation. These tests pin the symmetric link,
 * and the failure wording that no longer blames distance for a role change. */

const group = (patch = {}) => ({formed: true, isGroupOwner: false, groupOwnerAddress: '192.168.49.1', ...patch});

test('a sender that lost the negotiation dials the owner', () => {
  assert.deepEqual(L.planGroupAction('send', group({isGroupOwner: false}), {wantsOwner: false}),
    {kind: 'dial', address: '192.168.49.1'});
});

test('a sender that won the negotiation renegotiates instead of failing outright', () => {
  // This is the case that used to stop the transfer with "role mismatch" on the
  // first callback. Protocol 6 cannot send from the serving side, so AEM asks
  // Android for the client role again before giving up.
  assert.deepEqual(L.planGroupAction('send', group({isGroupOwner: true, groupOwnerAddress: '192.168.49.1'}), {wantsOwner: false, sameOwnerReports: 0}),
    {kind: 'renegotiate', reason: 'sender_was_owner'});
});

test('a receiver that owns the group listens, and one that does not is told to re-take it', () => {
  assert.deepEqual(L.planGroupAction('receive', group({isGroupOwner: true}), {wantsOwner: true}),
    {kind: 'listen', address: '192.168.49.1'});
  assert.deepEqual(L.planGroupAction('receive', group({isGroupOwner: false}), {wantsOwner: true}),
    {kind: 'become_owner', reason: 'role_mismatch'});
});

test('a formed group without an address is re-checked, never treated as a failure', () => {
  for (const intent of ['send', 'receive']) {
    for (const address of [null, '', '0.0.0.0']) {
      assert.deepEqual(L.planGroupAction(intent, group({groupOwnerAddress: address}), {wantsOwner: false}),
        {kind: 'recheck', reason: 'address_pending'});
    }
  }
});

test('an unformed group waits instead of showing a role error', () => {
  assert.deepEqual(L.planGroupAction('send', group({formed: false}), {wantsOwner: false}),
    {kind: 'wait', reason: 'no_group'});
});

test('two phones that both insist on owning stop instead of negotiating forever', () => {
  const both = group({isGroupOwner: true});
  assert.equal(L.planGroupAction('send', both, {wantsOwner: false, sameOwnerReports: 0}).kind, 'renegotiate');
  assert.equal(L.planGroupAction('send', both, {wantsOwner: false, sameOwnerReports: 1}).kind, 'renegotiate');
  const exhausted = L.planGroupAction('send', both, {wantsOwner: false, sameOwnerReports: L.NEGOTIATION_BUDGET});
  assert.equal(exhausted.kind, 'become_owner');
  assert.equal(exhausted.reason, 'owner_refused');
});

test('only an accidental sender-owned group is renegotiated', () => {
  const own = group({isGroupOwner: true});
  assert.equal(L.needsRenegotiation('send', own, {wantsOwner: false}), true);
  // Asking to own it and getting it is not a surprise, and a receiver owning its
  // own group is the arrangement protocol 6 is built around.
  assert.equal(L.needsRenegotiation('send', own, {wantsOwner: true}), false);
  assert.equal(L.needsRenegotiation('receive', own, {wantsOwner: false}), false);
  assert.equal(L.needsRenegotiation('send', group({isGroupOwner: false}), {wantsOwner: false}), false);
});

test('failures are named after the stage, not the distance between phones', () => {
  const mismatch = L.failureAdvice('role_mismatch');
  assert.equal(mismatch.retry, true);
  assert.equal(mismatch.resetLink, false);
  assert.ok(!/closer|distance|move/i.test(mismatch.detail), 'a role change must not be explained as distance');

  const timeout = L.failureAdvice('timeout');
  assert.equal(timeout.resetLink, true, 'a silent link needs rebuilding');
  assert.ok(/receiving/i.test(timeout.detail));

  const decline = L.failureAdvice('declined');
  assert.equal(decline.retry, false, 'a decline is final');

  const port = L.failureAdvice('port_busy');
  assert.equal(port.title.toLowerCase().includes('port'), true);
  for (const stage of ['no_group', 'role_mismatch', 'address_missing', 'refused', 'timeout', 'unreachable', 'port_busy', 'declined', 'cancelled', 'protocol', 'storage', 'unknown']) {
    assert.equal(L.failureAdvice(stage).stage, stage);
  }
});

test('thrown errors are sorted into the right stage', () => {
  const error = (name, message) => Object.assign(new Error(message), {name});
  assert.equal(L.classifyFailure(error('ConnectException', 'Connection refused')), 'refused');
  assert.equal(L.classifyFailure(error('SocketTimeoutException', 'Read timed out')), 'timeout');
  assert.equal(L.classifyFailure(error('IOException', 'The other phone declined this transfer.')), 'declined');
  assert.equal(L.classifyFailure(error('FatalTransferException', 'x')), 'declined');
  assert.equal(L.classifyFailure(error('IOException', 'The transfer was stopped.')), 'cancelled');
  assert.equal(L.classifyFailure(error('IOException', 'Different AEM version (5).')), 'protocol');
  assert.equal(L.classifyFailure(error('IOException', 'ENOSPC: no space left')), 'storage');
  assert.equal(L.classifyFailure(error('BindException', 'EADDRINUSE (Address already in use)')), 'port_busy');
  assert.equal(L.classifyFailure(error('IOException', 'Network is unreachable')), 'unreachable');
  assert.equal(L.classifyFailure(error('IOException', 'something odd')), 'unknown');
});

test('only actionable reasons are surfaced as failures', () => {
  assert.equal(L.isActionable('group_ok'), true);
  assert.equal(L.isActionable('address_pending'), true);
  assert.equal(L.isActionable('heartbeat'), false);
});

test('the desktop copy of the link rules is byte-identical', () => {
  const renderer = fs.readFileSync('src/domain/linkFailure.ts', 'utf8');
  const mirror = fs.readFileSync('electron/transfer/linkFailure.ts', 'utf8');
  assert.equal(mirror, renderer, 'electron/transfer/linkFailure.ts must be a byte-identical copy of src/domain/linkFailure.ts');
});
