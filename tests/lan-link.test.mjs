import test from 'node:test';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
const require = createRequire(import.meta.url);
const G = require('../dist-electron/transfer/lanLink.js');

// The LAN path exists because Wi-Fi Direct was the wrong default: it needs a private
// group, one owner and a join, all of it ROM-specific. When both phones are already on
// the same Wi-Fi, a plain socket is enough — these rules decide when that is true.

test('only private IPv4 addresses are transfer addresses', () => {
  for (const private_ of ['192.168.1.20', '10.0.0.5', '172.16.4.9', '172.31.255.1']) {
    assert.equal(G.isPrivateIPv4(private_), true, private_);
  }
  for (const other of ['172.15.0.1', '172.32.0.1', '8.8.8.8', '127.0.0.1', '', 'not-an-ip', '192.168.1.300']) {
    assert.equal(G.isPrivateIPv4(other), false, other);
  }
  // 169.254.x.x is what Android assigns when DHCP never answered.
  assert.equal(G.isSelfAssigned('169.254.7.7'), true);
  assert.equal(G.isSelfAssigned('192.168.1.4'), false);
});

test('the LAN reading says why an address cannot be used', () => {
  assert.deepEqual(G.readLan('192.168.1.20', true), {address: '192.168.1.20', usable: true, reason: ''});
  assert.equal(G.readLan('192.168.1.20', false).reason, 'no_wifi');
  assert.equal(G.readLan('', true).reason, 'no_address');
  assert.equal(G.readLan('169.254.7.7', true).reason, 'self_assigned');
  assert.equal(G.readLan('8.8.8.8', true).reason, 'not_private');
  // A public address must never be presented as usable, even though "usable" only
  // decides what we print: the transfer never dials outside a private network.
  assert.equal(G.readLan('8.8.8.8', true).usable, false);
});

test('readiness always names the missing step, never a bare "listening"', () => {
  const ready = G.lanReadiness(G.readLan('192.168.1.20', true), true);
  assert.equal(ready.ready, true);
  assert.match(ready.headline, /Reachable on this Wi-Fi/);
  assert.match(ready.detail, /192\.168\.1\.20:38178/);

  const noWifi = G.lanReadiness(G.readLan('', false), true);
  assert.equal(noWifi.ready, false);
  assert.match(noWifi.headline, /Not on Wi-Fi/);

  const selfAssigned = G.lanReadiness(G.readLan('169.254.7.7', true), true);
  assert.equal(selfAssigned.ready, false);
  assert.match(selfAssigned.detail, /no other device can reach/);

  const closed = G.lanReadiness(G.readLan('192.168.1.20', true), false);
  assert.equal(closed.ready, false);
  assert.match(closed.headline, /not open/);

  const publicAddress = G.lanReadiness(G.readLan('8.8.8.8', true), true);
  assert.equal(publicAddress.ready, false);
  assert.match(publicAddress.headline, /private network/);
});

test('the simple path is tried first when it can work', () => {
  const onWifi = G.readLan('192.168.1.20', true);
  assert.deepEqual(G.routeOrder(onWifi, false), ['lan', 'wifi-direct']);
  // No usable Wi-Fi address: do not pretend, go straight to Wi-Fi Direct.
  assert.deepEqual(G.routeOrder(G.readLan('', true), false), ['wifi-direct']);
  assert.deepEqual(G.routeOrder(G.readLan('169.254.7.7', true), false), ['wifi-direct']);
  // The user asked for the private link; honour it but keep LAN as the fallback.
  assert.deepEqual(G.routeOrder(onWifi, true), ['wifi-direct', 'lan']);
});

test('a same-subnet guess is a hint, never a promise', () => {
  assert.equal(G.sameSubnet('192.168.1.20', '192.168.1.31'), true);
  assert.equal(G.sameSubnet('192.168.1.20', '192.168.2.31'), false);
  // A hotspot and its client are on the same subnet even though neither knows the other.
  assert.equal(G.sameSubnet('192.168.43.1', '192.168.43.7'), true);
  assert.equal(G.sameSubnet('8.8.8.8', '8.8.8.8'), false, 'public addresses are never "same subnet" for us');
});

test('a LAN failure says which side has to act', () => {
  assert.match(G.lanFallbackNote('refused'), /Receive/);
  assert.match(G.lanFallbackNote('timeout'), /same network/);
  assert.match(G.lanFallbackNote('wrong_network'), /Join the same Wi-Fi/);
  for (const reason of ['refused', 'timeout', 'wrong_network']) {
    assert.doesNotMatch(G.lanFallbackNote(reason), /move closer|too far/i);
  }
});

test('a LAN join code is only produced for a reachable address', () => {
  assert.equal(G.lanJoinCode('192.168.1.20', 'k7m2q'), '192.168.1.20 K7M2Q');
  assert.equal(G.lanJoinCode('', 'K7M2Q'), '');
  assert.equal(G.lanJoinCode('169.254.7.7', 'K7M2Q'), '');
  assert.equal(G.lanJoinCode('192.168.1.20', 'K7'), '');
  assert.equal(G.LAN_PORT, 38178);
  assert.equal(G.LAN_SERVICE_TYPE, '_aemlan._tcp');
});

// The LAN receiver used to hash only the bytes that arrived in a given attempt, and
// the sender hashed only the tail it sent, so the digest described `bytes[offset:]`
// rather than the file: a truncated or corrupted `.part` still "verified". These
// rules are the pure half of the fix — the Java half is pinned by
// scripts/verify-build.mjs and scripts/check-native-java.py.
test('the LAN protocol moved to 2 because the wire format changed', () => {
  assert.equal(G.LAN_PROTOCOL, 2, 'whole-file verification + relative paths need a new protocol number');
});

test('a received relative path keeps its folders but cannot escape the transfer folder', () => {
  // A folder send must keep its structure, or two `photo.jpg` files collide.
  assert.equal(G.safeRelativePath('sub/dir/file.txt'), 'sub/dir/file.txt');
  assert.equal(G.safeRelativePath('a\\b\\c.txt'), 'a/b/c.txt');
  // Traversal, absolute paths and empty segments can never reach the parent directory.
  assert.equal(G.safeRelativePath('../../etc/passwd'), 'etc/passwd');
  assert.equal(G.safeRelativePath('/abs//x/../y.txt'), 'abs/x/y.txt');
  for (const hostile of ['..', '../..', '/', '', '   ', null, undefined]) {
    assert.equal(G.safeRelativePath(hostile), '', `"${hostile}" must be refused, not guessed`);
  }
  // Windows-reserved characters are neutralised rather than written to disk.
  assert.equal(G.safeRelativePath('bad:name?.txt'), 'bad_name_.txt');
  assert.ok(G.safeRelativePath('x'.repeat(400)).length <= 120);
});
