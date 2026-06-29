// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Koios parity — the COMBINED stack target (Worker ∪ bean-index servers).
//
// koios-parity.test.ts scores the Cloudflare Worker alone. This file adds the second target — the
// bean-index Kupo / Ogmios / UtxoRPC / Rich servers (bean-index-parity-manifest.ts) — and scores the
// WHOLE STACK. The product rule (from the user): if any surface serves a Koios endpoint, the stack HAS
// it; the Worker need not re-implement or proxy it. So an endpoint the Worker lacks but a bean-index
// server answers is NOT a gap — it is covered, just by a different means.
//
// What this proves:
//   - the bean-index coverage mapping is well-formed (every cited route is a real server route);
//   - the COMBINED scorecard (much higher than the Worker's 19);
//   - the reclassification: which Worker-"missing" endpoints are already served by a bean-index server;
//   - the TRUE remaining backlog (feasible, served by NO surface) — the real work left.
//
// Live proof that the bean-index routes actually answer lives in the Java module
// (KupoHttpServerTest, OgmiosServerTest, OgmiosConformanceTest, UtxoRpcServerTest, UtxoRpcServiceTest)
// and in scripts/koios-parity-bean-index-live.sh against a running node — the pure-node suite cannot
// boot the JVM, so here it asserts the mapping + combined scorecard.

import { test } from "node:test";
import assert from "node:assert/strict";
import { KOIOS_ENDPOINTS, type KoiosEndpoint } from "./koios-parity-manifest.ts";
import { BEAN_INDEX_COVERAGE, BEAN_SERVER_ROUTES, beanCovers } from "./bean-index-parity-manifest.ts";

const KOIOS_CATEGORIES = [
  "Network", "Epoch", "Block", "Transactions", "Address",
  "Stake Account", "Asset", "Pool", "Script", "Governance", "Ogmios",
];

const workerServes = (e: KoiosEndpoint) => e.status === "covered" || e.status === "partial";
const stackServes = (e: KoiosEndpoint) => workerServes(e) || beanCovers(e.koios) !== undefined;

/** Combined coverage level for an endpoint across both targets. */
function combinedLevel(e: KoiosEndpoint): "covered" | "partial" | "none" {
  const bean = beanCovers(e.koios);
  if (e.status === "covered" || bean?.level === "covered") return "covered";
  if (workerServes(e) || bean) return "partial";
  return "none";
}

// ====================================================================================================
// 1. The bean-index coverage mapping is well-formed.
// ====================================================================================================
test("every bean-index coverage entry maps a real Koios endpoint to a real server route", () => {
  const koiosPaths = new Set(KOIOS_ENDPOINTS.map((e) => e.koios));
  for (const [koios, serve] of Object.entries(BEAN_INDEX_COVERAGE)) {
    assert.ok(koiosPaths.has(koios), `bean coverage references unknown Koios endpoint: ${koios}`);
    assert.ok(
      BEAN_SERVER_ROUTES[serve.server]?.includes(serve.route),
      `bean coverage for ${koios} cites ${serve.server} route "${serve.route}" which is not a known served route`,
    );
    assert.ok(serve.level === "covered" || serve.level === "partial", `bad level for ${koios}`);
    assert.ok(serve.note.length > 0, `bean coverage for ${koios} needs a note`);
  }
});

test("bean-index does NOT claim to serve endpoints that need ledger epoch/reward state", () => {
  // Guard against over-claiming the DEEP-HISTORY / reward state that no bean surface serves (ADR-0031
  // C). Current protocol params / era summaries / system-start ARE served by the N2C LSQ surface
  // (M4.3), so they are NOT in this list — only the per-epoch time series + reward state are.
  const mustNotMap = [
    "/totals", "/epoch_info", "/account_rewards", "/account_reward_history",
    "/pool_stake_snapshot", "/pool_history", "/drep_voting_power_history", "/committee_info",
  ];
  for (const koios of mustNotMap) {
    assert.equal(beanCovers(koios), undefined, `bean-index must not claim ${koios} (needs ledger/epoch state it does not serve)`);
  }
});

// ====================================================================================================
// 2. Reclassification -- Worker-"missing" endpoints that a bean-index server already serves.
//    This is the user's point made concrete: these are NOT Worker gaps; the stack already has them.
// ====================================================================================================
const RECLASSIFIED = KOIOS_ENDPOINTS.filter((e) => !workerServes(e) && beanCovers(e.koios));

test("a substantial set of Worker-missing endpoints is already served by bean-index servers", () => {
  console.log("\n  Worker-missing Koios endpoints ALREADY served by a bean-index server:");
  for (const e of RECLASSIFIED) {
    const b = beanCovers(e.koios)!;
    console.log(`    ${e.koios.padEnd(26)} ← ${b.server}:${b.route}  (${b.level})`);
  }
  assert.ok(
    RECLASSIFIED.length >= 25,
    `expected the bean-index servers to absorb many Worker gaps, got ${RECLASSIFIED.length}`,
  );
});

// ====================================================================================================
// 3. Combined Worker ∪ bean-index scorecard + floors.
// ====================================================================================================
test("combined stack scorecard + regression floors", () => {
  let covered = 0, partial = 0, none = 0;
  const perCat = new Map<string, { served: number; total: number }>();
  for (const e of KOIOS_ENDPOINTS) {
    const lvl = combinedLevel(e);
    if (lvl === "covered") covered++;
    else if (lvl === "partial") partial++;
    else none++;
    const row = perCat.get(e.category) ?? { served: 0, total: 0 };
    row.total++;
    if (stackServes(e)) row.served++;
    perCat.set(e.category, row);
  }
  const served = covered + partial;
  const workerServed = KOIOS_ENDPOINTS.filter(workerServes).length;
  const trueBacklog = KOIOS_ENDPOINTS.filter((e) => !stackServes(e) && e.feasible !== "no" && e.status !== "out-of-scope").length;

  console.log("\n  Koios parity — COMBINED stack (Worker ∪ bean-index Kupo/Ogmios/UtxoRPC/Rich)");
  console.log(`  total Koios endpoints      : ${KOIOS_ENDPOINTS.length}`);
  console.log(`  served by Worker alone      : ${workerServed}`);
  console.log(`  served by the whole stack   : ${served}   (covered ${covered}, partial ${partial})`);
  console.log(`  └─ of which only via bean-index: ${RECLASSIFIED.length}`);
  console.log(`  true backlog (feasible, no surface): ${trueBacklog}`);
  console.log(`  unserved & needs ledger/epoch state: ${none - trueBacklog} (+ out-of-scope)`);
  console.log("  per-category served/total (stack):");
  for (const cat of KOIOS_CATEGORIES) {
    const r = perCat.get(cat)!;
    const mark = r.served === r.total ? " ✓" : "";
    console.log(`    ${cat.padEnd(15)} ${r.served}/${r.total}${mark}`);
  }

  // Floors ratchet up only. Worker alone serves 19; the stack serves far more, and each landed
  // roadmap workstream bumps these. WS-1 (pool) 47→52, WS-2 (governance) 52→64, pool/account
  // aliases →67; backlog 33→13.
  assert.ok(served >= 81, `combined stack coverage regressed: ${served} < 81`);
  assert.ok(served > workerServed, "the stack must serve strictly more than the Worker alone");
  // The true feasible backlog is CLEARED: every Koios endpoint the substrate can serve is served
  // (Worker ∪ Kupo/Ogmios/UtxoRPC/Rich/N2C-LSQ); the rest are out-of-scope (boundary) or out-of-
  // substrate (feasible=no, with per-endpoint rationale). It must never grow back above 0.
  assert.equal(trueBacklog, 0, `true stack backlog must stay cleared, got ${trueBacklog}`);
});
