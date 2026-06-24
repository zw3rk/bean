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
