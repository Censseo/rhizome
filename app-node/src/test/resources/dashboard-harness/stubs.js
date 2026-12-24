/*
 * Stub responses for the four dashboard renders of quickstart §"Verifying the dashboard
 * without a browser" (spec SC-009, FR-019/FR-020). Values are illustrative mainnet-shaped
 * figures; what matters is the SHAPE the handlers see, per contracts/emission-observability.md.
 *
 * Built with post-literal assembly because each variant derives from the base: a
 * self-referencing `const` literal would be a TDZ error under indirect eval.
 */
'use strict';

const FEATURES = { dashboard: true, logStream: false, boxes: false, tokens: false, contracts: false };
const MANIFEST = { templates: [] };
const BLOCKS = { blocks: [], height: 42 };

const EMISSION = {
  network: 'rhizome-mainnet',
  rule: 'curve',
  activationHeight: 1,
  supplyTarget: '2997924580000',
  coefficient: '23750',
  steps: 256,
  floor: '800',
  genesisSupply: '1000000000000',
  decimalScaleFactor: 10000,
  // A reduced but ascending, floored sample set — the shape, not the calibration.
  samples: [
    { supply: '58553214453', subsidy: '93472' },
    { supply: '117106428906', subsidy: '77010' },
    { supply: '292766072265', subsidy: '49088' },
    { supply: '585532144531', subsidy: '26072' },
    { supply: '1171064289062', subsidy: '9479' },
    { supply: '2342128578125', subsidy: '800' },
    { supply: '3747405724992', subsidy: '800' },
  ],
};

/** Curve-governing chain mid-flight — the base every other /stats variant derives from. */
const STATS_CURVE = {
  network: 'rhizome-mainnet', chainId: 1, height: 42, difficulty: 22, mempool: 3,
  prunedBelow: 0, snapshotPivot: 0, storageFeeFactor: 1, minValuePerByte: 1,
  tipHash: 'aa'.repeat(32), totalWork: '123456789', peers: 4, desiredBlockTimeSec: 5,
  decimalScaleFactor: 10000, miningReward: 26072, maxReorgDepth: 500,
  lastBlockTimestamp: 1756550000000, avgBlockIntervalMs: 5000, windowBlocks: 32,
  windowTxCount: 41, degraded: null, reorgInProgress: false,
  syncRoundsWithoutProgress: 0, syncPeersBanned: 0, syncEclipsed: false,
  emission: {
    rule: 'curve', activationHeight: 1, supply: '450000000000', subsidy: '26072',
    target: '2997924580000', distanceToTarget: '2547924580000', progressBps: 1501,
    floor: '800', burned: '0', decimalScaleFactor: 10000,
  },
};

const STATS_GEOMETRIC = Object.assign({}, STATS_CURVE, {
  emission: {
    rule: 'geometric', activationHeight: 0, supply: '450000000000', subsidy: '26072',
    target: '2997924580000', distanceToTarget: null, progressBps: null,
    floor: '800', burned: '0', decimalScaleFactor: 10000,
  },
});

/** Supply unavailable: the chain commits no supply — null, never zero. */
const STATS_SUPPLY_ABSENT = Object.assign({}, STATS_CURVE, {
  emission: {
    rule: 'curve', activationHeight: 1, supply: null, subsidy: '26072',
    target: '2997924580000', distanceToTarget: null, progressBps: null,
    floor: '800', burned: '0', decimalScaleFactor: 10000,
  },
});

/** A node catching up: first sync round still verifying the peer's headers, mining held. */
const STATS_CATCHING_UP = Object.assign({}, STATS_CURVE, {
  initialSyncComplete: false,
  syncProgress: { phase: 'headers', done: 4000, total: 16161, targetHeight: 53955 },
});

/** Older node: no emission key at all. */
const STATS_LEGACY = (function () {
  const s = Object.assign({}, STATS_CURVE);
  delete s.emission;
  return s;
})();

/**
 * The TEXT the node writes for `GET /tokens?holder=` and `GET /transaction` (L15): a token supply
 * of 2^62, a balance one unit below it and a gas price above 2^53 are decimal STRINGS on the
 * wire, so the dashboard's own JSON.parse keeps every digit. Kept as text, not as literals,
 * so the harness parses exactly what a browser would.
 */
const TOKENS_HELD_TEXT = '{"tokens":[{"id":"' + 'ab'.repeat(32) + '","minter":"' + 'AB'.repeat(25)
  + '","symbol":"BIG","name":"Big supply","decimals":0,"totalSupply":"4611686018427387904",'
  + '"createdHeight":3,"balance":"4611686018427387903"}]}';

const TX_GAS_PRICE_TEXT = '{"height":7,"transaction":{"to":"' + 'AB'.repeat(25) + '","amount":0,'
  + '"timestamp":"1750000000000","fee":0,"chainId":7,"accountNonce":11,"kind":"CALL","gasLimit":0,'
  + '"gasPrice":"4611686018427387905","data":"010203","txid":"' + 'CD'.repeat(32)
  + '","from":"' + 'EF'.repeat(25) + '","signingKey":"' + '12'.repeat(32) + '","signature":"'
  + '34'.repeat(64) + '"}}';

globalThis.RZ_STUBS = {
  tokensHeldText: TOKENS_HELD_TEXT,
  txGasPriceText: TX_GAS_PRICE_TEXT,
  features: FEATURES,
  manifest: MANIFEST,
  blocks: BLOCKS,
  emission: EMISSION,
  scheduleEmpty: Object.assign({}, EMISSION, { samples: [], rule: 'geometric' }),
  statsCurve: STATS_CURVE,
  statsGeometric: STATS_GEOMETRIC,
  statsSupplyAbsent: STATS_SUPPLY_ABSENT,
  statsLegacy: STATS_LEGACY,
  statsCatchingUp: STATS_CATCHING_UP,
};
