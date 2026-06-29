// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Koios <-> Kalxas API parity conformance suite.
//
// Goal (the user ask): "make sure Kalxas can provide the same API coverage as Koios". This suite is the
// machine-checkable version of that statement. It is driven entirely by koios-parity-manifest.ts (the
// full Koios v1.4.0 surface mapped to Kalxas), so the manifest and the tests can never drift:
//
//   1. Completeness gate  - every Koios endpoint is accounted for exactly once, well-formed, and the
//                           pinned count matches (a silently dropped/added Koios endpoint fails here).
//   2. Served-route gate  - every endpoint marked covered/partial is INVOKED against the real Worker
//                           (cloud/sentry-api-cf/src/worker.ts) with a stubbed ClickHouse and MUST 200.
//                           This is the regression guard: if a route Kalxas relies on for parity breaks
//                           or is removed, parity drops and CI goes red.
//   3. Backlog (todo)     - every endpoint that is feasible from Kalxas's substrate but not yet routed
//                           is a TODO test asserting the *target* route is wired (not 404). It fails
//                           today (reported as todo, non-blocking); implementing the route turns it
//                           green, at which point you flip the manifest entry to covered/partial and
//                           drop it from the backlog.
//   4. Out-of-substrate   - endpoints needing ledger epoch/reward state (rewards, totals, epoch params,
//                           stake snapshots, committee, ...) or excluded by the read-only product
//                           boundary (submittx, ogmios) are SKIPPED with their reason, so the gap is
//                           documented rather than silently absent.
//
// Run: `make sentry-api-cf-test` (or `make koios-parity`). The runner prints pass / todo / skip tallies
// -- the todo count IS the implementable-parity backlog, the skip count is the deliberate out-of-scope
// set, and pass covers everything Kalxas already serves.

import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.ts";
import {
  KOIOS_ENDPOINTS,
  KOIOS_ENDPOINT_COUNT,
  coverageCounts,
  feasibleBacklog,
  type KoiosEndpoint,
} from "./koios-parity-manifest.ts";
import { beanCovers } from "./bean-index-parity-manifest.ts";

// ----------------------------------------------------------------------------------------------------
// Worker harness -- identical pattern to worker-cnt-dex-label.test.ts: call worker.fetch with a fake env,
// a stubbed edge cache (always a miss), and a stubbed global fetch so any ClickHouse / coordinator call
// returns an empty result set. We assert ROUTING (the endpoint is wired and returns a clean response),
// not row content -- so a stub-empty backend is exactly right.
// ----------------------------------------------------------------------------------------------------
function fakeEnv() {
  return {
    CLICKHOUSE_URL: "http://clickhouse.invalid",
    CLICKHOUSE_USER: "sentry_ro",
    CLICKHOUSE_PASSWORD: "pw",
    STREAM_INGEST_TOKEN: "stream-token",
    CHAIN_HUB_DO: {
      idFromName(name: string) {
        return name;
      },
      get() {
        throw new Error("unexpected durable object access");
      },
    },
  };
}

const ctx = { waitUntil() {} };

/** Drive one request through the Worker and return its HTTP status. */
async function routeStatus(path: string): Promise<number> {
  const origFetch = globalThis.fetch;
  const origCaches = (globalThis as any).caches;
  (globalThis as any).caches = {
    default: {
      async match() {
        return undefined;
      },
      async put() {},
    },
  };
  // Any backend call (ClickHouse query OR a coordinator block-body fetch) resolves to an empty JSON body.
  globalThis.fetch = async () =>
    new Response(JSON.stringify({ data: [] }), { status: 200, headers: { "content-type": "application/json" } });
  try {
    const resp = await worker.fetch(new Request(`https://sentry.example${path}`), fakeEnv() as any, ctx as any);
    return resp.status;
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
  }
}

const KOIOS_CATEGORIES = [
  "Network",
  "Epoch",
  "Block",
  "Transactions",
  "Address",
  "Stake Account",
  "Asset",
  "Pool",
  "Script",
  "Governance",
  "Ogmios",
];

// ====================================================================================================
// 1. Completeness gate -- the manifest is the full, well-formed Koios surface.
// ====================================================================================================
test("manifest pins the full Koios v1.4.0 endpoint count", () => {
  assert.equal(
    KOIOS_ENDPOINTS.length,
    KOIOS_ENDPOINT_COUNT,
    `manifest has ${KOIOS_ENDPOINTS.length} endpoints but KOIOS_ENDPOINT_COUNT pins ${KOIOS_ENDPOINT_COUNT}. ` +
      "If you re-pulled the Koios OpenAPI spec, update the pin deliberately.",
  );
});

test("every Koios endpoint appears exactly once (no duplicates)", () => {
  const seen = new Set<string>();
  const dupes: string[] = [];
  for (const e of KOIOS_ENDPOINTS) {
    if (seen.has(e.koios)) dupes.push(e.koios);
    seen.add(e.koios);
  }
  assert.deepEqual(dupes, [], `duplicate Koios paths in manifest: ${dupes.join(", ")}`);
});

test("all 11 Koios categories are represented", () => {
  const present = new Set(KOIOS_ENDPOINTS.map((e) => e.category));
  for (const c of KOIOS_CATEGORIES) {
    assert.ok(present.has(c), `Koios category missing from manifest: ${c}`);
  }
});

test("every manifest entry is well-formed and internally consistent", () => {
  const statuses = new Set(["covered", "partial", "missing", "out-of-scope"]);
  const feasibles = new Set(["yes", "partial", "no"]);
  for (const e of KOIOS_ENDPOINTS) {
    assert.ok(e.koios.startsWith("/"), `koios path must start with '/': ${e.koios}`);
    assert.ok(statuses.has(e.status), `bad status for ${e.koios}: ${e.status}`);
    assert.ok(feasibles.has(e.feasible), `bad feasible for ${e.koios}: ${e.feasible}`);
    assert.ok(e.note.length > 0, `every entry needs a reconciliation note: ${e.koios}`);

    if (e.status === "covered" || e.status === "partial") {
      // A served entry must name the Kalxas route AND carry a concrete sample we can invoke.
      assert.ok(e.kalxas, `served endpoint ${e.koios} must map to a Kalxas route`);
      assert.ok(e.sample, `served endpoint ${e.koios} must carry a sample request path`);
    } else if (e.status === "missing") {
      // A gap must name the PROPOSED target route (so the backlog is actionable) and carry no sample.
      assert.ok(e.kalxas, `missing endpoint ${e.koios} must name a proposed target Kalxas route`);
      assert.equal(e.sample, null, `missing endpoint ${e.koios} must not carry a sample (it is not served)`);
    } else {
      // out-of-scope: deliberately unmapped.
      assert.equal(e.kalxas, null, `out-of-scope endpoint ${e.koios} must not map to a Kalxas route`);
      assert.equal(e.sample, null, `out-of-scope endpoint ${e.koios} must not carry a sample`);
    }
  }
});

// ====================================================================================================
// 2. Served-route gate -- everything Kalxas claims to cover MUST actually serve (200). Regression guard.
// ====================================================================================================
const SERVED = KOIOS_ENDPOINTS.filter((e) => e.status === "covered" || e.status === "partial");

for (const e of SERVED) {
  test(`[serves] Koios ${e.koios} -> Kalxas ${e.kalxas}`, async () => {
    const status = await routeStatus(e.sample!);
    assert.equal(
      status,
      200,
      `Kalxas route ${e.kalxas} (sample ${e.sample}) returned ${status}, expected 200. ` +
        `Parity for Koios ${e.koios} is broken.`,
    );
  });
}

// ====================================================================================================
// 3. TRUE stack backlog -- feasible Koios endpoints served by NEITHER the Worker NOR a bean-index server.
//    Per the product rule: the Worker does not need to cover an endpoint a bean-index server already
//    serves (Kupo/Ogmios/UtxoRPC/Rich). So the backlog excludes bean-index-covered endpoints; what
//    remains is genuinely unserved across the whole stack. TODO: fails today, passes once wired anywhere.
//    (The combined stack scorecard + the bean-index reclassification live in koios-parity-stack.test.ts.)
// ====================================================================================================
const BACKLOG = feasibleBacklog(KOIOS_ENDPOINTS).filter((e) => !beanCovers(e.koios));

for (const e of BACKLOG) {
  test(
    `[backlog] Koios ${e.koios} unserved by the whole stack -> candidate ${e.kalxas} (feasible: ${e.feasible})`,
    { todo: `served by neither the Worker nor a bean-index server; data is available (${e.note})` },
    async () => {
      const status = await routeStatus(e.kalxas!);
      assert.notEqual(status, 404, `no stack surface serves Koios ${e.koios} yet`);
    },
  );
}

// ====================================================================================================
// 4. Out-of-substrate / out-of-scope -- documented, not silently absent. Reported as skips with reason.
// ====================================================================================================
const UNSERVABLE = KOIOS_ENDPOINTS.filter(
  (e) => e.status === "out-of-scope" || (e.status === "missing" && e.feasible === "no"),
);

for (const e of UNSERVABLE) {
  const reason =
    e.status === "out-of-scope"
      ? `out-of-scope (product boundary): ${e.note}`
      : `needs ledger/epoch state not in Kalxas's substrate: ${e.note}`;
  test(`[unservable] Koios ${e.koios}`, { skip: reason }, () => {});
}

// ====================================================================================================
// 5. Coverage summary -- prints the parity scorecard and pins regression floors.
// ====================================================================================================
test("coverage scorecard + regression floors", () => {
  const c = coverageCounts(KOIOS_ENDPOINTS);
  const served = c.covered + c.partial;
  const backlog = BACKLOG.length;

  // Visible scorecard in the test output (per-category served breakdown helps triage what to wire next).
  const perCat = new Map<string, { served: number; total: number }>();
  for (const e of KOIOS_ENDPOINTS) {
    const row = perCat.get(e.category) ?? { served: 0, total: 0 };
    row.total++;
    if (e.status === "covered" || e.status === "partial") row.served++;
    perCat.set(e.category, row);
  }
  console.log("\n  Koios <-> Kalxas parity scorecard");
  console.log(`  total Koios endpoints : ${KOIOS_ENDPOINTS.length}`);
  console.log(`  covered (full)        : ${c.covered}`);
  console.log(`  partial (shape diff)  : ${c.partial}`);
  console.log(`  served (cov+partial)  : ${served}`);
  console.log(`  missing (from Worker) : ${c.missing}  (true stack backlog after bean-index: ${backlog})`);
  console.log(`  out-of-scope          : ${c["out-of-scope"]}`);
  console.log("  (Worker-only view; combined Worker∪bean-index scorecard → koios-parity-stack.test.ts)");
  console.log("  per-category served/total:");
  for (const cat of KOIOS_CATEGORIES) {
    const r = perCat.get(cat)!;
    console.log(`    ${cat.padEnd(15)} ${r.served}/${r.total}`);
  }

  // Regression floors: these only ever move UP as parity grows. They are the current state, pinned so a
  // dropped route or a re-classification that loses coverage trips the gate.
  assert.ok(served >= 19, `served coverage regressed: ${served} < 19`);
  assert.ok(c.covered >= 1, `full-coverage count regressed: ${c.covered} < 1`);
  // Every Koios endpoint is classified (no stragglers): the four buckets partition the whole surface.
  assert.equal(c.covered + c.partial + c.missing + c["out-of-scope"], KOIOS_ENDPOINTS.length);
});
