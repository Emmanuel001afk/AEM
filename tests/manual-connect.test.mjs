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

test('the band is measured, and only a real 5 GHz link may say high speed', () => {
  assert.deepEqual(M.readBand(5180, 33), {frequency: 5180, band: '5ghz', needsNewerAndroid: false, highSpeed: true});
  assert.deepEqual(M.readBand(2412, 33), {frequency: 2412, band: '2.4ghz', needsNewerAndroid: false, highSpeed: false});
  // A missing frequency is "unknown", not a guess in either direction.
  assert.deepEqual(M.readBand(0, 33), {frequency: 0, band: 'unknown', needsNewerAndroid: false, highSpeed: false});
  assert.deepEqual(M.readBand(0, 28), {frequency: 0, band: 'unknown', needsNewerAndroid: true, highSpeed: false});
  // getFrequency() is API 29+, so an unreadable band on an older phone is a platform
  // limit, never evidence that the link is slow.
  assert.equal(M.readBand(0, 28).highSpeed, false);
  // Band edges: 4900–5925 is 5 GHz, just outside is not.
  assert.equal(M.readBand(4900, 33).band, '5ghz');
  assert.equal(M.readBand(5925, 33).band, '5ghz');
  assert.equal(M.readBand(4899, 33).band, '2.4ghz');
  assert.equal(M.readBand(5926, 33).band, '2.4ghz');
});

test('the band label promises only what the link delivered', () => {
  assert.match(M.bandLabel(M.readBand(5180, 33)), /5 GHz/);
  const fellBack = M.bandLabel(M.readBand(2412, 33));
  assert.match(fellBack, /2\.4 GHz/);
  assert.doesNotMatch(fellBack, /high speed/);
  // Nothing was requested, so an unreadable band must not imply a fast one.
  const unknown = M.bandLabel(M.readBand(0, 28));
  assert.doesNotMatch(unknown, /high speed|5 GHz/);
  assert.match(unknown, /Android 10\+/);
});

test('the desktop copy of the connect rules is byte-identical', () => {
  const renderer = fs.readFileSync('src/domain/manualConnect.ts', 'utf8');
  const mirror = fs.readFileSync('electron/transfer/manualConnect.ts', 'utf8');
  assert.equal(mirror, renderer);
});
