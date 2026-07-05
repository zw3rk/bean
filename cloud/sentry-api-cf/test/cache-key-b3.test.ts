// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// B3 (R5, denial-of-wallet): cache-key normalization + unknown-param rejection on the immutable
// content-addressed routes (lode/plan/kalxas-infra-hardening-blueprint.md). Cache-busting query
// strings must NOT multiply ClickHouse/origin misses. Written red-first (rule 9).

import { test } from "node:test";
import assert from "node:assert/strict";
import { cacheKeyFor, rejectUnknownImmutableParams } from "../src/worker.ts";

test("B3: cacheKeyFor drops unknown params — a cache-buster maps to the same key", () => {
  const busted = cacheKeyFor(new URL("https://x.test/v1/networks?network=preview&x=1&utm_source=z")).url;
  const clean = cacheKeyFor(new URL("https://x.test/v1/networks?network=preview")).url;
  assert.equal(busted, clean, "a ?x=/utm_ cache-buster must not change the cache key");
  assert.equal(clean, "https://x.test/v1/networks?network=preview");
});

test("B3: cacheKeyFor keeps allowlisted params order-independently; distinct values stay distinct", () => {
  const a = cacheKeyFor(new URL("https://x.test/v1/dex/pools?dex=MINSWAP_V2&network=preview")).url;
  const b = cacheKeyFor(new URL("https://x.test/v1/dex/pools?network=preview&dex=MINSWAP_V2")).url;
  assert.equal(a, b, "param order must not change the key (sorted)");
  const other = cacheKeyFor(new URL("https://x.test/v1/dex/pools?dex=MINSWAP_V2&network=preprod")).url;
  assert.notEqual(a, other, "a different network is a genuinely different response → different key");
});

test("B3: unknown param on an immutable route → 400; allowed params pass; non-immutable is untouched", () => {
  const bad = rejectUnknownImmutableParams(
    new URL("https://x.test/v1/block-contents?network=preview&hash=ab&evil=1"),
  );
  assert.equal(bad?.status, 400);

  const ok = rejectUnknownImmutableParams(new URL("https://x.test/v1/tx-detail?network=preview&hash=ab&tx=0"));
  assert.equal(ok, null);

  // Non-immutable analytics routes rely on cache-key normalization, not on a 400 (avoids breaking a
  // future param); so they are NOT rejected here.
  const analytics = rejectUnknownImmutableParams(new URL("https://x.test/v1/networks?network=preview&anything=1"));
  assert.equal(analytics, null);
});
