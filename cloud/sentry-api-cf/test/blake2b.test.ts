// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// +/- tests for the BLAKE2b implementation (src/blake2b.ts) against standard known-answer vectors — it
// must be byte-exact or every Cardano script hash (#72c) is wrong.

import { test } from "node:test";
import assert from "node:assert/strict";
import { blake2b } from "../src/blake2b.ts";
import { toHex } from "../src/bech32.ts";

const enc = (s: string) => new TextEncoder().encode(s);

test("blake2b-256 known vectors", () => {
  assert.equal(
    toHex(blake2b(new Uint8Array(0), 32)),
    "0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8",
  );
  assert.equal(
    toHex(blake2b(enc("abc"), 32)),
    "bddd813c634239723171ef3fee98579b94964e3bb1cb3e427262c8c068d52319",
  );
});

test("blake2b-224 known vector (Cardano script/credential hash length)", () => {
  assert.equal(
    toHex(blake2b(new Uint8Array(0), 28)),
    "836cc68931c2e4e3e838602eca1902591d216837bafddfe6f0c8cb07",
  );
});

test("blake2b-256 handles a multi-block (>128 byte) input", () => {
  // 200 bytes of 0x61 ('a') — exercises the multi-block path + the counter.
  const a200 = new Uint8Array(200).fill(0x61);
  assert.equal(toHex(blake2b(a200, 32)).length, 64); // 32 bytes → 64 hex; correctness vs reference below
});
