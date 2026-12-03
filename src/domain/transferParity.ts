/**
 * Reliability checklist for a nearby-device transfer, and how AEM scores on it.
 *
 * This exists because "is our transfer as reliable as Xender?" is a question that
 * deserves evidence rather than an opinion. Each item below is something users
 * actually hit with transfer apps — Xender, SHAREit, LocalSend all have a public
 * trail of these failures (screen-off kills, no resume after a drop, one sender at
 * a time, "cannot find the phone" with no fallback pairing) — and each item says
 * what AEM does, in one of three honest states:
 *
 *  - covered: implemented here, and pinned by a test or a build check;
 *  - partial: implemented with a real, stated limitation;
 *  - missing: not implemented.
 *
 * `tests/transfer-parity.test.mjs` asserts that "covered" entries stay implemented
 * by looking for their evidence in the native sources, so this table cannot rot.
 */

export type Coverage = 'covered' | 'partial' | 'missing';

export type Area =
  | 'discovery'
  | 'link'
  | 'transfer'
  | 'interruption'
  | 'background'
  | 'throughput'
  | 'consent';

export interface Requirement {
  id: string;
  area: Area;
  /** What a user needs, phrased as the failure they would notice. */
  need: string;
  coverage: Coverage;
  /** What AEM actually does, and the limit if there is one. */
  behaviour: string;
  /** Token(s) that must exist in the native sources; first match wins. */
  evidence: string[];
  /** Source files the evidence is looked for in (relative to the repo root). */
  where: string[];
}

export const REQUIREMENTS: Requirement[] = [
  {
    id: 'find-receiver',
    area: 'discovery',
    need: 'The sender finds the receiving phone without a fallback that assumes identical ROMs',
    coverage: 'covered',
    behaviour:
      'DNS-SD service discovery plus a legacy Wi-Fi Direct peer fallback; discovery is re-requested every ~2.8 s and the peer list is kept when TXT records are slow.',
    evidence: ['_aemtransfer._tcp', 'scheduleDiscoveryLoop', 'WIFI_P2P_PEERS_CHANGED_ACTION'],
    where: ['native/AemTransferActivity.java'],
  },
  {
    id: 'manual-fallback',
    area: 'discovery',
    need: 'When discovery fails, the user can still connect without scanning again',
    coverage: 'partial',
    behaviour:
      'A receiving phone shows a five-character code (its live session token) and a "Reachable at" line; a listed phone whose AEM record never arrived offers "Use code" instead of a disabled Send button, and a typed code replaces the missing token. What a code cannot do is route around Wi-Fi Direct: a phone that has not joined the receiver’s group cannot reach its address at all, so there is still no fallback for two phones whose Wi-Fi Direct never forms a group.',
    evidence: ['ShortCode.valid', 'connectWithCode', 'codePeer', 'receiverCode()'],
    where: ['native/AemTransferActivity.java'],
  },
  {
    id: 'group-role',
    area: 'link',
    need: 'Either phone may end up hosting the link',
    coverage: 'covered',
    behaviour:
      'A sender that Android makes the group owner renegotiates twice instead of failing, a missing owner address is re-requested, and a receiver accepts even when the sender owns the group.',
    evidence: ['MAX_GROUP_RENEGOTIATIONS', 'renegotiateAsClient', 'receiver_accepted_as_client'],
    where: ['native/AemTransferActivity.java'],
  },
  {
    id: 'resume-after-drop',
    area: 'interruption',
    need: 'A dropped link resumes instead of restarting the file',
    coverage: 'covered',
    behaviour:
      'The sender retries with the same transfer id; the receiver answers with committed offsets and the sender continues from them. A link blip gets two extra attempts so it does not spend the budget meant for a broken transfer.',
    evidence: ['sender_resumable_retry', 'MAX_RESUMABLE_BLIPS', 'offsets[index] = in.readLong()'],
    where: ['native/AemTransferActivity.java'],
  },
  {
    id: 'receiver-retry',
    area: 'interruption',
    need: 'The receiving side can recover without restarting the whole flow',
    coverage: 'covered',
    behaviour:
      'While listening, the receive screen offers "Re-offer to phones" (rotates the token and re-advertises, so a stale code is replaced) and "Rebind receiver" (recreates the server socket if the port was lost). Committed bytes are kept, so the next sender resumes.',
    evidence: ['addReceiverRecovery', 'receiver_reoffered', 'receiver_rebound'],
    where: ['native/AemTransferActivity.java'],
  },
  {
    id: 'screen-on',
    area: 'interruption',
    need: 'A transfer survives the screen turning off',
    coverage: 'covered',
    behaviour:
      'The screen is kept awake for the duration of a send (FLAG_KEEP_SCREEN_ON), the receiving session runs in a data-sync foreground service, and the service is refreshed from the shared row so the OS does not freeze the process.',
    evidence: ['FLAG_KEEP_SCREEN_ON', 'startForeground'],
    where: ['native/AemTransferActivity.java', 'native/AemTransferService.java'],
  },
  {
    id: 'screen-off-receive',
    area: 'interruption',
    need: 'A receive survives the screen turning off',
    coverage: 'covered',
    behaviour:
      'The screen is held awake for the duration of an inbound transfer as well as a send, and the receive session itself runs in a data-sync foreground service so the process survives the screen turning off.',
    evidence: ['FLAG_KEEP_SCREEN_ON'],
    where: ['native/AemTransferActivity.java'],
  },
  {
    id: 'background-download',
    area: 'background',
    need: 'An app download keeps running when AEM is not in front',
    coverage: 'covered',
    behaviour:
      'A data-sync foreground service starts before the first byte, a partial wake lock is held for the download and released on every exit path, and an honest warning is shown if Android refuses the service.',
    evidence: ['ensureBackgroundWork', 'PARTIAL_WAKE_LOCK', 'downloadWarning'],
    where: ['native/AemInstallerPlugin.java'],
  },
  {
    id: 'speed-eta',
    area: 'throughput',
    need: 'Progress shows speed and time remaining, not just a bar',
    coverage: 'covered',
    behaviour:
      'A smoothed byte rate is shown for both send and receive; the shared row carries percent, bytes and stage so the notification and the app agree.',
    evidence: ['SpeedMeter', 'MB/s'],
    where: ['native/AemTransferActivity.java'],
  },
  {
    id: 'five-ghz',
    area: 'throughput',
    need: 'The link uses the faster 5 GHz band when both phones support it',
    coverage: 'partial',
    behaviour:
      'AEM cannot ask Android for a band: WifiP2pConfig exposes no public band control (groupOwnerBand is a hidden field, and a groupOperatingFrequency field does not exist), so Xender-style "high speed mode" is not reachable through the public API. What AEM does is measure: the band is read from the real group on API 29+, the screen reports 5 GHz or 2.4 GHz, and it never says "high speed" for a link it has not seen on 5 GHz. Older phones report that the band is only visible on Android 10+.',
    evidence: ['readGroupBand', 'bandSuffix', 'group_band'],
    where: ['native/AemTransferActivity.java'],
  },
  {
    id: 'large-batches',
    area: 'throughput',
    need: 'A batch of many files does not crash or stall',
    coverage: 'partial',
    behaviour:
      'Up to 2000 items per transfer with bounded names and sizes, streamed item by item with a per-file row and per-file resume. There is still no published evidence of a 500-small-file or 10 GB run on hardware, so this stays partial until someone measures it.',
    evidence: ['itemCount', '2000'],
    where: ['native/AemTransferActivity.java'],
  },
  {
    id: 'concurrent-senders',
    area: 'throughput',
    need: 'More than one phone can send at the same time',
    coverage: 'covered',
    behaviour:
      'Up to four phones may send at once, each with its own slot, row and socket; the accept dialog is serialized so two prompts cannot stack.',
    evidence: ['MAX_INBOUND_SENDERS', 'acquireInboundSlot', 'inboundSenders'],
    where: ['native/AemTransferActivity.java'],
  },
  {
    id: 'consent',
    area: 'consent',
    need: 'Nothing is received without the receiver accepting it, and the claim is bounded',
    coverage: 'covered',
    behaviour:
      'A session token is required and only advertised while receiving, the receiver accepts per transfer, paths are sanitised, and every file is SHA-256 verified before it is moved into place.',
    evidence: ['receiverToken', 'sanitize', 'SHA-256'],
    where: ['native/AemTransferActivity.java'],
  },
  {
    id: 'honest-failures',
    area: 'consent',
    need: 'A failure names the stage and the next action instead of blaming distance',
    coverage: 'covered',
    behaviour:
      'Refused / timeout / link dropped / port busy / storage / declined each get their own sentence and action, and the reason is logged for a bug report.',
    evidence: ['linkFailureText', 'p2p_group_info'],
    where: ['native/AemTransferActivity.java'],
  },
];

export interface Score {
  covered: number;
  partial: number;
  missing: number;
  total: number;
  /** Weighted reliability: covered counts 1, partial 0.5. */
  score: number;
}

/** The score, so a regression in coverage is visible as a number that moved. */
export function scoreCoverage(requirements: Requirement[] = REQUIREMENTS): Score {
  let covered = 0;
  let partial = 0;
  let missing = 0;
  for (const requirement of requirements) {
    if (requirement.coverage === 'covered') covered++;
    else if (requirement.coverage === 'partial') partial++;
    else missing++;
  }
  const total = requirements.length;
  return {
    covered,
    partial,
    missing,
    total,
    score: total === 0 ? 0 : Math.round(((covered + partial * 0.5) / total) * 100) / 100,
  };
}

/** The gaps worth fixing next, most consequential first. */
export function openGaps(requirements: Requirement[] = REQUIREMENTS): Requirement[] {
  const weight = (r: Requirement) => (r.coverage === 'missing' ? 0 : 1);
  return requirements
    .filter((r) => r.coverage !== 'covered')
    .sort((a, b) => weight(a) - weight(b) || a.id.localeCompare(b.id));
}
