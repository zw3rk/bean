// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// +/- tests for the minimal Conway-block walker (src/block-contents.ts). We build synthetic blocks with
// a tiny definite-length CBOR encoder so the structure (era / header_body[6] = body size / set-tagged
// inputs / per-tx in,out,fee) is pinned without shipping a multi-KB real-block fixture. The decoder is
// validated against a REAL coordinator body in the live verification (make ...-deploy + curl).

import { test } from "node:test";
import assert from "node:assert/strict";
import { decodeBlockContents } from "../src/block-contents.ts";

// ── a tiny DEFINITE-length CBOR encoder, only for building test blocks ─────────────────────────────
const U = (n: number): number[] => {
  if (n < 24) return [n];
  if (n < 256) return [0x18, n];
  if (n < 65536) return [0x19, n >> 8, n & 0xff];
  return [0x1a, (n >>> 24) & 0xff, (n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff];
};
const major = (m: number, n: number): number[] => {
  const u = U(n);
  u[0] |= m << 5;
  return u;
};
const bstr = (len: number): number[] => [...major(2, len), ...new Array(len).fill(0x11)];
const arr = (...items: number[][]): number[] => [...major(4, items.length), ...items.flat()];
const map = (...pairs: [number[], number[]][]): number[] => [
  ...major(5, pairs.length),
  ...pairs.flatMap(([k, v]) => [...k, ...v]),
];
const set = (...items: number[][]): number[] => [0xd9, 0x01, 0x02, ...arr(...items)]; // tag 258 + array
const tag24 = (item: number[]): number[] => [0xd8, 0x18, ...major(2, item.length), ...item]; // tag24(bstr)

const txIn = (): number[] => arr(bstr(2), U(0)); // [tx_id, index]
const txOut = (): number[] => arr(bstr(2), U(1_000_000)); // [address, coin]
const headerBody = (bodySize: number): number[] =>
  arr(
    U(100), // 0 block_no
    U(200), // 1 slot
    bstr(2), // 2 prev_hash
    bstr(2), // 3 issuer_vkey
    bstr(2), // 4 vrf_vkey
    arr(bstr(2), bstr(2)), // 5 vrf_result
    U(bodySize), // 6 block_body_size
    bstr(2), // 7 block_body_hash
    arr(bstr(2), U(0), U(0), bstr(2)), // 8 operational_cert
    arr(U(11), U(0)), // 9 protocol_version
  );
const block = (bodySize: number, txBodies: number[]): number[] =>
  arr(U(7), arr(arr(headerBody(bodySize), bstr(4)), txBodies, arr(), map(), arr()));

test("decodeBlockContents reads era, body size, tx count, and per-tx in/out/fee (set-tagged inputs)", () => {
  const tx0 = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(500)]);
  const tx1 = map([U(0), set(txIn(), txIn(), txIn())], [U(1), arr(txOut(), txOut())], [U(2), U(700)]);
  const stored = new Uint8Array(tag24(block(1234, arr(tx0, tx1))));

  const c = decodeBlockContents(stored);
  assert.equal(c.era, 7);
  assert.equal(c.bodySize, 1234);
  assert.equal(c.txCount, 2);
  assert.deepEqual(c.txs, [
    { inputs: 1, outputs: 1, fee: 500 },
    { inputs: 3, outputs: 2, fee: 700 },
  ]);
});

test("decodeBlockContents handles a zero-tx block", () => {
  const c = decodeBlockContents(new Uint8Array(tag24(block(99, arr()))));
  assert.equal(c.txCount, 0);
  assert.deepEqual(c.txs, []);
  assert.equal(c.bodySize, 99);
});

test("decodeBlockContents skips unrelated tx_body fields (e.g. key 3 ttl) without losing alignment", () => {
  const tx = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(170000)], [U(3), U(999)]); // +ttl
  const c = decodeBlockContents(new Uint8Array(tag24(block(50, arr(tx)))));
  assert.deepEqual(c.txs, [{ inputs: 1, outputs: 1, fee: 170000 }]);
});

test("decodeBlockContents throws on truncated input (the caller reports not-decodable)", () => {
  assert.throws(() => decodeBlockContents(new Uint8Array([0xd8, 0x18, 0x43, 0x82, 0x07])));
});
