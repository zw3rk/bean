// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import {
  assetDisplayName,
  assetIdLabel,
  assetNameFromHex,
  cntTokenDisplayName,
  cntEmptyMessage,
  computeDexPrice,
  dexCoverageMessage,
  dexEmptyMessage,
  dexPairKey,
  formatAge,
  formatCntSupply,
  formatDexOrderDetailHtml,
  formatDexPoolFee,
  formatDexPrice,
  formatDexReserve,
  formatMempoolBodyHtml,
  formatMempoolSize,
  formatOutputValueHtml,
  formatPendingOrderIntent,
  renderMempoolPanelHtml,
  pairDisplayLabel,
  shortHash,
  updatePendingOrderOverlay,
} from "../public/panel-format.js";

test("shortHash uses an ASCII middle elision with configurable head/tail", () => {
  assert.equal(shortHash("000de1406b3f5bb4fae5dbd157876f649aec5f9d7840fbb479dfa167f05752b1", 7, 9), "000de14...7f05752b1");
  assert.equal(shortHash("short", 7, 9), "short");
});

test("formatAge renders seconds, minutes, hours, and invalid timestamps", () => {
  const now = Date.parse("2026-06-26T12:00:00Z");
  assert.equal(formatAge("2026-06-26T11:59:42Z", now), "18s ago");
  assert.equal(formatAge("2026-06-26T11:52:00Z", now), "8m ago");
  assert.equal(formatAge("2026-06-26T08:00:00Z", now), "4h ago");
  assert.equal(formatAge("not a date", now), "-");
});

test("mempool panel helpers distinguish body capture from id-only sightings", () => {
  assert.equal(formatMempoolSize({ have_body: 1, size_bytes: 16384 }), "16,384 B");
  assert.equal(formatMempoolBodyHtml({ have_body: 1 }), `<span class="tk">body captured</span>`);
  assert.equal(formatMempoolSize({ have_body: 0, size_bytes: 16384 }), "-");
  assert.equal(formatMempoolBodyHtml({ have_body: 0 }), `<span class="l">id only</span>`);
  assert.equal(formatMempoolSize({ have_body: 1, size_bytes: "bad" }), "-");
});

test("pending-order helper renders decoded swap intent with asset labels", () => {
  assert.equal(
    formatPendingOrderIntent({
      intent: {
        kind: "swap_exact_in",
        pool_id: "ab".repeat(28),
        offer: { asset: "lovelace", amount: "5000000" },
        minimum_receive: {
          asset: "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157",
          amount: "42000000",
        },
      },
    }),
    "swap exact in: 5 ₳ -> min 42,000,000 PAW · pool abababa...babababab",
  );
  assert.equal(formatPendingOrderIntent({}), "order detected");
});

test("observatory pending-order rows prefer stream timestamps over browser receipt time", () => {
  // F2: renderMempoolPanel + renderPendingOrder live in panels-render.js, not inline in index.html.
  const src = readFileSync(new URL("../public/panels-render.js", import.meta.url), "utf8");
  assert.match(src, /renderMempoolPanelHtml\(pendingOrders, latestMempool, \{ esc \}\)/);
  assert.match(src, /updatePendingOrderOverlay\(pendingOrders, order, window\.__activeNetwork\)/);
});

test("observatory DEX/CNT rows use shared reserve and label helpers", () => {
  // F2: DEX/CNT loaders live in app.js, not inline in index.html.
  const src = readFileSync(new URL("../public/app.js", import.meta.url), "utf8");
  assert.match(src, /formatDexReserve\(p\.reserve_a, p\.asset_a, p\.asset_a_label\)/);
  assert.match(src, /formatDexReserve\(p\.reserve_b, p\.asset_b, p\.asset_b_label\)/);
  assert.match(src, /<tr><td>\$\{esc\(cntTokenDisplayName\(t\)\)\}<\/td>/);
  assert.doesNotMatch(src, /t\.label \|\| cntTokenDisplayName\(t\)/);
});

test("observatory static markup pins the block detail width and validator copy/alignment", () => {
  const html = readFileSync(new URL("../public/index.html", import.meta.url), "utf8");
  // CSS + static HTML copy remain in index.html after F2.
  assert.match(html, /#blockdetail\s*\{[^}]*width:min\(100%, 980px\);/s);
  assert.match(html, /#blockdetail \.bd-tx-detail \.value-lines\s*\{[^}]*align-items:flex-end;/s);
  assert.match(html, /#dexpools th, #dexpools td, #dextrades th, #dextrades td \{[^}]*white-space:normal;/s);
  assert.doesNotMatch(html, /raw bodies on/);
  assert.match(html, /#validation th, #validation td \{ text-align:left; \}/);
  assert.match(html, /#validation td\.metric \{ font-variant-numeric:tabular-nums; \}/);
  assert.match(html, /quarantined validator — UTXO-rule verdicts/);
  assert.match(html, /Block-level UTxO checks from the isolated validator/);
  assert.match(html, /double-spent and unresolved mark quarantined findings for investigation/);
  // F2: JS template literals live in panels-render.js, not inline in index.html.
  const panelsSrc = readFileSync(new URL("../public/panels-render.js", import.meta.url), "utf8");
  assert.match(panelsSrc, /<td class="metric tk">\$\{num\(v\.accepted\)\}<\/td>/);
});

test("observatory deep-validator copy separates expected lag from genuine rejects", () => {
  // F2: renderPanels (deep-validator section) lives in panels-render.js, not inline in index.html.
  const src = readFileSync(new URL("../public/panels-render.js", import.meta.url), "utf8");
  assert.match(src, /r\.reject_class === "genuine"/);
  assert.match(src, /const expected = tvRejects\.length - flagged\.length/);
  assert.match(src, /Lag\/window rejects are expected; genuine rejects are the rows worth investigating/);
  assert.match(src, /expected lag\/window rejects \(missing input at this tip, expired, or not-yet-valid\)/);
  assert.match(src, /0 genuine rejects flagged/);
  assert.match(src, /not "0 txs would be rejected"/);
});

test("observatory DEX/CNT availability messages are wired through shared helpers", () => {
  const html = readFileSync(new URL("../public/index.html", import.meta.url), "utf8");
  // Static HTML copy (section headings) remains in index.html after F2.
  assert.match(html, /DEX pools — reserves &amp; fee \(latest\)/);
  assert.match(html, /top tokens \(CNT\) — by holders/);
  // F2: DEX/CNT loader JS lives in app.js, not inline in index.html. The responsiveness review's DEX
  // race-abort / concurrent-fetch fix (stale-guard + Promise.allSettled) was ported into app.js when
  // the loader was extracted, so the review assertions target app.js rather than the inline script.
  const src = readFileSync(new URL("../public/app.js", import.meta.url), "utf8");
  assert.match(src, /const dexCoverageEl = document\.getElementById\("dexcoverage"\)/);
  assert.match(src, /dexCoverageEl\.textContent = dexCoverageMessage\(\)/);
  assert.match(src, /const stale = \(\) => signal\.aborted \|\| seq !== dexLoadSeq \|\| n !== net/);
  assert.match(src, /Promise\.allSettled\(/);
  assert.match(src, /fill\(\s*"dexpools",[\s\S]*?dexEmptyMessage\(n\)\);/);
  assert.match(src, /fill\("dextrades", "", dexEmptyMessage\(n\)\)/);
  assert.match(src, /no trade rows yet for \$\{pairLabel\}/);
  assert.match(src, /fill\(\s*"cnttokens",[\s\S]*?cntEmptyMessage\(n\)\);/);
});

test("pending-order overlay replay replaces filled orders and renders before mempool rows", () => {
  const pending = {
    network: "mainnet",
    status: "pending",
    dex: "MINSWAP_V1",
    tx_id: "aa".repeat(32),
    output_index: 0,
    coin: 9000000,
    last_seen: "2026-06-29T00:00:00Z",
    intent: {
      kind: "swap_exact_in",
      offer: { asset: "lovelace", amount: "5000000" },
      minimum_receive: {
        asset: "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157",
        amount: "42000000",
      },
    },
  };
  const newer = {
    ...pending,
    tx_id: "bb".repeat(32),
    output_index: 1,
    last_seen: "2026-06-29T00:00:05Z",
  };
  const filled = { ...pending, status: "filled", last_seen: "2026-06-29T00:00:10Z" };

  let orders = updatePendingOrderOverlay([], pending, "mainnet", "2026-06-29T00:00:30Z");
  orders = updatePendingOrderOverlay(orders, { ...newer, network: "preview" }, "mainnet");
  assert.deepEqual(orders.map((order) => order.tx_id), [pending.tx_id]);

  orders = updatePendingOrderOverlay(orders, filled, "mainnet");
  assert.equal(orders.length, 1);
  assert.equal(orders[0].status, "filled");
  assert.equal(orders[0].last_seen, "2026-06-29T00:00:10Z");

  orders = updatePendingOrderOverlay(orders, newer, "mainnet");
  assert.deepEqual(orders.map((order) => `${order.tx_id}#${order.output_index}`), [
    `${newer.tx_id}#1`,
    `${pending.tx_id}#0`,
  ]);

  const html = renderMempoolPanelHtml(
    orders,
    [
      {
        tx_id: "cc".repeat(32),
        last_seen: "2026-06-29T00:00:03Z",
        have_body: 0,
        size_bytes: 0,
        sensors: 2,
      },
    ],
    { nowMs: Date.parse("2026-06-29T00:00:20Z") },
  );
  assert.ok(html.indexOf("bbbbbbbb...bbbbbb#1") < html.indexOf("aaaaaaaa...aaaaaa#0"));
  assert.ok(html.indexOf("aaaaaaaa...aaaaaa#0") < html.indexOf("cccccccc...cccccc"));
  assert.match(html, /<span class="kind filled">filled<\/span>/);
  assert.match(html, /swap exact in: 5 ₳ -&gt; min 42,000,000 PAW/);
  assert.match(html, /10s ago/);
  assert.match(html, /<span class="l">id only<\/span>/);
});

test("DEX order-detail helper renders exact order rows and aggregate fallback", () => {
  const html = formatDexOrderDetailHtml({
    order_ref: "11cc2058b7df4c9d4f05832bddc3cd39d7a4c165f690d85bcfd7595e9b7310d8#0",
    asset_in: "aa.4e49474854",
    asset_in_label: "NIGHT",
    asset_out: "bb.5553444d",
    asset_out_label: "USDM",
    order_gross_input: "9660600159",
    order_gross_output: "299818735",
    order_min_output: "299000000",
    order_payout: "299818735",
    order_fee_side: "symmetric",
  });

  assert.match(html, /order 11cc2058b7df\.\.\.7310d8#0/);
  assert.match(html, /gross 9,660,600,159\u00a0NIGHT -&gt; 299,818,735\u00a0USDM/);
  assert.match(html, /min 299,000,000\u00a0USDM/);
  assert.match(html, /payout 299,818,735\u00a0USDM · fee symmetric/);
  assert.equal(formatDexOrderDetailHtml({ order_ref: "" }), `<span class="l">aggregate pool delta</span>`);
});

test("DEX pool fee helper renders symmetric and directional fees", () => {
  assert.equal(
    formatDexPoolFee({
      fee_numerator: 30,
      fee_denominator: 10000,
      bid_fee_numerator: 30,
      bid_fee_denominator: 10000,
      ask_fee_numerator: 30,
      ask_fee_denominator: 10000,
    }),
    "30/10000",
  );
  assert.equal(
    formatDexPoolFee({
      fee_numerator: 30,
      fee_denominator: 10000,
      bid_fee_numerator: 25,
      bid_fee_denominator: 10000,
      ask_fee_numerator: 35,
      ask_fee_denominator: 10000,
    }),
    "bid 25/10000 · ask 35/10000",
  );
  assert.equal(formatDexPoolFee({ fee_numerator: 3, fee_denominator: 1000 }), "3/1000");
});

test("DEX reserve helper scales only ADA and labels both reserve sides", () => {
  assert.equal(formatDexReserve("6131300006", "lovelace", ""), "6,131.300006\u00a0ADA");
  assert.equal(formatDexReserve("6000000", "ada", "ADA"), "6\u00a0ADA");
  assert.equal(formatDexReserve("7219555968259", "aa.4e49474854", "NIGHT"), "7,219,555,968,259\u00a0NIGHT");
  assert.equal(
    formatDexReserve("1", "000de1406b3f5bb4fae5dbd157876f649aec5f9d7840fbb479dfa167f05752b1", ""),
    "1\u00a0000de14...7f05752b1",
  );
});

test("formatOutputValueHtml stacks ADA and native assets amount-first", () => {
  const html = formatOutputValueHtml(
    {
      coin: 6_131_300_006,
      tokens: [
        { policy: "aa", name: "NIGHT", amount: 7_219_555_968_259 },
        { policy: "bb", name: "000de1406b3f5bb4fae5dbd157876f649aec5f9d7840fbb479dfa167f05752b1", amount: 1 },
        { policy: "cc", name: "USDA", amount: 224_013_540_182 },
      ],
    },
    (coin) => `${(Number(coin) / 1e6).toFixed(6)} ₳`,
  );

  assert.match(html, /6131\.300006 ₳/);
  assert.match(html, /\+ 7,219,555,968,259\u00a0NIGHT/);
  assert.match(html, /\+ 1\u00a0000de14\.\.\.7f05752b1/);
  assert.match(html, /\+ 224,013,540,182\u00a0USDA/);
});

test("assetDisplayName falls back to shortened policy for unnamed assets", () => {
  assert.equal(assetDisplayName({ policy: "abcdef0123456789abcdef0123456789", name: "", amount: 1 }), "abcdef0...123456789");
});

test("asset label helpers decode DEX/CNT asset names", () => {
  assert.equal(assetNameFromHex("484f534b59"), "HOSKY");
  assert.equal(assetNameFromHex("50414c4d0a"), "PALM");
  assert.equal(assetNameFromHex("50410a4c4d"), "");
  assert.equal(assetNameFromHex("000de14074657261666162"), "terafab");
  assert.equal(assetNameFromHex("0014df105553444d"), "USDM");
  assert.equal(assetIdLabel("lovelace"), "ADA");
  assert.equal(assetIdLabel("7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157"), "PAW");
  assert.equal(
    assetIdLabel("b7c5cd554f3e83c8aa0900a0c9053284a5348244d23d0406c28eaf4d.50410a4c4d"),
    "b7c5cd5...6c28eaf4d",
  );
  assert.equal(
    pairDisplayLabel(
      "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157|be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e",
    ),
    "PAW/CHICOIN",
  );
  assert.equal(
    pairDisplayLabel("ada|b7c5cd554f3e83c8aa0900a0c9053284a5348244d23d0406c28eaf4d.50414c4d0a"),
    "ADA/PALM",
  );
  assert.equal(
    dexPairKey("lovelace", "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157"),
    "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157|ada",
  );
  assert.equal(cntTokenDisplayName({ asset_name: "484f534b59", fingerprint: "asset17q7" }), "HOSKY");
});

test("CNT token panel helpers prefer registry labels and show decimal-adjusted supply with raw supply", () => {
  const hosky = {
    ticker: "HOSKY",
    name: "Hosky Token",
    asset_name: "484f534b59",
    fingerprint: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
    supply: "1000000000000001",
    decimals: 6,
  };

  assert.equal(cntTokenDisplayName(hosky), "HOSKY");
  assert.equal(cntTokenDisplayName({ ...hosky, label: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9" }), "HOSKY");
  assert.equal(formatCntSupply(hosky), "1,000,000,000.000001 (raw 1,000,000,000,000,001)");
  assert.equal(
    cntTokenDisplayName({
      asset_name: "",
      fingerprint: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
    }),
    "asset17q...03f0d9",
  );
  assert.equal(formatCntSupply({ supply: "1000000000000001", decimals: 0 }), "1,000,000,000,000,001");
});

test("DEX/CNT empty states name the production data gate", () => {
  assert.match(dexEmptyMessage("mainnet"), /mainnet: no DEX rows yet/);
  assert.match(dexEmptyMessage("mainnet"), /ClickHouse export\/load/);
  assert.doesNotMatch(dexEmptyMessage("mainnet"), /Minswap V1\/V2, SundaeSwap V3, and WingRiders V2/);
  assert.match(dexCoverageMessage(), /constant-product rows/);
  assert.match(dexCoverageMessage(), /stableswap and unproven variants are not claimed/);
  assert.match(dexCoverageMessage(), /Danogo\/Dano Finance/);
  assert.match(dexCoverageMessage(), /future decoder\/backfill work/);
  assert.match(cntEmptyMessage("preview"), /preview: no token rows yet/);
});

// ── DEX pair price computation and display ────────────────────────────────────────────────────────

test("computeDexPrice returns decimal-adjusted prices both ways (known-vector)", () => {
  // ADA (dec=6) / MIN-like token (dec=6): 1 ADA vs 10 MIN in base units
  // reserve_a = 1_000_000 lovelace = 1.0 ADA; reserve_b = 10_000_000 MIN-units = 10.0 MIN
  // price_ab (MIN per ADA) = 10.0 / 1.0 = 10
  // price_ba (ADA per MIN) = 1.0 / 10.0 = 0.1
  const { price_ab, price_ba } = computeDexPrice("1000000", 6, "10000000", 6);
  assert.equal(price_ab, 10);
  assert.equal(price_ba, 0.1);

  // Asymmetric decimals: asset_a has dec=0 (raw), asset_b has dec=6
  // reserve_a = 100 units; reserve_b = 1_000_000 units → 1.0 after dec-adjust
  // price_ab = (1_000_000 / 1e6) / (100 / 1) = 1.0 / 100 = 0.01
  // price_ba = 100 / 1.0 = 100
  const { price_ab: p2, price_ba: p2b } = computeDexPrice("100", 0, "1000000", 6);
  assert.ok(Math.abs(p2 - 0.01) < 1e-12, `price_ab ≈ 0.01, got ${p2}`);
  assert.ok(Math.abs(p2b - 100) < 1e-9, `price_ba ≈ 100, got ${p2b}`);

  // Zero reserve_a → price_ab = 0 (guard, no divide-by-zero)
  const { price_ab: pz } = computeDexPrice("0", 6, "10000000", 6);
  assert.equal(pz, 0);

  // Zero reserve_b → price_ba = 0
  const { price_ba: pzb } = computeDexPrice("1000000", 6, "0", 6);
  assert.equal(pzb, 0);
});

test("formatDexPrice formats decimal prices with approximate marker when needed", () => {
  // Exact prices (approx = false, the default)
  assert.equal(formatDexPrice(10), "10");
  assert.equal(formatDexPrice(0.1), "0.1");
  assert.equal(formatDexPrice(11.4138), "11.4138");
  // Zero / invalid → dash
  assert.equal(formatDexPrice(0), "-");
  assert.equal(formatDexPrice(-1), "-");
  assert.equal(formatDexPrice(NaN), "-");
  // Approximate prices (dec was unknown → approx=true) get a visible marker
  const approxStr = formatDexPrice(10, true);
  assert.ok(approxStr.includes("*") || approxStr.includes("≈"), `approx marker missing in: ${approxStr}`);
  assert.ok(approxStr.includes("10"), `price value missing in: ${approxStr}`);
  // Very small price → exponential notation (no silent 0.000000)
  const small = formatDexPrice(0.0000001);
  assert.match(small, /e[-+]\d+/);
});

test("observatory DEX pairs-volume panel uses formatDexPrice and renders #dexpairvol table", () => {
  // app.js must import and use formatDexPrice for the new panel
  const src = readFileSync(new URL("../public/app.js", import.meta.url), "utf8");
  assert.match(src, /formatDexPrice/);
  assert.match(src, /price_ab/);
  assert.match(src, /price_ba/);
  // The panel fetches volume data to merge with pairs
  assert.match(src, /\/v1\/dex\/volume/);
  // index.html must have the new panel element
  const html = readFileSync(new URL("../public/index.html", import.meta.url), "utf8");
  assert.match(html, /id="dexpairvol"/);
  assert.match(html, /[Pp]airs.*[Vv]olume|[Vv]olume.*[Pp]rice/);
});
