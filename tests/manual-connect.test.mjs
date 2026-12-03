import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import {createRequire} from 'node:module';
const require = createRequire(import.meta.url);
const M = require('../dist-electron/transfer/manualConnect.js');

/** The two gaps from the reliability audit: connecting without discovery, and the
 * band the group runs on. Both are pure decisions, so both are tested here. */

const token = {address: '192.168.49.1', port: 38177, token: 'abcdefghijklmnop1234', name: 'Pixel 7'};

test('a handoff survives a round trip', () => {
  const parsed = M.parseToken(M.encodeToken(token));
  assert.deepEqual(parsed, {version: 1, ...token});
});

test('a device name with a colon cannot forge a field', () => {
  const encoded = M.encodeToken({...token, name: 'Pixel:7:aem1:1.2.3.4'});
  const parsed = M.parseToken(encoded);
  assert.equal(parsed.address, token.address);
  assert.equal(parsed.token, token.token);
  assert.equal(parsed.name, 'Pixel 7 aem1 1.2.3.4');
});

test('a partial or hostile code is refused, never guessed', () => {
  const good = M.encodeToken(token);
  for (const bad of [
    '',
    'hello',
    'aem1:192.168.49.1:38177:short:name',            // token too short
    'aem1:999.1.1.1:38177:abcdefghijklmnop1234:x',   // impossible address
    'aem1:0.0.0.0:38177:abcdefghijklmnop1234:x',     // broadcast-ish
    'aem1:192.168.49.1:80:abcdefghijklmnop1234:x',   // privileged port
    'aem1:192.168.49.1:38177::name',                 // no token
    'aem2:192.168.49.1:38177:abcdefghijklmnop1234:x',// wrong version
  ]) assert.equal(M.parseToken(bad), null, `accepted ${bad}`);
  // A scanner that prefixes the payload still works.
  assert.ok(M.parseToken(`AEM transfer code: ${good}`));
  assert.ok(M.parseToken(`  ${good}\n`));
});

test('the handoff prefers the group owner address and falls back to the phone address', () => {
  assert.equal(M.handoffAddress('192.168.49.1', '10.0.0.5'), '192.168.49.1');
  assert.equal(M.handoffAddress('0.0.0.0', '10.0.0.5'), '10.0.0.5');
  assert.equal(M.handoffAddress(null, null), '');
  assert.equal(M.handoffAddress('0.0.0.0', '0.0.0.0'), '');
});

test('an unusable code says so instead of dialling something', () => {
  assert.match(M.tokenProblem(null), /not an AEM transfer code/);
  assert.equal(M.tokenProblem({version: 1, ...token}), '');
});

test('5 GHz is requested only where it can actually be requested', () => {
  assert.deepEqual(M.chooseBand(33, true, true), {frequency: 5180, requested: true, reason: 'requested'});
  // Below API 29 the framework has no band preference: do not pretend.
  assert.deepEqual(M.chooseBand(28, true, true), {frequency: 0, requested: false, reason: 'api_too_old'});
  // A 2.4-only radio cannot be talked into 5 GHz.
  assert.deepEqual(M.chooseBand(33, true, false), {frequency: 0, requested: false, reason: 'unsupported'});
  assert.deepEqual(M.chooseBand(33, false, true), {frequency: 0, requested: false, reason: 'unsupported'});
});

test('the band label promises only what the link delivered', () => {
  assert.match(M.bandLabel({frequency: 5180, requested: true, reason: 'requested'}, 5180), /5 GHz/);
  // Asked for 5 GHz, got 2.4: say 2.4, never "high speed".
  const fellBack = M.bandLabel({frequency: 5180, requested: true, reason: 'requested'}, 2412);
  assert.match(fellBack, /2\.4 GHz/);
  assert.doesNotMatch(fellBack, /high speed/);
  assert.match(M.bandLabel({frequency: 0, requested: false, reason: 'api_too_old'}, 0), /Android 10\+/);
});

test('the desktop copy of the connect rules is byte-identical', () => {
  const renderer = fs.readFileSync('src/domain/manualConnect.ts', 'utf8');
  const mirror = fs.readFileSync('electron/transfer/manualConnect.ts', 'utf8');
  assert.equal(mirror, renderer);
});
