/*
 * The render driver: executes the REAL dashboard sources (app.js, unmodified) under this
 * repo's DOM shim, across the four renders of quickstart §"Verifying the dashboard without
 * a browser", and asserts what is displayed (spec SC-009, FR-019/FR-020, T033 accessibility).
 *
 * Engine-agnostic by construction — QuickJS:
 *
 *     qjs run.js
 *     # or, from this directory with an explicit app path:
 *     qjs run.js ../../../main/resources/dashboard/app.js
 *
 * and Node (any LTS):
 *
 *     node run.js
 *
 * Exit code 0 = all four renders pass. Each failure names the render and the assertion.
 */
'use strict';

/** Path of the real dashboard sources, resolvable from any working directory:
 *  `qjs run.js` / `node run.js`, or pass the path explicitly as the first argument. */
const APP_PATH = (function () {
  if (typeof scriptArgs !== 'undefined' && scriptArgs[2]) return scriptArgs[2];
  if (typeof process !== 'undefined' && process.argv && process.argv[2]) return process.argv[2];
  if (typeof __dirname !== 'undefined') {
    return __dirname + '/../../../main/resources/dashboard/app.js';
  }
  return '../../../main/resources/dashboard/app.js';
})();

function readHarnessFile(name) {
  if (typeof std !== 'undefined' && std.loadFile) return std.loadFile(name);
  return require('fs').readFileSync(require('path').join(__dirname, name), 'utf8');
}

function readSource(path) {
  if (typeof std !== 'undefined' && std.loadFile) return std.loadFile(path);
  return require('fs').readFileSync(path, 'utf8');
}

/** The dashboard is four classic scripts that share one global lexical scope (index.html loads
 *  crypto.js, tx.js, md.js, then app.js). An indirect eval gets a scope of its own, so the four
 *  sources are concatenated, in that order, into the single eval that stands for the page. The
 *  epilogue exports two top-level functions the wallet and explorer routes build, which the shim
 *  cannot reach through the UI (no crypto.subtle, so no unlocked wallet). */
function pageSource() {
  const dir = APP_PATH.replace(/[^\/]*$/, '');
  return ['crypto.js', 'tx.js', 'md.js'].map(f => readSource(dir + f)).join('\n')
    + '\n' + readSource(APP_PATH)
    + '\n;globalThis.__dashboard = { tokensCard, renderTxDetail, signingTerms, registerValue, RzTx };';
}

(async function main() {
  const SHIM = readHarnessFile('dom-shim.js');
  const STUBS_SRC = readHarnessFile('stubs.js');
  const APP = pageSource();
  // Prime the stub table so the route literals below can reference RZ_STUBS; each render
  // re-evaluates shim + stubs fresh, republishing the same globalThis.RZ_STUBS.
  (0, eval)(SHIM);
  (0, eval)(STUBS_SRC);

  let failures = 0;
  let checks = 0;

  function ok(cond, render, what) {
    checks++;
    if (!cond) {
      failures++;
      console.log('FAIL [' + render + '] ' + what);
    }
  }

  /** Spaces (incl. NBSP/NB-hyphen variants) don't survive engines' Intl differences. */
  const flat = s => String(s).replace(/[\s\u00a0\u202f\u2009]/g, '');

  function tilesText(render) {
    return __harness.allElements()
      .filter(e => e.className === 'tile')
      .map(t => t.textContent);
  }

  function find(cond) {
    return __harness.allElements().find(e => e.nodeType === 1 && cond(e)) || null;
  }

  const byTag = (tag, cls) => e =>
    e.tagName === tag.toUpperCase() && (!cls || (e.attrs.class || '').includes(cls));

  /**
   * One render: fresh shim + fresh app.js evaluation (so the session /emission cache starts
   * empty), scripted fetch routes, boot drained, one 5-second poll fired manually, assertions.
   */
  async function render(name, routes, assert) {
    (0, eval)(SHIM);
    (0, eval)(STUBS_SRC);
    __harness.respondWith(routes);
    try {
      (0, eval)(APP); // app.js boots itself at the end of its source
    } catch (e) {
      ok(false, name, 'app.js threw during evaluation: ' + e.message);
      return;
    }
    await __harness.drain();
    // Fire the dashboard's 5-second poll once (shim intervals never self-fire) and settle.
    for (const fn of __harness.intervals.splice(0)) {
      try {
        await fn();
      } catch (e) {
        ok(false, name, 'poll tick threw: ' + (e && e.message));
      }
    }
    await __harness.drain();
    try {
      await assert(name);
    } catch (e) {
      ok(false, name, 'assertions threw: ' + (e && (e.stack || e.message)));
    }
  }

  const GET = prefix => path => path.indexOf(prefix) === 0;
  const base = [
    [GET('/features'), 200, RZ_STUBS.features],
    [GET('/dashboard/templates/manifest.json'), 200, RZ_STUBS.manifest],
    [GET('/blocks?'), 200, RZ_STUBS.blocks],
  ];

  /* ---- Address checksum vectors (L39): tx.js on its own agrees with the vector set that the Java
   *  test (BrowserWalletVectorTest) and the faucet tests (test_faucet.py) also check. ---- */
  const TX_DIR = APP_PATH.replace(/[^\/]*$/, '');
  (0, eval)(['crypto.js', 'tx.js'].map(f => readSource(TX_DIR + f)).join('\n')
    + '\n;globalThis.__rzTx = RzTx;');
  for (const v of JSON.parse(readHarnessFile('address-checksum-vectors.json')).vectors) {
    ok(globalThis.__rzTx.isValidAddressChecksum(v.address) === v.valid, 'checksum-vectors', v.note);
  }

  /* ---- Render 1: curve governing — figures populated, chart drawn, marker at the supply ---- */

  await render('curve-governing', base.concat([
    [GET('/stats'), 200, RZ_STUBS.statsCurve],
    [GET('/emission'), 200, RZ_STUBS.emission],
  ]), r => {
    const tiles = tilesText(r).join('\n');
    ok(flat(tiles).indexOf(flat('45 000')) >= 0, r,
      'supply tile shows the formatted circulating supply');
    ok(tiles.indexOf('0,00') < 0 || tiles.indexOf('indisponible') >= 0, r, 'sanity');
    const svg = find(byTag('svg'));
    ok(svg, r, 'the curve card draws an inline SVG');
    if (svg) {
      ok(svg.attrs.role === 'img', r, 'the SVG carries role="img"');
      const title = svg.children.find(byTag('title'));
      const desc = svg.children.find(byTag('desc'));
      ok(title && title.textContent.length > 0, r, 'the SVG has an accessible name');
      ok(desc && desc.textContent.indexOf('45') >= 0, r,
        'the SVG description conveys supply/target/subsidy/position');
      ok(svg.children.some(byTag('polyline', 'curve-line')), r, 'the curve polyline is drawn');
      ok(svg.children.some(byTag('line', 'curve-target')), r, 'the target line is drawn');
      const marker = svg.children.find(byTag('g', 'curve-marker'));
      ok(marker, r, 'the position marker is drawn');
      ok(marker && /translate\(\s*-?[\d.]+[a-z]*\s*,\s*-?[\d.]+[a-z]*\s*\)/.test(marker.attrs.style || ''),
        r, 'the marker is positioned at the reported supply');
    }
    ok(find(byTag('p', 'curve-summary')) !== null, r,
      'an equivalent text summary sits beside the chart');
    ok(find(e => e.nodeType === 1 && e.textContent.indexOf('cible') >= 0
      && (e.attrs.class || '').indexOf('curve-summary') >= 0) !== null, r,
      'the summary conveys the target textually');
  });

  /* ---- Render 2: geometric governing — figures populated, rule labelled, NO chart ---- */

  await render('geometric-governing', base.concat([
    [GET('/stats'), 200, RZ_STUBS.statsGeometric],
    [GET('/emission'), 200, RZ_STUBS.scheduleEmpty],
  ]), r => {
    const tiles = tilesText(r).join('\n');
    ok(flat(tiles).indexOf(flat('45 000')) >= 0, r, 'the supply figure is still populated');
    ok(tiles.indexOf('géométrique') >= 0, r, 'the geometric rule is labelled textually');
    ok(tiles.indexOf('indisponible') >= 0, r,
      'the unavailable distance figure reads "indisponible", never 0');
    ok(!tiles.match(/Distance à la cible\n0\b/), r, 'the distance is not rendered as 0');
    ok(find(byTag('svg')) === null, r, 'no chart for a chain the curve does not govern');
    ok(find(e => (e.attrs.class || '') === 'curve-body'
      && e.textContent.indexOf('géométrique') >= 0) !== null, r,
      'the curve card states the geometric rule in text');
  });

  /* ---- Render 3: supply unavailable — figures "indisponible", no chart, page functional ---- */

  await render('supply-unavailable', base.concat([
    [GET('/stats'), 200, RZ_STUBS.statsSupplyAbsent],
    [GET('/emission'), 200, RZ_STUBS.emission],
  ]), r => {
    const tiles = tilesText(r).join('\n');
    ok(tiles.indexOf('indisponible') >= 0, r, 'the supply figure reads "indisponible"');
    ok(!/Offre en circulation\n0/.test(tiles), r, 'the absent supply is never rendered as 0');
    ok(find(byTag('svg')) === null, r, 'no chart without a supply position');
    ok(find(e => (e.attrs.class || '') === 'curve-body'
      && e.textContent.indexOf('ne commet pas d’offre') >= 0) !== null, r,
      'the supply-unavailable state is stated textually');
    ok(find(byTag('h1')) !== null && tilesText(r).length >= 8, r, 'the page stays functional');
  });

  /* ---- Render 4a: older node — no emission key at all ---- */

  await render('legacy-node-no-emission-key', base.concat([
    [GET('/stats'), 200, RZ_STUBS.statsLegacy],
    [GET('/emission'), 200, RZ_STUBS.emission],
  ]), r => {
    const tiles = tilesText(r).join('\n');
    ok(tiles.indexOf('indisponible') >= 0, r, 'the emission tiles degrade to "indisponible"');
    ok(find(e => (e.attrs.class || '') === 'curve-body'
      && e.textContent.indexOf('n’expose pas la surface émission') >= 0) !== null, r,
      'the curve card explains the degradation in text');
    ok(find(byTag('h1')) !== null, r, 'the page renders, nothing throws');
  });

  /* ---- Render 4b: failed /emission fetch — figures fine, chart marked unavailable ---- */

  await render('failed-schedule-fetch', base.concat([
    [GET('/stats'), 200, RZ_STUBS.statsCurve],
    [GET('/emission'), 500, { error: 'boom' }],
  ]), r => {
    const tiles = tilesText(r).join('\n');
    ok(flat(tiles).indexOf(flat('45 000')) >= 0, r,
      'the figures still render from the /stats fragment');
    ok(find(e => (e.attrs.class || '') === 'curve-body'
      && e.textContent.indexOf('n’a pas pu servir son tracé') >= 0) !== null, r,
      'the chart is marked unavailable without throwing');
    ok(find(byTag('svg')) === null, r, 'no half-drawn chart');
  });

  /* ---- Render 4c: a node catching up — the sync tile and the header carry the progress ---- */

  await render('catching-up', base.concat([
    [GET('/stats'), 200, RZ_STUBS.statsCatchingUp],
    [GET('/emission'), 200, RZ_STUBS.emission],
  ]), r => {
    const tiles = tilesText(r);
    ok(tiles[0] && tiles[0].indexOf('Synchronisation') === 0, r, 'the sync tile comes first: ' + tiles[0]);
    ok(tiles[0] && flat(tiles[0]).indexOf(flat('24 %')) >= 0
      && flat(tiles[0]).indexOf(flat('en-têtes vérifiés 4000 / 16161 → #53955')) >= 0, r,
      'the sync tile shows the header phase and its position: ' + tiles[0]);
    const peers = document.getElementById('peer-count');
    ok(peers && flat(peers.textContent).indexOf(flat('sync 24 %')) >= 0, r,
      'the header shows the sync percentage on every page: ' + (peers && peers.textContent));
  });

  await render('in-sync', base.concat([
    [GET('/stats'), 200, RZ_STUBS.statsCurve],
    [GET('/emission'), 200, RZ_STUBS.emission],
  ]), r => {
    ok(!tilesText(r).some(t => t.indexOf('Synchronisation') === 0), r, 'a synced node shows no sync tile');
    const peers = document.getElementById('peer-count');
    ok(peers && peers.textContent.indexOf('sync') < 0, r, 'nor a sync percentage in the header');
  });

  /* ---- Render 5: quantities above 2^53 (L15) — token holdings and a gas price keep every digit ---- */

  await render('quantities-above-2^53', base.concat([
    [GET('/tokens?holder='), 200, JSON.parse(RZ_STUBS.tokensHeldText)],
    [GET('/transaction?txid='), 200, JSON.parse(RZ_STUBS.txGasPriceText)],
  ]), async r => {
    // The premise: a bare JSON number that large is rounded by the engine's own JSON.parse, which
    // is exactly what the node no longer sends.
    ok(String(JSON.parse('{"b":4611686018427387903}').b) !== '4611686018427387903', r,
      'premise: a bare number above 2^53 does not survive JSON.parse');

    const view = document.getElementById('view');
    view.append(__dashboard.tokensCard('AB'.repeat(25)));
    __dashboard.renderTxDetail('CD'.repeat(32));
    await __harness.drain();

    const cells = __harness.allElements()
      .filter(e => e.tagName === 'TD' && e.className === 'num').map(e => e.textContent);
    ok(cells.includes('4611686018427387903'), r, 'the token balance reads 2^62 - 1 exactly: ' + cells);
    ok(cells.includes('4611686018427387904'), r, 'the token supply reads 2^62 exactly: ' + cells);
    const gasPrice = find(e => e.tagName === 'DT' && e.textContent === 'Gas price');
    ok(gasPrice !== null, r, 'the transaction detail lists a gas price');
    const dds = __harness.allElements().filter(e => e.tagName === 'DD').map(e => e.textContent);
    ok(dds.includes('4611686018427387905'), r, 'the gas price reads 2^62 + 1 exactly: ' + dds);
    ok(find(byTag('div', 'result-box')) === null, r, 'nothing failed while rendering');
  });

  /* ---- Render 6: fee, gas and nonce of a signature; the I64 register (L33) ---- */

  await render('fee-gas-nonce-i64', base, r => {
    const D = __dashboard;
    const K = D.RzTx.KIND;
    const acct = { nextNonce: 7 };
    const terms = (kind, fields, floor) => {
      try { return D.signingTerms(kind, fields, acct, floor); } catch (e) { return e; }
    };
    const refused = t => t instanceof Error;

    // Fee: a non-contract kind pays the fee field, which defaults to the node's minFee (staging: 10).
    const plain = terms(K.TRANSFER, {}, 10n);
    ok(!refused(plain) && plain.fee === 10n, r, 'a transfer with no fee signs the node minFee: ' + plain.fee);
    ok(!refused(terms(K.TRANSFER, { fee: 12n }, 10n)), r, 'a transfer paying above minFee is accepted');
    ok(refused(terms(K.TRANSFER, { fee: 3n }, 10n)), r,
      'a transfer paying under minFee is refused before submission (a refused push is a fault)');
    ok(!refused(terms(K.TRANSFER, {}, 0n)) && terms(K.TRANSFER, {}, 0n).fee === 0n, r,
      'with no fee floor (minFee 0) a transfer keeps the zero default');
    const box = terms(K.BOX_UPDATE, {}, 10n);
    ok(!refused(box) && box.fee === 10n && box.gasLimit === 0n && box.gasPrice === 0n, r,
      'a box op pays minFee through the fee field and carries no gas');
    ok(!refused(terms(K.TOKEN_MINT, {}, 10n)) && terms(K.TOKEN_MINT, {}, 10n).fee === 10n, r,
      'a token op pays minFee through the fee field');

    // Gas: a contract call pays gasLimit x gasPrice, its fee field is reserved at 0.
    const deploy = terms(K.DEPLOY, { gasLimit: 5000000n }, 10n);
    ok(!refused(deploy) && deploy.gasPrice === 1n && deploy.fee === 0n, r,
      'a deploy with no gas price defaults to the least price reaching minFee (1), fee 0: '
      + (refused(deploy) ? deploy.message : deploy.gasPrice));
    const small = terms(K.CALL, { gasLimit: 3n }, 10n);
    ok(!refused(small) && small.gasPrice === 4n, r,
      'a 3-gas call needs gasPrice 4 to reach minFee 10 (ceiling division): '
      + (refused(small) ? small.message : small.gasPrice));
    ok(refused(terms(K.CALL, { gasLimit: 5000000n, gasPrice: 0n }, 10n)), r,
      'a call at gasPrice 0 under a fee floor is refused: the staging failure, every attempt a push fault');
    ok(!refused(terms(K.CALL, { gasLimit: 5000000n }, 0n)) && terms(K.CALL, { gasLimit: 5000000n }, 0n).gasPrice === 0n, r,
      'with no fee floor a call keeps gasPrice 0');
    ok(!refused(terms(K.DEPLOY, { fee: 5n, gasLimit: 5000000n }, 10n))
      && terms(K.DEPLOY, { fee: 5n, gasLimit: 5000000n }, 10n).fee === 0n, r,
      'a contract tx never carries a fee: the fee field is reserved there');

    // Nonce: an explicit nonce wins over the confirmed read taken later (the deploy already mined).
    ok(terms(K.TRANSFER, {}, 0n).nonce === 7n, r, 'the nonce defaults to the confirmed nextNonce');
    ok(terms(K.CALL, { nonce: 6n, gasLimit: 5000000n }, 0n).nonce === 6n, r,
      'an explicit nonce is signed as given, not shifted by a confirmed read that moved on');

    // I64 registers: the node serves the 8 signed big-endian bytes; the value shown is signed.
    ok(D.registerValue({ type: 'I64', hex: 'fffffffffffffffe' }) === '-2', r,
      'an I64 register of 0xff..fe reads -2, not 18446744073709551614: '
      + D.registerValue({ type: 'I64', hex: 'fffffffffffffffe' }));
    ok(D.registerValue({ type: 'I64', hex: 'ffffffffffffffff' }) === '-1', r, 'an I64 of 0xff..ff reads -1');
    ok(D.registerValue({ type: 'I64', hex: '0000000000000007' }) === '7', r, 'a positive I64 reads 7');
    // Vector from the Java encoder (BoxPayloadI64VectorTest): BOX_UPDATE of I64(-2) on box 0x00 * 32.
    const vector = '00'.repeat(32) + '01' + '01' + '0008' + 'fffffffffffffffe';
    ok(D.RzTx.bytesToHex(D.RzTx.encodeBoxUpdate('00'.repeat(32), [{ type: 'I64', value: '-2' }])) === vector, r,
      'the dashboard encodes I64(-2) as the Java encoder does (BoxPayloadI64VectorTest)');
    const shown = D.registerValue({ type: 'I64', hex: 'fffffffffffffffe' });
    ok(D.RzTx.bytesToHex(D.RzTx.encodeBoxCreate([{ type: 'I64', value: shown }])) === '01' + '01' + '0008' + 'fffffffffffffffe', r,
      'an I64 read back for editing re-encodes to the same bytes (no unsigned value rejected)');
  });

  console.log((failures === 0 ? 'PASS' : 'FAIL') + ': ' + (checks - failures) + '/' + checks
    + ' checks across 9 renders (4 quickstart states, render 4 in both its shapes, catching up and in sync, quantities above 2^53, fee/gas/nonce and I64)');
  if (typeof std !== 'undefined' && std.exit) std.exit(failures === 0 ? 0 : 1);
  if (typeof process !== 'undefined') process.exitCode = failures === 0 ? 0 : 1;
})();
