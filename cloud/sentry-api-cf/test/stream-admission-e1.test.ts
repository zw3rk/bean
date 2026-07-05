// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// E1 (H-1) — /v1/stream admission control: a per-DO (per-network) cap on concurrent live-feed clients,
// so an unauthenticated connection flood can't pin Worker/DO cost. Red-first (rule 9). The over-cap
// path returns 429 BEFORE any SSE/WS machinery, so it is testable with a mock DurableObjectState.

import { test } from "node:test";
import assert from "node:assert/strict";
import { ChainHubDO } from "../src/chain-hub-do.ts";

/** A ChainHubDO whose broadcast roster already holds `wsCount` parked WebSockets. */
function hubWithClients(wsCount: number): ChainHubDO {
  const state = {
    blockConcurrencyWhile: async (fn: () => Promise<void>) => {
      await fn();
    },
    storage: {
      async get() {
        return "preview";
      },
      async put() {},
    },
    getWebSockets: () => new Array(wsCount).fill({}),
  };
  return new ChainHubDO(state as any, {} as any);
}

test("E1: an SSE connect at the client cap is rejected with 429 + Retry-After", async () => {
  const hub = hubWithClients(256); // == MAX_CLIENTS
  const resp = await hub.fetch(new Request("https://do/v1/stream?network=preview"));
  assert.equal(resp.status, 429);
  assert.equal(resp.headers.get("retry-after"), "30");
});

test("E1: a WebSocket upgrade at the client cap is also rejected with 429 (before accept)", async () => {
  const hub = hubWithClients(300); // over cap
  const resp = await hub.fetch(
    new Request("https://do/v1/stream?network=preview", { headers: { Upgrade: "websocket" } }),
  );
  assert.equal(resp.status, 429);
});
