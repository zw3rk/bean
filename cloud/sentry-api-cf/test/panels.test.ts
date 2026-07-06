// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// +/- coverage for the pure aggregate-panel SQL builders (src/panels.ts) — the single source of
// truth shared by the REST routes (worker.ts) and the streaming hub's `panels` event. The builders
// never reach ClickHouse here: we assert on the emitted strings (each targets the right table/clause)
// and on the bundle shape. `fetchPanels` is exercised against a stubbed `query` env so its keying +
// the propagation no-data fallback are pinned without a network.

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  cntTokenSql,
  cntTokensSql,
  dexOhlcSql,
  dexOrderbookFillsSql,
  dexPairsSql,
  dexPoolsSql,
  dexTradesSql,
  dexVolumeSql,
  diffusionSql,
  doubleSpendsSql,
  fetchPanels,
  forkCountSql,
  forksSql,
  forkTreeSql,
  mempoolSql,
  mempoolObservedSql,
  mempoolRows,
  networksSql,
  nodeImplSql,
  poolsSql,
  propagationRecentSql,
  propagationSensorsSql,
  sensorsSql,
  txValidationRejectsSql,
  txValidationSummarySql,
  validateDex,
  validateWindowDays,
  validationSql,
} from "../src/panels.ts";

// ── POSITIVE: each builder emits SQL against its expected table/clause ────────────────────────────

test("networksSql aggregates per-network event/sensor counts from sentry.events", () => {
  const sql = networksSql();
  assert.match(sql, /FROM sentry\.events/);
  assert.match(sql, /GROUP BY network ORDER BY events DESC/);
  for (const col of ["events", "sensors", "latest"]) assert.ok(sql.includes(`AS ${col}`));
});

// ── C3 time-window tests — each windowed builder must contain its INTERVAL clause ────────────────

test("networksSql is windowed to 7 days (C3: 153 MB → tiny)", () => {
  const sql = networksSql();
  assert.match(sql, /WHERE observed_at > now\(\) - INTERVAL 7 DAY/);
});

test("poolsSql is windowed to 30 days (C3: 4.93 GB → ~500 MB)", () => {
  const sql = poolsSql();
  assert.match(sql, /AND observed_at > now\(\) - INTERVAL 30 DAY/);
  // Confirm the window is INSIDE the subquery where the event scan happens.
  assert.ok(sql.indexOf("INTERVAL 30 DAY") < sql.indexOf("LEFT JOIN"), "window clause precedes the JOIN");
});

test("sensorsSql is windowed to 24 hours (C3: 153 MB → tiny)", () => {
  const sql = sensorsSql();
  assert.match(sql, /WHERE observed_at > now\(\) - INTERVAL 24 HOUR/);
  // Network scoping: the time WHERE becomes an AND extension — confirm both forms are correct.
  const scopedSql = sensorsSql("preview");
  assert.match(scopedSql, /WHERE observed_at > now\(\) - INTERVAL 24 HOUR/);
  assert.match(scopedSql, /AND network = 'preview'/);
});

test("dexTradesSql is windowed to 7 days (C3: 2.47 GB → current-month partitions)", () => {
  // Without any filter: must use WHERE (no prior WHERE clause).
  const unfiltered = dexTradesSql(undefined, 25);
  assert.match(unfiltered, /WHERE observed_at > now\(\) - INTERVAL 7 DAY/);
  // With pair+net: the time predicate is appended with AND.
  const filtered = dexTradesSql("ada|cc.4d494e", 25, "preview");
  assert.match(filtered, /AND observed_at > now\(\) - INTERVAL 7 DAY/);
  // The pair/net filter appears BEFORE the time window.
  assert.ok(
    filtered.indexOf("pair =") < filtered.indexOf("INTERVAL 7 DAY"),
    "pair predicate precedes the time window",
  );
});

test("dexOhlcSql is windowed by default (90 days) and accepts a custom window (C3)", () => {
  const sql = dexOhlcSql("ada|cc.4d494e", 3600, "preview");
  assert.match(sql, /AND observed_at > now\(\) - INTERVAL 90 DAY/);
  const custom = dexOhlcSql("ada|cc.4d494e", 3600, "preview", 30);
  assert.match(custom, /AND observed_at > now\(\) - INTERVAL 30 DAY/);
  const maxWindow = dexOhlcSql("ada|cc.4d494e", 3600, undefined, 365);
  assert.match(maxWindow, /AND observed_at > now\(\) - INTERVAL 365 DAY/);
});

test("validateWindowDays accepts 1–365, rejects everything else", () => {
  assert.equal(validateWindowDays(1), 1);
  assert.equal(validateWindowDays(90), 90);
  assert.equal(validateWindowDays(365), 365);
  assert.throws(() => validateWindowDays(0), /invalid window/);
  assert.throws(() => validateWindowDays(-1), /invalid window/);
  assert.throws(() => validateWindowDays(366), /invalid window/);
  assert.throws(() => validateWindowDays(1.5), /invalid window/);
});

test("dexOhlcSql rejects a bad window param (injection guard via validateWindowDays)", () => {
  assert.throws(() => dexOhlcSql("ada|cc.4d494e", 3600, undefined, 0));
  assert.throws(() => dexOhlcSql("ada|cc.4d494e", 3600, undefined, 366));
  assert.throws(() => dexOhlcSql("ada|cc.4d494e", 3600, undefined, -5));
  assert.throws(() => dexOhlcSql("ada|cc.4d494e", 3600, undefined, 1.5));
});

test("forksSql requires a network — throws without one (C3: PK unused without network predicate)", () => {
  // With a valid network: uses WHERE network = '...' directly (PK-friendly).
  const sql = forksSql("preview");
  assert.match(sql, /WHERE network = 'preview'/);
  assert.match(sql, /ORDER BY slot_no DESC LIMIT 100/);
  // Without a network: must throw, not silently produce a full-scan query.
  assert.throws(() => forksSql(undefined as unknown as string), /invalid network/);
  // Injection guard still applies.
  assert.throws(() => forksSql("x'; DROP TABLE sentry.fork_events;--"), /invalid network/);
});

test("diffusionSql computes p50/p90/p99 spread quantiles over multi-sensor blocks (last hour)", () => {
  const sql = diffusionSql();
  assert.match(sql, /FROM sentry\.events\s+WHERE event_kind = 'block_header_seen'/);
  assert.match(sql, /INTERVAL 60 MINUTE/); // windowed — no longer an unbounded all-history scan
  assert.match(sql, /quantile\(0\.5\)\(spread_ms\)/);
  assert.match(sql, /quantile\(0\.99\)\(spread_ms\)/);
  assert.match(sql, /HAVING uniqExact\(sensor_id\) > 1/);
});

test("validationSql reads per-network verdict counters from block_validation_result", () => {
  const sql = validationSql();
  assert.match(sql, /FROM sentry\.block_validation_result/);
  for (const col of ["blocks", "txs", "accepted", "double_spent", "unresolved"]) {
    assert.ok(sql.includes(`AS ${col}`), `aliases AS ${col}`);
  }
});

test("poolsSql joins issuer-vkey block counts to sentry.pool_dim", () => {
  const sql = poolsSql();
  assert.match(sql, /sentry\.pool_dim/);
  assert.match(sql, /JSONExtractString\(payload, 'issuer_vkey_hash'\)/);
  assert.match(sql, /ORDER BY blocks DESC LIMIT 100/);
});

test("poolsSql collapses pool_dim per (network,pool) via argMax + joins on BOTH pool_id and network (#71 correctness)", () => {
  // pool_id is not network-unique, and pool_dim is a ReplacingMergeTree: the join must dedup to the
  // latest row per (network,pool) AND scope by network, else a stale/cross-network row bleeds a wrong
  // ticker into a mainnet pool. FINAL directly in a JOIN is a ClickHouse SYNTAX error (it 502'd live),
  // so we collapse with a per-(network,pool) argMax(…, valid_from_epoch) subquery — the same working
  // pattern chain-sql.ts uses — and keep the network predicate.
  const sql = poolsSql();
  assert.match(sql, /argMax\(ticker, valid_from_epoch\) AS ticker/);
  assert.match(sql, /FROM sentry\.pool_dim GROUP BY network, pool_id\) d/);
  assert.match(sql, /ON d\.pool_id = e\.pool_id AND d\.network = e\.network/);
});

test("sensorsSql aggregates per-sensor activity from sentry.events", () => {
  const sql = sensorsSql();
  assert.match(sql, /FROM sentry\.events/);
  assert.match(sql, /GROUP BY sensor_id ORDER BY events DESC/);
});

test("forksSql reads the recent fork feed from sentry.fork_events", () => {
  // forksSql now requires a network (C3: without it the PK is unused → full scan).
  const sql = forksSql("mainnet");
  assert.match(sql, /FROM sentry\.fork_events/);
  assert.match(sql, /ORDER BY slot_no DESC LIMIT 100/);
});

test("forkTreeSql collapses competing branches per (anchor, role) from fork_branch", () => {
  const sql = forkTreeSql();
  assert.match(sql, /FROM sentry\.fork_branch/);
  assert.match(sql, /HAVING uniqExactIf\(branch_tip, role = 'loser'\) >= 1/);
  assert.match(sql, /GROUP BY network, fork_anchor, role/);
});

test("forkCountSql counts distinct loser branch tips, recent + (when scoped) network-filtered", () => {
  const sql = forkCountSql("preview");
  assert.match(sql, /uniqExact\(branch_tip\) AS forks/);
  assert.match(sql, /role = 'loser'/);
  assert.match(sql, /AND network = 'preview'/);
  assert.ok(!sql.includes("block_hashes"), "stays cheap — no block_hashes read");
});

test("doubleSpendsSql splits fork-contention vs adversarial over tx_double_spend", () => {
  const sql = doubleSpendsSql();
  assert.match(sql, /FROM sentry\.tx_double_spend/);
  assert.match(sql, /AS fork_contention/);
  assert.match(sql, /AS adversarial/);
});

test("mempoolSql returns observed txs that are not yet in captured non-loser blocks (#61)", () => {
  const sql = mempoolSql("preview");
  assert.match(sql, /FROM sentry\.events/);
  assert.match(sql, /event_kind IN \('tx_id_seen', 'tx_body_seen'\)/);
  assert.match(sql, /INTERVAL 30 MINUTE/);
  assert.match(sql, /AND network = 'preview'/);
  assert.match(sql, /JSONExtractString\(payload, 'tx_id'\) AS tx_id/);
  assert.match(sql, /max\(observed_at\) AS last_seen/);
  assert.match(sql, /toUInt8\(1\) AS unconfirmed_filter_applied/);
  assert.match(sql, /GROUP BY tx_id/);
  assert.match(sql, /recent_blocks AS/);
  assert.match(sql, /event_kind = 'block_header_seen'/);
  assert.match(sql, /INTERVAL 120 MINUTE/);
  assert.match(sql, /loser_blocks AS/);
  assert.match(sql, /FROM sentry\.fork_branch/);
  assert.match(sql, /role = 'loser'/);
  assert.match(sql, /FROM sentry\.block_contents/);
  assert.match(sql, /arrayJoin\(tx_ids\) AS tx_id/);
  assert.match(sql, /block_hash IN \(SELECT block_hash FROM recent_blocks\)/);
  assert.match(sql, /block_hash NOT IN \(SELECT block_hash FROM loser_blocks\)/);
  assert.match(sql, /WHERE tx_id NOT IN \(SELECT tx_id FROM included\)/);
  assert.match(sql, /ORDER BY last_seen DESC\s+LIMIT 25/);
});

test("mempoolObservedSql is the bounded fallback for recent seen tx evidence", () => {
  const sql = mempoolObservedSql("mainnet");
  assert.match(sql, /FROM sentry\.tx_id_seen/);
  assert.match(sql, /FROM sentry\.events/);
  assert.match(sql, /event_kind = 'tx_body_seen'/);
  assert.match(sql, /INTERVAL 30 MINUTE/);
  assert.match(sql, /AND network = 'mainnet'/);
  assert.match(sql, /max\(observed_at\) AS last_seen/);
  assert.match(sql, /max\(have_body\) AS have_body/);
  assert.match(sql, /toUInt8\(0\) AS unconfirmed_filter_applied/);
  assert.doesNotMatch(sql, /block_contents/);
  assert.doesNotMatch(sql, /fork_branch/);
});

test("mempoolSql routes the network through the injection guard", () => {
  assert.throws(() => mempoolSql("x'; DROP TABLE sentry.events;--"));
  assert.throws(() => mempoolObservedSql("x'; DROP TABLE sentry.events;--"));
});

test("txValidationSummarySql / txValidationRejectsSql read tx_validation_result FINAL", () => {
  const summary = txValidationSummarySql();
  assert.match(summary, /FROM sentry\.tx_validation_result FINAL/);
  assert.match(summary, /countIf\(result = 'accept'\) AS accepts/);
  const rejects = txValidationRejectsSql();
  assert.match(rejects, /FROM sentry\.tx_validation_result FINAL/);
  assert.match(rejects, /SELECT network, tx_id, tip_slot, reject_reason, reject_class, settled/);
  assert.match(rejects, /WHERE result = 'reject' ORDER BY validated_at DESC LIMIT 25/);
  assert.doesNotMatch(rejects, /LIKE|position|match\(/i);
});

test("propagationRecentSql finds the latest >=4-sensor block; propagationSensorsSql interpolates hash/t0", () => {
  const recent = propagationRecentSql();
  assert.match(recent, /HAVING uniqExact\(sensor_id\) >= 4/);
  assert.match(recent, /INTERVAL 20 MINUTE/);
  const hash = "a".repeat(64);
  const sensors = propagationSensorsSql(hash, "123456");
  assert.ok(sensors.includes(`'${hash}'`), "block hash literal interpolated");
  assert.ok(sensors.includes("- 123456)"), "t0 interpolated into the offset math");
});

// ── PER-NETWORK scoping + injection guard (the conflation fix + the panels-too-heavy fix) ─────────

test("a network arg scopes every panel to that network", () => {
  assert.match(diffusionSql("preview"), /network = 'preview'/);
  assert.match(validationSql("preview"), /WHERE network = 'preview'/);
  assert.match(poolsSql("preview"), /AND network = 'preview'/);
  // sensorsSql: WHERE clause is now `observed_at > ...` so the network filter is an AND extension.
  assert.match(sensorsSql("preview"), /AND network = 'preview'/);
  assert.match(forksSql("preview"), /WHERE network = 'preview'/);
  assert.match(forkTreeSql("preview"), /network = 'preview'/);
  assert.match(doubleSpendsSql("preview"), /network = 'preview'/);
  assert.match(txValidationSummarySql("preview"), /WHERE network = 'preview'/);
  assert.match(txValidationRejectsSql("preview"), /AND network = 'preview'/);
  assert.match(propagationRecentSql("preview"), /AND network = 'preview'/);
});

test("no network arg → the global aggregate (no network filter)", () => {
  assert.ok(!validationSql().includes("network = '"), "validation stays global");
  // NOTE: forksSql now requires a network (see C3 test above) — it no longer has a global mode.
});

test("propagationRecentSql avoids the any(network)/WHERE-network collision when scoped (regression)", () => {
  // BUG: `any(network) AS network` + `AND network = '<net>'` → ClickHouse resolves `network` in WHERE
  // to the aggregate alias → Code 184 ILLEGAL_AGGREGATION, which rejected the whole panels bundle.
  const scoped = propagationRecentSql("preview");
  assert.ok(!scoped.includes("any(network)"), "scoped drops any(network) (no alias collision)");
  assert.match(scoped, /AND network = 'preview'/);
  assert.match(propagationRecentSql(), /any\(network\) AS network/); // global still emits it
});

test("a malicious network is rejected (injection guard via validateNetwork)", () => {
  assert.throws(() => diffusionSql("preview'; DROP TABLE x;--"));
  assert.throws(() => forkTreeSql("a".repeat(33)));
  assert.throws(() => doubleSpendsSql("'"));
});

// ── fetchPanels: bundle shape + the propagation no-data fallback (stubbed query) ──────────────────

/** A fake env (any shape) — the stub `query` ignores it; we just need the type to satisfy fetchPanels. */
const ENV = { CLICKHOUSE_URL: "x", CLICKHOUSE_USER: "x", CLICKHOUSE_PASSWORD: "x" };

test("fetchPanels returns only the kept panels (waterfall/forks/fork-tree retired)", async () => {
  assert.equal(typeof fetchPanels, "function");
  // Stub the network: every query returns an empty array.
  const origFetch = globalThis.fetch;
  globalThis.fetch = async () =>
    new Response(JSON.stringify({ data: [] }), { status: 200, headers: { "content-type": "application/json" } });
  try {
    const bundle = await fetchPanels(ENV);
    for (const key of ["networks", "diffusion", "validation", "pools", "sensors", "doubleSpends", "txValidation", "forkCount", "nodeImpl"]) {
      assert.ok(key in bundle, `bundle has key ${key}`);
    }
    // The retired panels' data must NOT be fetched anymore (the SPA no longer renders them).
    for (const gone of ["propagation", "forks", "forkTree"]) {
      assert.ok(!(gone in bundle), `bundle no longer carries ${gone}`);
    }
    // txValidation is the two-query {summary, rejects} shape.
    const tv = bundle.txValidation as { summary: unknown; rejects: unknown };
    assert.ok("summary" in tv && "rejects" in tv, "txValidation = {summary, rejects}");
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("fetchPanels is fail-soft when a panel query fails", async () => {
  const origFetch = globalThis.fetch;
  globalThis.fetch = async () => new Response("clickhouse unavailable", { status: 503 });
  try {
    const bundle = await fetchPanels(ENV, "mainnet");
    for (const key of [
      "networks",
      "diffusion",
      "validation",
      "pools",
      "sensors",
      "doubleSpends",
      "forkCount",
      "mempool",
      "nodeImpl",
    ]) {
      assert.deepEqual(bundle[key], [], `failed ${key} query falls back to []`);
    }
    assert.deepEqual(bundle.txValidation, { summary: [], rejects: [] });
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("fetchPanels live bundle avoids DEX/CNT metadata hot-path queries", async () => {
  const origFetch = globalThis.fetch;
  const sqlBodies: string[] = [];
  globalThis.fetch = async (_input, init) => {
    sqlBodies.push(String(init?.body ?? ""));
    return new Response(JSON.stringify({ data: [] }), { status: 200, headers: { "content-type": "application/json" } });
  };
  try {
    const bundle = await fetchPanels(ENV, "mainnet");
    for (const gone of ["dexPairs", "dexTrades", "dexVolume", "orderbook", "cntTokens"]) {
      assert.ok(!(gone in bundle), `stream panels bundle does not carry ${gone}`);
    }
    assert.ok(sqlBodies.length > 0, "captures ClickHouse panel SQL");
    for (const sql of sqlBodies) {
      assert.doesNotMatch(
        sql,
        /sentry\.(dex_pool_state|dex_swap|dex_orderbook_fill|cnt_asset|cnt_asset_metadata|asset_metadata|metadata_anchor)\b/,
        "stream bundle must not run DEX/CNT/metadata table queries",
      );
      assert.doesNotMatch(sql, /\b(oracle_metadata|logo|cip25|cip68)\b/i);
    }
    for (const sql of sqlBodies.filter((s) => !s.includes("GROUP BY network ORDER BY events DESC"))) {
      assert.match(sql, /network = 'mainnet'/, "network-scoped panel SQL stays per-network");
    }
  } finally {
    globalThis.fetch = origFetch;
  }
});

test("mempoolRows falls back to recent observed txs when precise filtering fails", async () => {
  const origFetch = globalThis.fetch;
  const calls: string[] = [];
  globalThis.fetch = async (_url, init) => {
    const sql = String(init?.body ?? "");
    calls.push(sql);
    if (/block_contents/.test(sql)) {
      return new Response("too slow", { status: 503 });
    }
    return new Response(
      JSON.stringify({
        data: [
          {
            tx_id: "ab".repeat(32),
            first_seen: "2026-06-26T11:59:00Z",
            last_seen: "2026-06-26T12:00:00Z",
            size_bytes: 0,
            sensors: 1,
            have_body: 0,
            unconfirmed_filter_applied: 0,
          },
        ],
      }),
      { status: 200, headers: { "content-type": "application/json" } },
    );
  };
  try {
    assert.deepEqual(await mempoolRows(ENV, "mainnet"), [
      {
        tx_id: "ab".repeat(32),
        first_seen: "2026-06-26T11:59:00Z",
        last_seen: "2026-06-26T12:00:00Z",
        size_bytes: 0,
        sensors: 1,
        have_body: 0,
        unconfirmed_filter_applied: 0,
      },
    ]);
    assert.equal(calls.length, 2);
    assert.match(calls[0], /block_contents/);
    assert.doesNotMatch(calls[1], /block_contents/);
  } finally {
    globalThis.fetch = origFetch;
  }
});

// ── DEX / CNT analytics builders (ADR-0028) ───────────────────────────────────────────────────────

test("dexPoolsSql reads the latest pool state (FINAL) from dex_pool_state", () => {
  const sql = dexPoolsSql();
  assert.match(sql, /FROM sentry\.dex_pool_state FINAL/);
  assert.match(sql, /toString\(reserve_a\) AS reserve_a/);
  assert.match(sql, /bid_fee_numerator/);
  assert.match(sql, /ask_fee_numerator/);
  assert.match(sql, /ORDER BY reserve_a DESC/);
});

test("dexPoolsSql scopes by network when given", () => {
  assert.match(dexPoolsSql("preview"), /WHERE network = 'preview'/);
});

test("dexPoolsSql can scope by a validated DEX", () => {
  const sql = dexPoolsSql("mainnet", "WINGRIDERS_V2");
  assert.match(sql, /WHERE network = 'mainnet' AND dex = 'WINGRIDERS_V2'/);
});

test("dexVolumeSql sums 7-day ADA volume + trades per pair", () => {
  const sql = dexVolumeSql();
  assert.match(sql, /FROM sentry\.dex_volume_daily/);
  assert.match(sql, /day >= today\(\) - 7/);
  assert.match(sql, /sum\(ada_volume\) AS volume_raw/);
  assert.match(sql, /GROUP BY network, pair/);
  assert.match(sql, /ORDER BY volume_raw DESC/);
});

test("dexVolumeSql uses dex_swap when scoped by DEX because the daily MV is pair-only", () => {
  const sql = dexVolumeSql("mainnet", "WINGRIDERS_V2");
  assert.match(sql, /FROM sentry\.dex_swap/);
  assert.match(sql, /toDate\(observed_at\) >= today\(\) - 7/);
  assert.match(sql, /AND network = 'mainnet'/);
  assert.match(sql, /AND dex = 'WINGRIDERS_V2'/);
  assert.match(sql, /'WINGRIDERS_V2' AS dex/);
  assert.doesNotMatch(sql, /any\(dex\) AS dex/);
  assert.match(sql, /sum\(ada_volume\) AS volume_raw/);
  assert.match(sql, /toString\(volume_raw\) AS ada_volume/);
  assert.match(sql, /ORDER BY volume_raw DESC/);
  assert.doesNotMatch(sql, /toString\(sum\(ada_volume\)\) AS ada_volume/);
  assert.doesNotMatch(sql, /ORDER BY sum\(ada_volume\)/);
  assert.match(sql, /GROUP BY network, pair/);
});

test("dexPairsSql aggregates latest pool states per pair", () => {
  const sql = dexPairsSql("preview");
  assert.match(sql, /FROM sentry\.dex_pool_state FINAL/);
  assert.match(sql, /GROUP BY network, asset_a, asset_b/);
  assert.match(sql, /AND network = 'preview'|WHERE network = 'preview'/);
});

test("dexPairsSql can scope by DEX and expose the filtered protocol", () => {
  const sql = dexPairsSql("mainnet", "WINGRIDERS_V2");
  assert.match(sql, /'WINGRIDERS_V2' AS dex/);
  assert.doesNotMatch(sql, /any\(dex\) AS dex/);
  assert.match(sql, /WHERE network = 'mainnet' AND dex = 'WINGRIDERS_V2'/);
  assert.match(sql, /GROUP BY network, asset_a, asset_b/);
  assert.doesNotMatch(sql, /GROUP BY network, asset_a, asset_b, dex/);
});

test("dexTradesSql returns recent swaps for a validated pair", () => {
  const sql = dexTradesSql("ada|cc.4d494e", 25, "preview");
  assert.match(sql, /FROM sentry\.dex_swap/);
  assert.match(sql, /WHERE pair = 'ada\|cc\.4d494e'/);
  assert.match(sql, /AND network = 'preview'/);
  for (const col of [
    "order_ref",
    "order_gross_input",
    "order_gross_output",
    "order_min_output",
    "order_payout",
    "order_fee_side",
  ]) {
    assert.ok(sql.includes(col), `selects ${col}`);
  }
  assert.match(sql, /ORDER BY slot_no DESC, tx_id DESC LIMIT 25/);
});

test("dexTradesSql can return global recent swaps without a pair filter", () => {
  const sql = dexTradesSql(undefined, 25, "preview");
  assert.match(sql, /FROM sentry\.dex_swap/);
  assert.doesNotMatch(sql, /pair =/);
  assert.match(sql, /WHERE network = 'preview'/);
  assert.match(sql, /ORDER BY slot_no DESC, tx_id DESC LIMIT 25/);
});

test("dexTradesSql rejects malformed direct pair inputs", () => {
  assert.throws(() => dexTradesSql("bad';drop", 25, "preview"));
});

test("dexTradesSql can scope by DEX", () => {
  const sql = dexTradesSql("ada|cc.4d494e", 25, "mainnet", "WINGRIDERS_V2");
  assert.match(sql, /WHERE pair = 'ada\|cc\.4d494e'/);
  assert.match(sql, /AND network = 'mainnet'/);
  assert.match(sql, /AND dex = 'WINGRIDERS_V2'/);
});

test("validateDex rejects SQL-bearing and lowercase DEX filters", () => {
  assert.equal(validateDex("WINGRIDERS_V2"), "WINGRIDERS_V2");
  assert.throws(() => validateDex("wingriders_v2"));
  assert.throws(() => validateDex("WINGRIDERS_V2';DROP"));
});

test("dexOrderbookFillsSql reads future order-book fills separately from dex_swap", () => {
  const sql = dexOrderbookFillsSql(50, "mainnet", "aa.4d494e|bb.55534441");
  assert.match(sql, /FROM sentry\.dex_orderbook_fill/);
  assert.match(sql, /AND network = 'mainnet'/);
  assert.match(sql, /AND pair = 'aa\.4d494e\|bb\.55534441'/);
  for (const col of [
    "order_ref",
    "fill_index",
    "order_version",
    "redeemer_action",
    "config_ref",
    "maker_fee",
    "taker_fee",
    "contained_fee",
    "payout_address",
    "oracle_metadata",
  ]) {
    assert.ok(sql.includes(col), `selects ${col}`);
  }
  assert.match(sql, /ORDER BY slot_no DESC, tx_id DESC, fill_index ASC LIMIT 50/);
  assert.doesNotMatch(sql, /dex_swap/);
});

test("dexOrderbookFillsSql can scope by DEX", () => {
  const sql = dexOrderbookFillsSql(50, "mainnet", "aa.4d494e|bb.55534441", "GENIUSYIELD");
  assert.match(sql, /FROM sentry\.dex_orderbook_fill/);
  assert.match(sql, /AND network = 'mainnet'/);
  assert.match(sql, /AND pair = 'aa\.4d494e\|bb\.55534441'/);
  assert.match(sql, /AND dex = 'GENIUSYIELD'/);
});

test("recent DEX SQL stays off request-time token metadata joins", () => {
  for (const [name, sql] of [
    ["dexVolumeSql", dexVolumeSql("mainnet", "WINGRIDERS_V2")],
    ["dexTradesSql", dexTradesSql("ada|cc.4d494e", 25, "mainnet", "WINGRIDERS_V2")],
    ["dexOrderbookFillsSql", dexOrderbookFillsSql(50, "mainnet", "aa.4d494e|bb.55534441", "GENIUSYIELD")],
  ] as const) {
    assert.doesNotMatch(
      sql,
      /sentry\.(cnt_asset|cnt_asset_metadata|asset_metadata|metadata_anchor)\b/,
      `${name} must not join token metadata tables on the hot recent-fill path`,
    );
  }
});

test("dexOhlcSql buckets dex_swap into OHLC candles with a float price", () => {
  const sql = dexOhlcSql("ada|cc.4d494e", 3600, "preview");
  assert.match(sql, /intDiv\(slot_no, 3600\) \* 3600 AS bucket/);
  assert.match(sql, /argMin\(price, slot_no\) AS open/);
  assert.match(sql, /argMax\(price, slot_no\) AS close/);
  assert.match(sql, /WHERE pair = 'ada\|cc\.4d494e'/);
  assert.match(sql, /AND network = 'preview'/);
});

// E2 (M-6): both `pair`-interpolating builders MUST self-guard, not merely rely on the caller. Every
// other builder throws in-builder on a SQL-bearing arg (validateDexPair/Dex/Network); these two were
// the last raw interpolations. Call each directly with a malicious pair and assert it throws BEFORE
// emitting SQL — mirroring `dexTradesSql rejects malformed direct pair inputs`.
test("dexOhlcSql self-guards the pair (throws on injection, never emits SQL)", () => {
  assert.throws(() => dexOhlcSql("x' OR '1'='1", 3600, "preview"));
  assert.throws(() => dexOhlcSql("bad';DROP TABLE sentry.dex_swap;--", 3600));
});

test("dexOrderbookFillsSql self-guards the pair (throws on injection, never emits SQL)", () => {
  assert.throws(() => dexOrderbookFillsSql(50, "mainnet", "x' OR '1'='1"));
  assert.throws(() => dexOrderbookFillsSql(50, undefined, "bad';DROP TABLE sentry.dex_orderbook_fill;--"));
});

test("cntTokensSql ranks the token registry by holders then supply", () => {
  const sql = cntTokensSql();
  assert.match(sql, /top AS \(/);
  assert.match(sql, /FROM sentry\.cnt_asset FINAL/);
  assert.match(sql, /toString\(a\.supply\) AS supply/);
  for (const col of ["holder_count", "ticker", "decimals", "name"]) assert.ok(sql.includes(col), col);
  for (const col of ["metadata_sources", "name_source", "ticker_source", "decimals_source"]) {
    assert.ok(sql.includes(col), `selects compact provenance field ${col}`);
  }
  for (const col of ["description", "url", "logo", "image", "media_type", "properties_sources"]) {
    assert.doesNotMatch(sql, new RegExp(`\\b${col}\\b`), `${col} stays out of the public CNT list route`);
  }
  assert.match(sql, /ORDER BY holder_count DESC, supply DESC LIMIT 100/);
});

test("cntTokenSql selects one asset by policy + name", () => {
  const sql = cntTokenSql("a".repeat(56), "4d494e");
  for (const col of ["ticker", "decimals", "name"]) assert.ok(sql.includes(col), col);
  for (const col of ["metadata_sources", "name_source", "ticker_source", "decimals_source"]) {
    assert.ok(sql.includes(col), `selects compact provenance field ${col}`);
  }
  assert.match(sql, /FROM sentry\.cnt_asset_metadata FINAL/);
  assert.match(sql, /WHERE policy_id = 'a{56}' AND asset_name = '4d494e'/);
  assert.match(sql, /ON m\.network = a\.network AND m\.policy_id = a\.policy_id AND m\.asset_name = a\.asset_name/);
  assert.match(sql, /LIMIT 1/);
});

test("cntTokensSql ranks the bounded token page before joining metadata for only those keys", () => {
  const listSql = cntTokensSql("mainnet");
  assert.match(listSql, /WITH top AS \(/);
  assert.match(listSql, /FROM sentry\.cnt_asset FINAL\s+WHERE network = 'mainnet'/);
  assert.match(listSql, /ORDER BY holder_count DESC, supply DESC LIMIT 100/);
  assert.match(
    listSql,
    /FROM sentry\.cnt_asset_metadata FINAL\s+WHERE \(network, policy_id, asset_name\) IN \(SELECT network, policy_id, asset_name FROM top\)/,
  );
  assert.match(listSql, /LEFT JOIN md m ON m\.network = a\.network AND m\.policy_id = a\.policy_id AND m\.asset_name = a\.asset_name/);
  assert.match(listSql, /ORDER BY a\.holder_count DESC, a\.supply DESC/);
  assert.doesNotMatch(listSql, /FROM sentry\.cnt_asset_metadata FINAL\s*\)/, "metadata CTE must have a key-bounded WHERE");
});

test("cntTokenSql joins metadata by exact network/policy/name and avoids cross-network bleed", () => {
  const entitySql = cntTokenSql("a".repeat(56), "4d494e", "mainnet");
  assert.match(entitySql, /asset AS \(/);
  assert.match(entitySql, /FROM sentry\.cnt_asset FINAL/);
  assert.match(entitySql, /FROM sentry\.cnt_asset_metadata FINAL/);
  assert.match(entitySql, /WHERE policy_id = 'a{56}' AND asset_name = '4d494e' AND network = 'mainnet'/);
  assert.match(entitySql, /ON m\.network = a\.network AND m\.policy_id = a\.policy_id AND m\.asset_name = a\.asset_name/);
  assert.doesNotMatch(entitySql, /ON m\.policy_id = a\.policy_id AND m\.asset_name = a\.asset_name(?! AND m\.network)/);
});

test("CNT metadata joins expose only compact provenance fields, not heavy/raw payloads", () => {
  for (const [name, sql] of [
    ["cntTokensSql", cntTokensSql("mainnet")],
    ["cntTokenSql", cntTokenSql("a".repeat(56), "4d494e", "mainnet")],
  ] as const) {
    assert.match(sql, /sentry\.cnt_asset_metadata\b/, `${name} reads the bounded PF-43 metadata table`);
    for (const col of [
      "metadata_sources",
      "name_source",
      "ticker_source",
      "decimals_source",
      "slot_no",
      "block_no",
      "tx_id",
      "reference_tx_id",
      "reference_index",
    ]) {
      assert.ok(sql.includes(col), `${name} selects compact metadata/provenance field ${col}`);
    }
    for (const raw of ["description", "url", "logo", "image", "media_type", "properties_sources", "oracle_metadata"]) {
      assert.doesNotMatch(sql, new RegExp(`\\b${raw}\\b`, "i"), `${name} must not serve heavy/raw metadata ${raw}`);
    }
  }
});

test("CNT metadata joins preserve cnt_asset registry fields when no metadata row matches", () => {
  for (const [name, sql] of [
    ["cntTokensSql", cntTokensSql("mainnet")],
    ["cntTokenSql", cntTokenSql("a".repeat(56), "4d494e", "mainnet")],
  ] as const) {
    assert.match(sql, /if\(m\.policy_id = '', a\.ticker,/, `${name} falls back to cnt_asset ticker`);
    assert.match(sql, /if\(m\.policy_id = '', a\.decimals,/, `${name} falls back to cnt_asset decimals`);
    assert.match(sql, /if\(m\.policy_id = '', a\.name,/, `${name} falls back to cnt_asset name`);
    assert.doesNotMatch(sql, /coalesce\(m\.(ticker|decimals|name), a\./, `${name} avoids ClickHouse LEFT JOIN defaults`);
  }
});

// ── DEX pair price (decimal-adjusted) ────────────────────────────────────────────────────────────

test("dexPairsSql includes decimal-adjusted price_ab and price_ba via cnt_asset LEFT JOIN", () => {
  const sql = dexPairsSql("preview");
  // Both price directions present
  assert.match(sql, /AS price_ab/);
  assert.match(sql, /AS price_ba/);
  // Per-side decimal columns
  assert.match(sql, /AS dec_a/);
  assert.match(sql, /AS dec_b/);
  // Summary approx flag
  assert.match(sql, /AS price_approx/);
  // CNT registry lookup for decimals — index-scoped to ONLY the pair assets via the
  // (network,policy_id,asset_name) primary key (a whole-table cnt_asset FINAL GROUP BY over the ~10M-row
  // registry blew the Worker's ClickHouse timeout → 502). Two LEFT JOINs on the `dec` CTE, one per side.
  assert.match(sql, /FROM sentry\.cnt_asset\b/);
  assert.doesNotMatch(sql, /FROM sentry\.cnt_asset\s+FINAL\b/);
  assert.doesNotMatch(sql, /sentry\.(cnt_asset_metadata|asset_metadata|metadata_anchor)\b/);
  assert.match(sql, /WHERE \(network, policy_id, asset_name\) IN/);
  assert.match(sql, /LEFT JOIN dec ta ON ta\.network = p\.network AND ta\.asset_id = p\.asset_a/);
  assert.match(sql, /LEFT JOIN dec tb ON tb\.network = p\.network AND tb\.asset_id = p\.asset_b/);
  // ADA/lovelace hardcoded to 6 decimals — never looked up in the registry
  assert.match(sql, /IN \('lovelace', 'ada'\)/);
  // Zero-reserve guard so we never divide by zero
  assert.match(sql, /reserve_a_raw > 0/);
  assert.match(sql, /reserve_b_raw > 0/);
  // Float64 for numeric stability across large reserve values
  assert.match(sql, /toFloat64/);
  // Decimal factor via pow(10, ...)
  assert.match(sql, /pow\(10/);
});

test("dexPairsSql approx flag detects LEFT JOIN miss (unknown token decimals)", () => {
  const sql = dexPairsSql("mainnet");
  // The approx flag checks for an unmatched LEFT JOIN (ta.asset_id = '' is the default for no-match)
  assert.match(sql, /ta\.asset_id = ''/);
  assert.match(sql, /tb\.asset_id = ''/);
  assert.match(sql, /dec_a_approx/);
  assert.match(sql, /dec_b_approx/);
});

test("dexPairsSql still passes existing structural checks after adding price columns", () => {
  const sql = dexPairsSql("preview");
  assert.match(sql, /FROM sentry\.dex_pool_state FINAL/);
  assert.match(sql, /GROUP BY network, asset_a, asset_b/);
  assert.match(sql, /WHERE network = 'preview'/);

  const withDex = dexPairsSql("mainnet", "WINGRIDERS_V2");
  assert.match(withDex, /'WINGRIDERS_V2' AS dex/);
  assert.doesNotMatch(withDex, /any\(dex\) AS dex/);
  assert.match(withDex, /WHERE network = 'mainnet' AND dex = 'WINGRIDERS_V2'/);
  assert.match(withDex, /GROUP BY network, asset_a, asset_b/);
  assert.doesNotMatch(withDex, /GROUP BY network, asset_a, asset_b, dex/);
});

// ── node-implementation fingerprinting (task #69) ─────────────────────────────────────────────────

/**
 * nodeImplSql groups block_header_seen by (network, protocol_major, protocol_minor) so the
 * observatory can attribute blocks to node implementations: minor 0=cardano-node, 67=bean, 69=dingo.
 * Live-forward-only until the historical backfill (task #70) lands.
 */
test("nodeImplSql groups block_header_seen by protocol version to attribute blocks to node impls", () => {
  const sql = nodeImplSql();
  assert.match(sql, /FROM sentry\.block_header_seen/);
  assert.match(sql, /protocol_major/);
  assert.match(sql, /protocol_minor/);
  assert.match(sql, /count\(\) .*blocks/);
  assert.match(sql, /GROUP BY/);
  assert.match(sql, /ORDER BY blocks DESC/);
});

test("nodeImplSql scopes to a single network when given", () => {
  const sql = nodeImplSql("preview");
  assert.match(sql, /WHERE network = 'preview'/);
  assert.doesNotMatch(nodeImplSql(), /WHERE network/);
});

test("nodeImplSql rejects a malicious network (injection guard)", () => {
  assert.throws(() => nodeImplSql("x'; DROP TABLE sentry.block_header_seen;--"), /invalid network/);
});

test("fetchPanels bundle includes nodeImpl panel", async () => {
  const origFetch = globalThis.fetch;
  globalThis.fetch = async () =>
    new Response(JSON.stringify({ data: [] }), { status: 200, headers: { "content-type": "application/json" } });
  try {
    const bundle = await fetchPanels(ENV);
    assert.ok("nodeImpl" in bundle, "bundle carries nodeImpl panel");
  } finally {
    globalThis.fetch = origFetch;
  }
});
