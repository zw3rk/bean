// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// +/- tests for the bech32 encoder (src/bech32.ts) used to render Cardano output addresses (#68).

import { test } from "node:test";
import assert from "node:assert/strict";
import { assetName, bech32Encode, encodeAddress } from "../src/bech32.ts";

// ── POSITIVE: BIP-173 reference checksums (empty data) ────────────────────────────────────────────

test("bech32Encode matches BIP-173 reference vectors", () => {
  assert.equal(bech32Encode("a", new Uint8Array(0)), "a12uel5l");
  assert.equal(bech32Encode("?", new Uint8Array(0)), "?1ezyfcl");
});

// ── POSITIVE: Cardano addresses pick the prefix from the network-id nibble ────────────────────────

test("encodeAddress: mainnet network nibble → addr1…, testnet → addr_test1…", () => {
  // Shelley payment address: header byte high nibble = type (0 here), low nibble = network id.
  const mainnet = new Uint8Array([0x01, ...new Array(56).fill(0xab)]); // network 1
  assert.ok(encodeAddress(mainnet).startsWith("addr1"), encodeAddress(mainnet));
  const testnet = new Uint8Array([0x00, ...new Array(56).fill(0xab)]); // network 0
  assert.ok(encodeAddress(testnet).startsWith("addr_test1"), encodeAddress(testnet));
});

test("encodeAddress emits only bech32 charset after the prefix", () => {
  const addr = new Uint8Array([0x01, ...Array.from({ length: 56 }, (_, i) => i & 0xff)]);
  assert.match(encodeAddress(addr), /^addr1[qpzry9x8gf2tvdw0s3jn54khce6mua7l]+$/);
});

// ── NEGATIVE / edge: Byron + empty + odd input never throw ────────────────────────────────────────

test("encodeAddress: Byron (type 8) → hex marker, empty → empty string", () => {
  assert.ok(encodeAddress(new Uint8Array([0x82, 0xd8, 0x18])).startsWith("byron:"));
  assert.equal(encodeAddress(new Uint8Array(0)), "");
});

test("assetName strips valid CIP-67 labels before rendering printable names", () => {
  assert.equal(assetName(Uint8Array.from([0x00, 0x0d, 0xe1, 0x40, ...Buffer.from("terafab")])), "terafab");
  assert.equal(assetName(Uint8Array.from([0x00, 0x14, 0xdf, 0x10, ...Buffer.from("USDM")])), "USDM");
});

test("assetName keeps invalid CIP-67-looking prefixes as hex", () => {
  assert.equal(assetName(Uint8Array.from([0x00, 0x14, 0xdf, 0x11, ...Buffer.from("USDM")])), "0014df115553444d");
});
