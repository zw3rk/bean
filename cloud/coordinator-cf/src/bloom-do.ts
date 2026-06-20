// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// BloomDO — one Durable Object per network holding the live "known bodies" bloom, updated O(1) on
// each body PUT (no per-minute full-bucket R2 list → flat cost; see
// lode/research/bean-sentry/coordinator-bloom-cost.md, Approach C). It keeps the bloom in DO storage
// (survives eviction) and mirrors it to KV — debounced via a single alarm — so the GET read path is
// unchanged and edge-cached. The bloom bytes stay byte-identical to bean's BloomFilter.

import { BloomState } from "./bloom-state.ts";

// Default debounce window: batch ~this many ms of adds into one storage write + one KV mirror (tune
// via BLOOM_FLUSH_MS). A slightly stale bloom is safe — the claim RPC is authoritative, so a miss
// only costs an extra claim.
const DEFAULT_FLUSH_MS = 15_000;

const unhex = (s: string): Uint8Array => Uint8Array.from(s.match(/../g)!.map((h) => parseInt(h, 16)));

/** The slice of the Worker env the DO needs (structurally a subset of worker.ts's Env). */
interface BloomDoEnv {
  BLOOM_KV: KVNamespace;
  BLOOM_M?: string;
  BLOOM_K?: string;
  BLOOM_FLUSH_MS?: string;
}

export class BloomDO {
  private bloom: BloomState | null = null;

  constructor(
    private readonly state: DurableObjectState,
    private readonly env: BloomDoEnv,
  ) {
    // Defer the first request until the persisted bloom (if any) is reloaded — cold-start recovery
    // after eviction. DO storage is durable, so the bloom normally survives without an R2 re-list.
    this.state.blockConcurrencyWhile(async () => {
      const stored = await this.state.storage.get<Uint8Array>("bloom");
      const network = (await this.state.storage.get<string>("network")) ?? "";
      if (stored) this.bloom = BloomState.fromBytes(network, stored);
    });
  }

  async fetch(req: Request): Promise<Response> {
    const url = new URL(req.url);
    if (req.method === "POST" && url.pathname === "/add") {
      const { network, ids } = (await req.json()) as { network: string; ids: string[] };
      this.ensure(network);
      for (const idHex of ids) this.bloom!.add(unhex(idHex));
      await this.armFlush();
      return new Response(null, { status: 204 });
    }
    if (req.method === "GET" && url.pathname === "/snapshot") {
      if (!this.bloom) return new Response(null, { status: 404 });
      return new Response(this.bloom.snapshot(BigInt(Date.now())), {
        headers: { "content-type": "application/octet-stream" },
      });
    }
    return new Response("not found", { status: 404 });
  }

  /** Debounced flush: persist the bloom durably + mirror to KV (the edge-cached read path). */
  async alarm(): Promise<void> {
    if (!this.bloom || !this.bloom.dirty) return;
    const bytes = this.bloom.snapshot(BigInt(Date.now()));
    await this.state.storage.put("bloom", bytes);
    await this.env.BLOOM_KV.put(`bloom:${this.bloom.network}`, bytes);
    this.bloom.markFlushed();
  }

  private ensure(network: string): void {
    if (!this.bloom) {
      const m = parseInt(this.env.BLOOM_M ?? `${1 << 20}`, 10);
      const k = parseInt(this.env.BLOOM_K ?? "7", 10);
      this.bloom = BloomState.empty(network, m, k);
      void this.state.storage.put("network", network);
    } else if (!this.bloom.network) {
      this.bloom.network = network;
      void this.state.storage.put("network", network);
    }
  }

  private async armFlush(): Promise<void> {
    if ((await this.state.storage.getAlarm()) === null) {
      const delay = parseInt(this.env.BLOOM_FLUSH_MS ?? `${DEFAULT_FLUSH_MS}`, 10);
      await this.state.storage.setAlarm(Date.now() + delay);
    }
  }
}
