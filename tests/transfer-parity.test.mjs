import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import {createRequire} from 'node:module';
const require = createRequire(import.meta.url);
const P = require('../dist-electron/transfer/transferParity.js');

/** "Is our transfer as reliable as Xender's?" must not be answered from memory.
 * Every item marked `covered` has to still be findable in the native sources, so
 * this table cannot claim a capability the code no longer has. */

test('every covered requirement is actually implemented', () => {
  const cache = new Map();
  const read = (file) => {
    if (!cache.has(file)) cache.set(file, fs.readFileSync(file, 'utf8'));
    return cache.get(file);
  };
  for (const requirement of P.REQUIREMENTS) {
    if (requirement.coverage !== 'covered') continue;
    assert.ok(requirement.evidence.length > 0, `${requirement.id} claims coverage with no evidence`);
    assert.ok(requirement.where.length > 0, `${requirement.id} claims coverage but names no source`);
    const sources = requirement.where.map(read).join('\n');
    const found = requirement.evidence.some((token) => sources.includes(token));
    assert.ok(found, `${requirement.id}: none of ${requirement.evidence.join(', ')} is in ${requirement.where.join(', ')}`);
  }
});

test('a missing capability says what is missing, not that it works', () => {
  for (const requirement of P.REQUIREMENTS.filter((r) => r.coverage === 'missing')) {
    assert.equal(requirement.evidence.length, 0, `${requirement.id} is marked missing but cites evidence`);
    assert.ok(requirement.behaviour.length > 20, `${requirement.id} must explain the gap`);
  }
});

test('every requirement is unique, scored, and phrased as a user need', () => {
  const ids = new Set();
  for (const requirement of P.REQUIREMENTS) {
    assert.equal(ids.has(requirement.id), false, `duplicate requirement id ${requirement.id}`);
    ids.add(requirement.id);
    assert.ok(requirement.need.length > 10, `${requirement.id} needs a user-facing need`);
    assert.ok(['covered', 'partial', 'missing'].includes(requirement.coverage));
  }
  assert.ok(ids.size >= 12);
});

test('the score matches the table and weights partial credit at half', () => {
  const score = P.scoreCoverage();
  assert.equal(score.total, P.REQUIREMENTS.length);
  assert.equal(score.covered + score.partial + score.missing, score.total);
  const expected = Math.round(((score.covered + score.partial * 0.5) / score.total) * 100) / 100;
  assert.equal(score.score, expected);
  // Guard the floor: if a regression drops coverage below this, the audit is out of
  // date and an item that used to work has quietly stopped being covered.
  assert.ok(score.score >= 0.65, `reliability coverage fell to ${score.score}`);
});

test('the open gaps are the ones a user would hit, and none is silently covered', () => {
  const gaps = P.openGaps().map((r) => r.id);
  for (const id of ['manual-fallback', 'five-ghz', 'concurrent-senders', 'receiver-retry']) {
    assert.ok(gaps.includes(id), `${id} is not listed as a gap`);
  }
  // Missing work sorts ahead of partial work.
  const firstPartial = gaps.findIndex((id) => P.REQUIREMENTS.find((r) => r.id === id).coverage === 'partial');
  const lastMissing = gaps.reduce((at, id, index) => (P.REQUIREMENTS.find((r) => r.id === id).coverage === 'missing' ? index : at), -1);
  if (firstPartial >= 0 && lastMissing >= 0) assert.ok(lastMissing < firstPartial);
});

test('the desktop copy of the audit is byte-identical', () => {
  const renderer = fs.readFileSync('src/domain/transferParity.ts', 'utf8');
  const mirror = fs.readFileSync('electron/transfer/transferParity.ts', 'utf8');
  assert.equal(mirror, renderer, 'electron/transfer/transferParity.ts must be a byte-identical copy of src/domain/transferParity.ts');
});
