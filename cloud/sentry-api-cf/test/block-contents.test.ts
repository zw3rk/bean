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
import { readFileSync } from "node:fs";
import { decodeBlockContents, decodeTxDetail } from "../src/block-contents.ts";
import { blake2b } from "../src/blake2b.ts";
import { toHex } from "../src/bech32.ts";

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
const arrIndef = (...items: number[][]): number[] => [0x9f, ...items.flat(), 0xff]; // indefinite-length array
const bname = (s: string): number[] => [...major(2, s.length), ...Array.from(s, (c) => c.charCodeAt(0))]; // asset name bytes
const nint = (v: number): number[] => major(1, -v - 1); // CBOR negative int (burn amount): encodes -(arg+1)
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
const block = (bodySize: number, txBodies: number[], witnessSets: number[] = arr()): number[] =>
  arr(U(7), arr(arr(headerBody(bodySize), bstr(4)), txBodies, witnessSets, map(), arr()));

// witness-set pieces — the decoder only COUNTS elements, so the innards just need to be skippable.
const nativeScript = (): number[] => arr(U(0), bstr(2)); // [tag, keyhash]
const plutusScript = (): number[] => bstr(4); // a script is a bytestring
const datum = (): number[] => U(42); // plutus_data — any CBOR item
// Conway redeemers are a MAP { [tag,index] => [data, ex_units] } (Babbage used an array of redeemers).
const redeemerMap = (n: number): number[] =>
  map(...Array.from({ length: n }, (_, i): [number[], number[]] => [arr(U(0), U(i)), arr(U(99), arr(U(1), U(1)))]));
// witness_set keys: 1=native, 3=plutus_v1, 4=plutus_data(datums, set), 5=redeemers, 6=plutus_v2, 7=plutus_v3.
const witnessSet = (w: {
  native?: number;
  plutusV1?: number;
  plutusV2?: number;
  datums?: number;
  redeemers?: number;
}): number[] => {
  const pairs: [number[], number[]][] = [];
  if (w.native) pairs.push([U(1), arr(...Array.from({ length: w.native }, nativeScript))]);
  if (w.plutusV1) pairs.push([U(3), arr(...Array.from({ length: w.plutusV1 }, plutusScript))]);
  if (w.datums) pairs.push([U(4), set(...Array.from({ length: w.datums }, datum))]);
  if (w.redeemers) pairs.push([U(5), redeemerMap(w.redeemers)]);
  if (w.plutusV2) pairs.push([U(6), arr(...Array.from({ length: w.plutusV2 }, plutusScript))]);
  return map(...pairs);
};

test("decodeBlockContents reads era, body size, tx count, and per-tx in/out/fee (set-tagged inputs)", () => {
  const tx0 = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(500)]);
  const tx1 = map([U(0), set(txIn(), txIn(), txIn())], [U(1), arr(txOut(), txOut())], [U(2), U(700)]);
  const stored = new Uint8Array(tag24(block(1234, arr(tx0, tx1))));

  const c = decodeBlockContents(stored);
  assert.equal(c.era, 7);
  assert.equal(c.bodySize, 1234);
  assert.equal(c.txCount, 2);
  assert.deepEqual(c.txs.map(({ sizeBytes, ...t }) => t), [
    { inputs: 1, outputs: 1, fee: 500, nativeScripts: 0, plutusScripts: 0, datums: 0, redeemers: 0 },
    { inputs: 3, outputs: 2, fee: 700, nativeScripts: 0, plutusScripts: 0, datums: 0, redeemers: 0 },
  ]);
});

test("decodeBlockContents handles a zero-tx block", () => {
  const c = decodeBlockContents(new Uint8Array(tag24(block(99, arr()))));
  assert.equal(c.txCount, 0);
  assert.deepEqual(c.txs.map(({ sizeBytes, ...t }) => t), []);
  assert.equal(c.bodySize, 99);
});

test("decodeBlockContents skips unrelated tx_body fields (e.g. key 3 ttl) without losing alignment", () => {
  const tx = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(170000)], [U(3), U(999)]); // +ttl
  const c = decodeBlockContents(new Uint8Array(tag24(block(50, arr(tx)))));
  assert.deepEqual(c.txs.map(({ sizeBytes, ...t }) => t), [
    { inputs: 1, outputs: 1, fee: 170000, nativeScripts: 0, plutusScripts: 0, datums: 0, redeemers: 0 },
  ]);
});

// ── #55: peek into the witness sets — native/plutus scripts, datums, redeemers per tx ──────────────

test("decodeBlockContents counts witness native/plutus scripts, datums, redeemers per tx", () => {
  const tx = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(500)]);
  // 2 native + 1 plutus_v1 + 1 plutus_v2 scripts (→ plutusScripts 2), 3 datums, 2 redeemers (Conway map).
  const wset = witnessSet({ native: 2, plutusV1: 1, plutusV2: 1, datums: 3, redeemers: 2 });
  const c = decodeBlockContents(new Uint8Array(tag24(block(1234, arr(tx), arr(wset)))));
  assert.deepEqual(c.txs.map(({ sizeBytes, ...t }) => t), [
    { inputs: 1, outputs: 1, fee: 500, nativeScripts: 2, plutusScripts: 2, datums: 3, redeemers: 2 },
  ]);
});

test("decodeBlockContents keeps tx↔witness alignment across txs (a script tx + a plain payment)", () => {
  const tx0 = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(500)]);
  const tx1 = map([U(0), set(txIn(), txIn())], [U(1), arr(txOut())], [U(2), U(700)]);
  const ws0 = witnessSet({ plutusV2: 1, redeemers: 1 }); // tx0 spends a script
  const ws1 = witnessSet({}); // tx1 is a plain payment — empty witness set
  const c = decodeBlockContents(new Uint8Array(tag24(block(50, arr(tx0, tx1), arr(ws0, ws1)))));
  assert.deepEqual(c.txs.map(({ sizeBytes, ...t }) => t), [
    { inputs: 1, outputs: 1, fee: 500, nativeScripts: 0, plutusScripts: 1, datums: 0, redeemers: 1 },
    { inputs: 2, outputs: 1, fee: 700, nativeScripts: 0, plutusScripts: 0, datums: 0, redeemers: 0 },
  ]);
});

test("decodeBlockContents keeps tx in/out/fee even when a witness set is malformed (best-effort)", () => {
  // A witness_set whose native-scripts value is a RESERVED additional-info byte (ai 28) the reader
  // rejects → the witness walk throws; the already-decoded tx_body must survive (counts stay 0), not
  // sink the whole block. (ai 31 / indefinite is now VALID after #62, so we use a genuinely reserved ai.)
  const tx = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(500)]);
  const brokenWs = [...major(4, 1), ...major(5, 1), ...U(1), 0x1c]; // [ {1: <reserved ai 28 — unsupported>} ]
  const c = decodeBlockContents(new Uint8Array(tag24(block(50, arr(tx), brokenWs))));
  assert.deepEqual(c.txs.map(({ sizeBytes, ...t }) => t), [
    { inputs: 1, outputs: 1, fee: 500, nativeScripts: 0, plutusScripts: 0, datums: 0, redeemers: 0 },
  ]);
});

// ── #62: indefinite-length arrays (Cardano nodes stream tx_bodies / witness_sets that way) ──────────

test("decodeBlockContents reads INDEFINITE-length transaction_bodies + witness_sets (#62 regression class)", () => {
  const tx0 = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(500)]);
  const tx1 = map([U(0), set(txIn(), txIn())], [U(1), arr(txOut())], [U(2), U(700)]);
  const stored = new Uint8Array(
    tag24(block(1234, arrIndef(tx0, tx1), arrIndef(witnessSet({ plutusV2: 1, redeemers: 1 }), witnessSet({})))),
  );
  const c = decodeBlockContents(stored);
  assert.equal(c.era, 7);
  assert.equal(c.bodySize, 1234);
  assert.equal(c.txCount, 2);
  assert.deepEqual(c.txs.map(({ sizeBytes, ...t }) => t), [
    { inputs: 1, outputs: 1, fee: 500, nativeScripts: 0, plutusScripts: 1, datums: 0, redeemers: 1 },
    { inputs: 2, outputs: 1, fee: 700, nativeScripts: 0, plutusScripts: 0, datums: 0, redeemers: 0 },
  ]);
});

test("decodeBlockContents decodes real mainnet block 13,593,799 (indefinite tx_bodies) — #62 regression", () => {
  // The exact block that threw "not decodable": its transaction_bodies is an indefinite-length array.
  const hex = readFileSync(new URL("./fixtures/block62.hex", import.meta.url), "utf8").trim();
  const bytes = Uint8Array.from(hex.match(/../g)!.map((h) => parseInt(h, 16)));
  const c = decodeBlockContents(bytes);
  assert.equal(c.era, 7);
  assert.equal(c.bodySize, 26392);
  assert.equal(c.txCount, 27);
  // spot-check the in/out/fee of a few txs (verified out-of-band against the raw body).
  assert.deepEqual([c.txs[0].inputs, c.txs[0].outputs, c.txs[0].fee], [2, 2, 171837]);
  assert.deepEqual([c.txs[1].inputs, c.txs[1].outputs, c.txs[1].fee], [4, 4, 646367]);
  assert.deepEqual([c.txs[2].inputs, c.txs[2].outputs, c.txs[2].fee], [1, 2, 168493]);
  assert.deepEqual([c.txs[26].inputs, c.txs[26].outputs, c.txs[26].fee], [2, 2, 186363]);
});

// ── #67: per-transaction size (tx_body bytes + witness_set bytes) ──────────────────────────────────

test("decodeBlockContents reports per-tx size = tx_body bytes + witness_set bytes (#67)", () => {
  const txBody = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(500)]);
  const ws = witnessSet({ plutusV2: 1, redeemers: 1 });
  const c = decodeBlockContents(new Uint8Array(tag24(block(99, arr(txBody), arr(ws)))));
  // exact: the decoder consumes exactly the tx_body map + the witness_set map bytes.
  assert.equal(c.txs[0].sizeBytes, txBody.length + ws.length);
  assert.ok(txBody.length > 0 && ws.length > 0);
});

test("per-tx sizes sum to a sensible fraction of the real block body (#67 on block 13,593,799)", () => {
  const hex = readFileSync(new URL("./fixtures/block62.hex", import.meta.url), "utf8").trim();
  const c = decodeBlockContents(Uint8Array.from(hex.match(/../g)!.map((h) => parseInt(h, 16))));
  const total = c.txs.reduce((a, t) => a + t.sizeBytes, 0);
  // the body is mostly tx_bodies + witness_sets (+ a little aux/array overhead) → a large fraction.
  assert.ok(total > 20000 && total <= c.bodySize, `total tx bytes ${total} vs bodySize ${c.bodySize}`);
});

// ── #68: decodeTxDetail — input refs, output addr+value, redeemers (the "expand a tx" view) ─────────

test("decodeTxDetail reads input refs, output addr+value, and redeemers (#68)", () => {
  const tx = map([U(0), set(txIn(), txIn())], [U(1), arr(txOut(), txOut())], [U(2), U(500)]);
  const ws = witnessSet({ redeemers: 1 }); // 1 Conway-map redeemer: key [tag 0, idx 0], ex_units [1,1]
  const d = decodeTxDetail(new Uint8Array(tag24(block(1234, arr(tx), arr(ws)))), 0);
  assert.equal(d.index, 0);
  assert.deepEqual(d.ins, ["1111#0", "1111#0"]); // both txIn() fixtures are tx_id 0x1111, index 0
  assert.equal(d.outs.length, 2);
  assert.ok(d.outs[0].addr.startsWith("addr1"), d.outs[0].addr); // addr header 0x11 → mainnet nibble
  assert.equal(d.outs[0].coin, 1_000_000);
  assert.deepEqual(d.outs[0].tokens, []); // a plain ada-only output
  assert.deepEqual(d.mint, []); // no mint field
  assert.deepEqual(d.reds, [{ purpose: 0, index: 0, action: -1, mem: 1, cpu: 1 }]); // U(99) data is not a Constr
});

test("decodeTxDetail reads redeemer target index + data Constr action (#72)", () => {
  const constr2 = [...major(6, 123), ...arr()]; // plutus_data tag 123 = Constr 2 (no fields)
  const red = map([arr(U(0), U(1)), arr(constr2, arr(U(7), U(9)))]); // {[spend, idx 1] => [Constr2, [mem 7, cpu 9]]}
  const ws = map([U(5), red]); // witness_set with just redeemers (key 5)
  const tx = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(500)]);
  const d = decodeTxDetail(new Uint8Array(tag24(block(1, arr(tx), arr(ws)))), 0);
  assert.deepEqual(d.reds, [{ purpose: 0, index: 1, action: 2, mem: 7, cpu: 9 }]);
});

test("decodeTxDetail computes witness script type/size/blake2b-224 hash (#72c)", () => {
  const ws = witnessSet({ native: 1, plutusV2: 1 });
  const tx = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(500)]);
  const d = decodeTxDetail(new Uint8Array(tag24(block(1, arr(tx), arr(ws)))), 0);
  assert.equal(d.scripts.length, 2);
  const pv2 = d.scripts.find((s) => s.type === "plutus_v2");
  assert.equal(pv2.size, 4); // plutusScript() = bstr(4) → 4-byte body
  assert.equal(pv2.hash, toHex(blake2b(new Uint8Array([0x02, 0x11, 0x11, 0x11, 0x11]), 28))); // lang ‖ body
  const nat = d.scripts.find((s) => s.type === "native");
  assert.equal(nat.size, 5); // nativeScript() = [0x82,0x00,0x42,0x11,0x11]
  assert.match(nat.hash, /^[0-9a-f]{56}$/);
});

test("decodeTxDetail decodes the actual tokens in an output value (#72)", () => {
  // output value = [coin, { policy => { asset: 5, asset: 7 } }] → 2 real token entries.
  const txOutMA = arr(bstr(2), arr(U(1_000_000), map([bstr(4), map([bname("BEAN"), U(5)], [bname("BEAN2"), U(7)])])));
  const tx = map([U(0), set(txIn())], [U(1), arr(txOutMA)], [U(2), U(500)]);
  const d = decodeTxDetail(new Uint8Array(tag24(block(1, arr(tx), arr(witnessSet({}))))), 0);
  assert.equal(d.outs[0].coin, 1_000_000);
  assert.equal(d.outs[0].tokens.length, 2);
  assert.deepEqual(d.outs[0].tokens[0], { policy: "11111111", name: "BEAN", amount: 5 });
  assert.deepEqual(d.outs[0].tokens[1], { policy: "11111111", name: "BEAN2", amount: 7 });
});

test("decodeTxDetail reads the mint field — minted (+) and burned (−) tokens (#72)", () => {
  const mint = map([bstr(4), map([bname("BEAN"), U(10)], [bname("OLD"), nint(-3)])]);
  const tx = map([U(0), set(txIn())], [U(1), arr(txOut())], [U(2), U(500)], [U(9), mint]);
  const d = decodeTxDetail(new Uint8Array(tag24(block(1, arr(tx), arr(witnessSet({}))))), 0);
  assert.equal(d.mint.length, 2);
  assert.deepEqual(d.mint[0], { policy: "11111111", name: "BEAN", amount: 10 });
  assert.deepEqual(d.mint[1], { policy: "11111111", name: "OLD", amount: -3 });
});

test("decodeTxDetail on real mainnet block 13,593,799 — a script tx's flows + redeemers (#68)", () => {
  const hex = readFileSync(new URL("./fixtures/block62.hex", import.meta.url), "utf8").trim();
  const bytes = Uint8Array.from(hex.match(/../g)!.map((h) => parseInt(h, 16)));
  const d = decodeTxDetail(bytes, 1); // tx1: 4 inputs, 4 outputs, 4 redeemers (a Plutus spend)
  assert.equal(d.index, 1);
  assert.equal(d.ins.length, 4);
  assert.equal(d.outs.length, 4);
  assert.ok(d.outs.every((o) => o.addr.startsWith("addr1") && o.coin > 0), JSON.stringify(d.outs));
  assert.equal(d.reds.length, 4);
  assert.ok(d.reds.every((rd) => rd.cpu > 0 && rd.mem > 0), JSON.stringify(d.reds));
  assert.ok(d.scripts.length >= 1 && /^[0-9a-f]{56}$/.test(d.scripts[0].hash), JSON.stringify(d.scripts));
});

test("decodeBlockContents throws on truncated input (the caller reports not-decodable)", () => {
  assert.throws(() => decodeBlockContents(new Uint8Array([0xd8, 0x18, 0x43, 0x82, 0x07])));
});
