// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// +/- + injection-regression coverage for the pure /v1/chain SQL builders (src/chain-sql.ts). The
// builders never reach ClickHouse here — we assert on the emitted strings and on the guard's throw
// behaviour, so the anti-injection contract is pinned with zero Cloudflare/network dependency.

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  chainBlocksSql,
  chainForksSql,
  clampMinutes,
  settleDepthSql,
  validateNetwork,
} from "../src/chain-sql.ts";

// ── POSITIVE: a valid network produces well-formed, contract-shaped SQL ──────────────────────────

test("chainBlocksSql targets block_header_seen with the network literal and the right GROUP BY", () => {
  const sql = chainBlocksSql("preview", 30);
  assert.match(sql, /FROM sentry\.block_header_seen h/);
  assert.match(sql, /h\.network = 'preview'/); // the network literal, single-quoted
  assert.match(sql, /GROUP BY h\.block_hash/);
  assert.match(sql, /ORDER BY block_no ASC, slot_no ASC/);
  assert.ok(sql.includes("INTERVAL 30 MINUTE"), "minutes interpolated into the window");
  // Columns aliased exactly to the ChainBlockRow field names.
  for (const col of ["prev_hash", "slot_no", "block_no", "pool_id", "first_seen_ns", "sensors", "body_size"]) {
    assert.ok(sql.includes(`AS ${col}`), `aliases AS ${col}`);
  }
});

test("chainBlocksSql resolves the producer ticker/pool_name IN the window (pool_dim, network-scoped)", () => {
  // #2a: the chain window carries each block's ticker directly, so a producer OUTSIDE the top-100
  // /v1/pools panel still gets its ticker. The join is on the block's issuer_vkey_hash == pool_dim.pool_id
  // and is NETWORK-SCOPED (d.network = h.network), matching the schema's block_header_attributed view.
  const sql = chainBlocksSql("mainnet", 30);
  assert.match(sql, /LEFT JOIN/); // the window now joins the pool dimension
  assert.match(sql, /sentry\.pool_dim/);
  assert.match(sql, /d\.pool_id = h\.issuer_vkey_hash/); // key-space: issuer_vkey_hash == pool_dim.pool_id
  assert.match(sql, /d\.network = h\.network/); // network-scoped join
  assert.ok(sql.includes("AS ticker"), "selects the resolved ticker column");
  assert.ok(sql.includes("AS pool_name"), "selects the resolved pool_name column");
});

test("chainBlocksSql falls back to metadata_anchor for the ticker (schema/view fallback)", () => {
  // pool_dim.ticker is often '' (it is filled by the metadata_anchor join — see the schema comment +
  // block_header_attributed view). The window mirrors that fallback so coverage matches the view, not
  // the ticker-poorer top-100 /v1/pools panel (which joins pool_dim only).
  const sql = chainBlocksSql("mainnet", 30);
  assert.match(sql, /sentry\.metadata_anchor/);
  assert.match(sql, /anchor_kind = 'pool'/);
  assert.match(sql, /a\.subject_id = h\.issuer_vkey_hash/);
  // coalesce order: prefer a non-empty pool_dim ticker, else the metadata_anchor ticker, else ''.
  assert.match(sql, /coalesce\(nullIf\(d\.ticker, ''\), nullIf\(a\.ticker, ''\), ''\)/);
});

test("chainForksSql reads fork_branch roles for the network, bounded", () => {
  const sql = chainForksSql("preprod");
  assert.match(sql, /FROM sentry\.fork_branch/);
  assert.match(sql, /network = 'preprod'/);
  assert.match(sql, /ORDER BY tip_slot DESC LIMIT 200/);
});

test("chainForksSql does not read block_hashes (perf regression — that column 18s-timed out mainnet)", () => {
  // The `block_hashes` Array(String) column dominated the read — selecting it while sorting all of a
  // network's fork_branch rows was ~18 s on mainnet → the chain 502'd. Dropping it → ~9 ms. The chain
  // only needs branch_tip + role (winner tie-break + strand existence); the fork-tree panel carries
  // the per-block winner/loser detail.
  const sql = chainForksSql("mainnet");
  assert.ok(!sql.includes("block_hashes"), "block_hashes (the heavy column) must not be selected");
  assert.match(sql, /SELECT fork_anchor, branch_tip, role/);
  assert.match(sql, /ORDER BY tip_slot DESC LIMIT 200/);
});

test("settleDepthSql reads the settle_depth value from fork_events", () => {
  const sql = settleDepthSql("mainnet");
  assert.match(sql, /FROM sentry\.fork_events/);
  assert.match(sql, /network = 'mainnet'/);
  assert.match(sql, /value_name = 'settle_depth'/);
  assert.match(sql, /max\(value\) AS settle_depth/);
});

test("a hyphen/underscore network tag is accepted (magic_164, my-net)", () => {
  assert.equal(validateNetwork("magic_164"), "magic_164");
  assert.equal(validateNetwork("my-net"), "my-net");
  assert.match(chainBlocksSql("magic_164", 5), /h\.network = 'magic_164'/);
});

// ── clampMinutes: default, parse, and both clamp bounds ──────────────────────────────────────────

test("clampMinutes parses, defaults, and clamps to [1, 360]", () => {
  assert.equal(clampMinutes("45"), 45); // parses
  assert.equal(clampMinutes("x"), 30); // non-numeric → default
  assert.equal(clampMinutes(null), 30); // missing → default
  assert.equal(clampMinutes("-5"), 1); // below lower bound → 1
  assert.equal(clampMinutes("99999"), 360); // above upper bound → 360
  assert.equal(clampMinutes("0"), 1); // 0 → lower bound
});

// ── NEGATIVE / regression: validateNetwork is the injection gate — it MUST throw ─────────────────

test("validateNetwork throws on a SQL-injection payload", () => {
  assert.throws(() => validateNetwork("preview'; DROP TABLE x;--"));
});

test("validateNetwork throws on an empty string", () => {
  assert.throws(() => validateNetwork(""));
});

test("validateNetwork throws on an over-long (>32 char) tag", () => {
  assert.throws(() => validateNetwork("a".repeat(33)));
});

test("validateNetwork rejects quotes, spaces, semicolons and uppercase", () => {
  for (const bad of ["pre view", "PREVIEW", "net'", 'net"', "net;", "net/*", "preview\n"]) {
    assert.throws(() => validateNetwork(bad), `should reject ${JSON.stringify(bad)}`);
  }
});

test("every builder routes its network through the guard (injection cannot reach SQL)", () => {
  const payload = "x'; DROP TABLE sentry.events;--";
  assert.throws(() => chainBlocksSql(payload, 30));
  assert.throws(() => chainForksSql(payload));
  assert.throws(() => settleDepthSql(payload));
});
