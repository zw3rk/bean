// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// ChainHubDO — the per-network live-chain streaming hub (ADR-0026). One Durable Object per network
// holds the recent chain window in memory, computes the spine + reorg diff ONCE server-side (the
// shared ChainModel), and fans out Server-Sent Events to every connected observatory client — so all
// clients agree and a late joiner gets a consistent snapshot.
//
// This file is the SKELETON (task #13): SSE connect → an `init` snapshot (the server-side layout) →
// a heartbeat, with an in-memory client registry and an alarm loop that lapses when nobody is
// watching (zero cost unwatched). The incremental poll → diff → `block`/`reorg`/`settle` broadcast
// (B-v1, task #14) and the Last-Event-ID resume ring (task #15) layer onto the seams left here.

import { buildLayout } from "./chain-model.ts";
import { chainBlocksSql, chainForksSql, settleDepthSql } from "./chain-sql.ts";
import { query, type ClickhouseEnv } from "./clickhouse.ts";
import type { ChainBlockRow, ForkBranchRow, ChainResponse, ChainLayout } from "./chain-types.ts";

const ALARM_MS = 2_000; // alarm cadence — the poll lands here in #14; the skeleton just heartbeats
const HEARTBEAT_MS = 15_000; // SSE comment keepalive (stops intermediaries idling the connection out)
const WINDOW_MINUTES = 30; // the recent window the hub holds (~90 blocks at ~20 s/block)
const DEFAULT_SETTLE_DEPTH = 12; // K fallback when the network has no settle_depth event yet

/** The env the hub needs — ClickHouse creds only (a structural subset of the Worker Env). */
export type ChainHubEnv = ClickhouseEnv;

// ── SSE framing (pure, unit-tested) ────────────────────────────────────────────────────────────

/**
 * Format one Server-Sent Event frame: `event: <type>\n[id: <seq>\n]data: <json>\n\n`. The optional
 * `id` is the per-network monotonic sequence the client echoes via Last-Event-ID to resume (#15).
 * Pure string assembly — kept exported so the wire format is testable without the workers runtime.
 */
export function sseFrame(event: string, data: unknown, id?: number): string {
  const idLine = id === undefined ? "" : `id: ${id}\n`;
  return `event: ${event}\n${idLine}data: ${JSON.stringify(data)}\n\n`;
}

/** Format an SSE comment (`: <text>\n\n`) — used for the heartbeat; ignored by EventSource. */
export function sseComment(text: string): string {
  return `: ${text}\n\n`;
}

/** An empty layout for a network we have no data for yet (keeps the stream working offline). */
export function emptyLayout(network: string): ChainLayout {
  return { network, blocks: [], spine: [], tip: null, minBlockNo: 0, maxBlockNo: 0 };
}

// ── the Durable Object ───────────────────────────────────────────────────────────────────────────

export class ChainHubDO {
  private network = "";
  private seq = 0; // per-network monotonic event id (Last-Event-ID resume, #15)
  private layout: ChainLayout | null = null; // the current server-side spine authority
  private settleDepth = DEFAULT_SETTLE_DEPTH;
  private lastHeartbeat = 0;
  private readonly clients = new Set<WritableStreamDefaultWriter<Uint8Array>>();
  private readonly enc = new TextEncoder();

  constructor(
    private readonly state: DurableObjectState,
    private readonly env: ChainHubEnv,
  ) {}

  /** A client opening the SSE stream: register it, send `init`, ensure the alarm loop is running. */
  async fetch(req: Request): Promise<Response> {
    const url = new URL(req.url);
    const net = url.searchParams.get("network");
    if (net) this.network = net;

    // The SSE pipe: the readable goes to the client; we keep the writer to push frames.
    const { readable, writable } = new TransformStream<Uint8Array, Uint8Array>();
    const writer = writable.getWriter();
    this.clients.add(writer);

    // Send the current snapshot as `init` immediately (lazily refreshed from ClickHouse).
    void this.sendInit(writer);
    // Heartbeat/poll loop (poll body lands in #14); started only while ≥1 client is connected.
    void this.ensureAlarm();
    // Drop the client when the request is aborted (browser navigated away / connection closed).
    req.signal.addEventListener("abort", () => this.drop(writer));

    return new Response(readable, {
      headers: {
        "content-type": "text/event-stream; charset=utf-8",
        "cache-control": "no-store, no-transform",
        connection: "keep-alive",
        "access-control-allow-origin": "*",
      },
    });
  }

  /**
   * The alarm loop. While ≥1 client is connected: (#14 will poll ClickHouse, diff, and broadcast
   * deltas here) — the skeleton sends a periodic heartbeat and reschedules. With zero clients the
   * alarm simply lapses (we do not reschedule), so an unwatched hub costs nothing.
   */
  async alarm(): Promise<void> {
    if (this.clients.size === 0) return; // nobody watching → let the alarm lapse
    const now = Date.now();
    if (now - this.lastHeartbeat >= HEARTBEAT_MS) {
      await this.broadcast(sseComment("hb"));
      this.lastHeartbeat = now;
    }
    await this.scheduleAlarm();
  }

  // ── internals ───────────────────────────────────────────────────────────────────────────────

  /** Send the `init` snapshot to one writer — the full current layout + settle depth + seq. */
  private async sendInit(writer: WritableStreamDefaultWriter<Uint8Array>): Promise<void> {
    let layout = this.layout;
    let depth = this.settleDepth;
    if (!layout) {
      try {
        await this.refresh(); // populates this.layout + this.settleDepth from ClickHouse
        layout = this.layout;
        depth = this.settleDepth;
      } catch {
        // ClickHouse unreachable (e.g. local dev) → an empty init, so the stream still works.
        layout = emptyLayout(this.network);
        depth = DEFAULT_SETTLE_DEPTH;
      }
    }
    await this.writeTo(
      writer,
      sseFrame("init", { network: this.network, settleDepth: depth, layout }, this.seq),
    );
  }

  /** Query the recent window and run the server-side ChainModel; updates this.layout/settleDepth. */
  private async refresh(): Promise<ChainLayout> {
    const [blocks, forks, depthRows] = await Promise.all([
      query(this.env, chainBlocksSql(this.network, WINDOW_MINUTES)) as Promise<ChainBlockRow[]>,
      query(this.env, chainForksSql(this.network)) as Promise<ForkBranchRow[]>,
      query(this.env, settleDepthSql(this.network)) as Promise<Array<{ settle_depth: number }>>,
    ]);
    this.settleDepth = Number(depthRows[0]?.settle_depth) || DEFAULT_SETTLE_DEPTH;
    const resp: ChainResponse = {
      network: this.network,
      settle_depth: this.settleDepth,
      blocks,
      forks,
    };
    this.layout = buildLayout(resp);
    return this.layout;
  }

  /** Broadcast a frame to every connected client; a write failure drops that client. */
  private async broadcast(frame: string): Promise<void> {
    const bytes = this.enc.encode(frame);
    await Promise.all([...this.clients].map((w) => this.writeBytes(w, bytes)));
  }

  private async writeTo(w: WritableStreamDefaultWriter<Uint8Array>, frame: string): Promise<void> {
    await this.writeBytes(w, this.enc.encode(frame));
  }

  private async writeBytes(w: WritableStreamDefaultWriter<Uint8Array>, bytes: Uint8Array): Promise<void> {
    try {
      await w.write(bytes);
    } catch {
      this.drop(w); // the client is gone — forget it
    }
  }

  /** Forget a client (on disconnect or a failed write); best-effort close. */
  private drop(w: WritableStreamDefaultWriter<Uint8Array>): void {
    if (!this.clients.delete(w)) return;
    void w.close().catch(() => {});
  }

  private async ensureAlarm(): Promise<void> {
    if ((await this.state.storage.getAlarm()) === null) await this.scheduleAlarm();
  }

  private async scheduleAlarm(): Promise<void> {
    await this.state.storage.setAlarm(Date.now() + ALARM_MS);
  }
}
