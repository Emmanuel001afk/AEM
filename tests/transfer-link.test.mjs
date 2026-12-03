import test from 'node:test';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
const require = createRequire(import.meta.url);
const L = require('../dist-electron/transfer/transferLink.js');

// These rules exist because the transfer failed in the field in three ways that all
// looked identical on screen: "the other phone is listed but sending does nothing",
// "the other phone never even sees mine", and "the code does not work at all".

test('an address that cannot be dialled is named, not printed', () => {
  assert.equal(L.addressProblem('192.168.49.1'), '');
  assert.match(L.addressProblem(''), /has not published an address/);
  assert.match(L.addressProblem('0.0.0.0'), /no address yet/);
  assert.match(L.addressProblem('255.255.255.255'), /broadcast/);
  assert.match(L.addressProblem('192.168.49'), /not an IPv4 address/);
  assert.match(L.addressProblem('192.168.49.300'), /not an IPv4 address/);
  assert.match(L.addressProblem('p2p0'), /not an IPv4 address/);
});

test('a link-local address is never offered as reachable', () => {
  assert.equal(L.isLinkLocal('169.254.10.5'), true);
  assert.equal(L.isLinkLocal('192.168.49.1'), false);
  // The fallback wins when the group address is useless, and nothing is offered when
  // both are: a code with a dead address is worse than no code.
  assert.equal(L.handoffAddress('169.254.10.5', '192.168.49.1'), '192.168.49.1');
  assert.equal(L.handoffAddress('', '169.254.1.1'), '');
  assert.equal(L.handoffAddress('', ''), '');
  assert.match(L.receiverAddressNote('169.254.1.1'), /link-local/);
  assert.match(L.receiverAddressNote(''), /has not published/);
  assert.equal(L.receiverAddressNote('192.168.49.1'), '');
});

test('a code is only dialled directly when the sender is already on that link', () => {
  const token = {address: '192.168.49.1'};
  const onLink = L.planCodeRoute(token, true);
  assert.deepEqual({direct: onLink.direct, needsJoin: onLink.needsJoin}, {direct: true, needsJoin: false});

  // This is the reported failure: both phones look fine, the sender is not on the
  // receiver's group, and the old code dialled the address anyway.
  const offLink = L.planCodeRoute(token, false);
  assert.equal(offLink.direct, false);
  assert.equal(offLink.needsJoin, true);
  assert.match(offLink.note, /join/i);

  const linkLocal = L.planCodeRoute({address: '169.254.1.1'}, true);
  assert.equal(linkLocal.direct, false);
  assert.equal(linkLocal.needsJoin, true);

  const dead = L.planCodeRoute({address: '0.0.0.0'}, true);
  assert.deepEqual({direct: dead.direct, needsJoin: dead.needsJoin}, {direct: false, needsJoin: false});
  assert.match(dead.note, /no address yet/);
});

test('the receiver says what is missing instead of a dead "Listening"', () => {
  const ready = L.receiverReadiness({serverBound: true, receiving: true, address: '192.168.49.1', inGroup: true});
  assert.equal(ready.reachable, true);
  assert.match(ready.headline, /Reachable at 192\.168\.49\.1/);

  // Bound server but no group: this is why one direction "sees" and cannot send.
  const noGroup = L.receiverReadiness({serverBound: true, receiving: true, address: '192.168.49.1', inGroup: false});
  assert.equal(noGroup.reachable, false);
  assert.match(noGroup.headline, /Wi-Fi Direct group/);

  const stopped = L.receiverReadiness({serverBound: true, receiving: false, address: '192.168.49.1', inGroup: true});
  assert.equal(stopped.reachable, false);
  assert.match(stopped.detail, /Start receiving/);

  const closed = L.receiverReadiness({serverBound: false, receiving: true, address: '192.168.49.1', inGroup: true});
  assert.equal(closed.reachable, false);
  assert.match(closed.headline, /not open/);

  const noAddress = L.receiverReadiness({serverBound: true, receiving: true, address: '', inGroup: true});
  assert.equal(noAddress.reachable, false);
  assert.match(noAddress.headline, /No address/);
});

test('a short code is short, forgiving and impossible to confuse', () => {
  assert.equal(L.SHORT_CODE_LENGTH, 5);
  // Crockford alphabet: no I, L, O or U, so nothing reads as a digit.
  for (const banned of ['I', 'L', 'O', 'U']) assert.equal(L.SHORT_CODE_ALPHABET.includes(banned), false);

  assert.equal(L.isValidShortCode('K7M2Q'), true);
  // Lower case, spaces and dashes are what a person types.
  assert.equal(L.isValidShortCode('k7m2q'), true);
  assert.equal(L.isValidShortCode('K7-M2-Q'), true);
  // Reading it back can turn a letter into a digit; accept the digit form.
  assert.equal(L.normaliseCode('K7O2Q'), 'K702Q');
  assert.equal(L.normaliseCode('K7l2Q'), 'K712Q');

  assert.equal(L.isValidShortCode('K7M2'), false);
  assert.equal(L.isValidShortCode('K7M2QX'), false);
  // U is not in the alphabet, but reading one back as V is harmless: normalise first,
  // then judge, so a person who typed U still connects instead of being told "invalid".
  assert.equal(L.normaliseCode('K7M2U'), 'K7M2V');
  assert.equal(L.isValidShortCode('K7M2U'), true);
  assert.equal(L.isValidShortCode(''), false);
  for (const reserved of ['00000', '12345', 'ABCDE']) assert.equal(L.isValidShortCode(reserved), false);
  assert.equal(L.isValidShortCode('00001'), true);

  assert.equal(L.formatCode('k7m2q'), 'K7 M2 Q');
});

test('a code expires instead of being valid for the life of the app', () => {
  const now = 1_700_000_000_000;
  assert.equal(L.codeExpired(now - 1000, now), false);
  assert.equal(L.codeExpired(now - L.CODE_LIFETIME_MS - 1, now), true);
  // A missing issue time is not a fresh code.
  assert.equal(L.codeExpired(0, now), true);
  assert.equal(L.codeExpired(NaN, now), true);
});

test('a failed dial names the stage and the phone that must act', () => {
  const stages = ['no_address', 'not_on_link', 'refused', 'timeout', 'no_server'];
  const seen = new Set();
  for (const stage of stages) {
    const hint = L.dialFailureHint(stage);
    assert.ok(hint.length > 20, `${stage} needs a real sentence`);
    // The old failure text blamed distance for everything; nothing may do that again.
    assert.doesNotMatch(hint, /move closer|too far|out of range/i, stage);
    seen.add(hint);
  }
  assert.equal(seen.size, stages.length, 'each stage needs its own sentence');
  assert.match(L.dialFailureHint('not_on_link'), /Wi-Fi Direct link/);
  assert.match(L.dialFailureHint('refused'), /Receive/);
});
