// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// The claim RPC wire (matching bean's ClaimCodec, sentry-event):
//   request  = [network, [[kind, id], …]]               kind: TX=0, BLOCK=1
//   response = [[[id, decision, putUrl, expires], …]]    decision: SKIP=0, UPLOAD=1

import { CborReader, CborWriter } from "./cbor.ts";

export const TX = 0;
export const BLOCK = 1;
export const SKIP = 0;
export const UPLOAD = 1;

export interface ClaimItem {
  kind: number;
  id: Uint8Array;
}
export interface ClaimRequest {
  network: string;
  items: ClaimItem[];
}
export interface ClaimResult {
  id: Uint8Array;
  decision: number;
  putUrl: string;
  expires: number;
}

export function decodeClaimRequest(buf: Uint8Array): ClaimRequest {
  const r = new CborReader(buf);
  if (r.readArrayHeader() !== 2) throw new Error("claim: request arity");
  const network = r.readText();
  const n = r.readArrayHeader();
  const items: ClaimItem[] = [];
  for (let i = 0; i < n; i++) {
    if (r.readArrayHeader() !== 2) throw new Error("claim: item arity");
    items.push({ kind: r.readUInt(), id: r.readBytes() });
  }
  return { network, items };
}

export function encodeClaimResponse(results: ClaimResult[]): Uint8Array {
  const w = new CborWriter();
  w.writeArrayHeader(1);
  w.writeArrayHeader(results.length);
  for (const res of results) {
    w.writeArrayHeader(4);
    w.writeBytes(res.id);
    w.writeUInt(res.decision);
    w.writeText(res.putUrl);
    w.writeUInt(res.expires);
  }
  return w.toBytes();
}

export function kindName(kind: number): string {
  return kind === BLOCK ? "block" : "tx";
}
