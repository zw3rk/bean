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

import { buildLayout, diffLayout } from "./chain-model.ts";
import { chainBlocksSql, chainForksSql, settleDepthSql } from "./chain-sql.ts";
import { query, type ClickhouseEnv } from "./clickhouse.ts";
import { fetchPanels } from "./panels.ts";
import type { ChainBlockRow, ForkBranchRow, ChainResponse, ChainLayout, ChainDiff } from "./chain-types.ts";

const ALARM_MS = 2_000; // alarm cadence — the poll lands here in #14; the skeleton just heartbeats
const HEARTBEAT_MS = 15_000; // SSE comment keepalive (stops intermediaries idling the connection out)
const PANELS_MS = 15_000; // coarse cadence for the aggregate-panel snapshot (not every 2 s tick)
const WINDOW_MINUTES = 30; // the recent window the hub holds (~90 blocks at ~20 s/block)
const DEFAULT_SETTLE_DEPTH = 12; // K fallback when the network has no settle_depth event yet
const RING_MAX = 512; // recent `update` frames retained for Last-Event-ID replay (bounded memory)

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

/** Did a diff carry a change worth broadcasting — a new block, a reorg, or a settle? */
export function changed(diff: ChainDiff): boolean {
  return (
    diff.added.length > 0 ||
    diff.demoted.length > 0 ||
    diff.promoted.length > 0 ||
    diff.settled.length > 0
  );
}

/**
 * Decide how to (re)start a client given the Last-Event-ID it echoed (or null on a fresh connect) and
 * the hub's resume ring. Pure, so the resume logic is testable without the workers runtime.
 *   - no Last-Event-ID            → cold start: send `init`.
 *   - already current / behind but still within the ring → replay just the missed `update` frames.
 *   - resumed past the ring (gap) → `reset` then a fresh `init` so the client rebuilds.
 */
export function planResume(
  ring: ReadonlyArray<{ id: number; frame: string }>,
  lastId: number | null,
  seq: number,
): { reset: boolean; replay: string[]; init: boolean } {
  if (lastId === null) return { reset: false, replay: [], init: true };
  const covered = lastId >= seq || (ring.length > 0 && ring[0].id <= lastId + 1);
  if (covered) {
    return { reset: false, replay: ring.filter((e) => e.id > lastId).map((e) => e.frame), init: false };
  }
  return { reset: true, replay: [], init: true };
}

// ── the Durable Object ───────────────────────────────────────────────────────────────────────────

export class ChainHubDO {
  private network = "";
  private seq = 0; // per-network monotonic event id (Last-Event-ID resume, #15)
  private layout: ChainLayout | null = null; // the current server-side spine authority
  private settleDepth = DEFAULT_SETTLE_DEPTH;
  private lastHeartbeat = 0;
  private lastPanels = 0; // last `panels` snapshot emission (gates the coarse PANELS_MS cadence)
  private readonly ring: Array<{ id: number; frame: string }> = []; // recent `update` frames (resume)
  private readonly clients = new Set<WritableStreamDefaultWriter<Uint8Array>>();
  private readonly enc = new TextEncoder();

  constructor(
    private readonly state: DurableObjectState,
    private readonly env: ChainHubEnv,
  ) {}

  /**
   * A client opening the SSE stream. Register it, then RESUME (replay the `update` frames it missed,
   * if it echoed a Last-Event-ID still covered by the ring) or COLD-START (`init`; a `reset` precedes
   * it when the client resumed past the ring). Ensure the poll/heartbeat alarm is running.
   */
  async fetch(req: Request): Promise<Response> {
    const url = new URL(req.url);
    const net = url.searchParams.get("network");
    if (net) this.network = net;

    // The SSE pipe: the readable goes to the client; we keep the writer to push frames.
    const { readable, writable } = new TransformStream<Uint8Array, Uint8Array>();
    const writer = writable.getWriter();
    this.clients.add(writer);

    // Resume from Last-Event-ID when the ring still covers the gap; else (re)build via init.
    const last = req.headers.get("Last-Event-ID");
    const lastId = last !== null && /^\d+$/.test(last) ? Number(last) : null;
    const plan = planResume(this.ring, lastId, this.seq);
    if (plan.reset) void this.writeTo(writer, sseFrame("reset", { reason: "gap" }));
    for (const frame of plan.replay) void this.writeTo(writer, frame);
    if (plan.init) void this.sendInit(writer);
    // Poll/heartbeat loop — started only while ≥1 client is connected.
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
   * The poll loop (B-v1). While ≥1 client is connected: fetch the recent window, run the server-side
   * ChainModel, diff against the last layout, and broadcast one `update` (the new layout + the
   * {added,demoted,promoted,settled} classification the animator plays) only when something changed.
   * On a COARSE PANELS_MS cadence (not every 2 s tick) it also fetches and broadcasts the aggregate
   * `panels` snapshot, so the whole observatory streams from this one DO instead of polling ten REST
   * endpoints. A periodic heartbeat keeps the link warm. Zero clients → the alarm lapses (zero cost
   * unwatched). A ClickHouse blip is swallowed at each stage: keep the last state and retry next tick.
   */
  async alarm(): Promise<void> {
    if (this.clients.size === 0) return; // nobody watching → let the alarm lapse
    try {
      const { layout: next, settleDepth } = await this.fetchLayout();
      const diff = diffLayout(this.layout, next, settleDepth);
      this.layout = next;
      this.settleDepth = settleDepth;
      if (changed(diff)) await this.emitUpdate(diff, next);
    } catch {
      /* ClickHouse hiccup — keep the last layout; retry next tick */
    }
    const now = Date.now();
    // Coarse aggregate-panel snapshot — periodic (every PANELS_MS), not a per-block delta, so it
    // carries no sequence id / ring: a reconnecting client just gets the next one within PANELS_MS.
    if (now - this.lastPanels >= PANELS_MS) {
      this.lastPanels = now; // advance even on failure so one slow query can't pin the cadence
      try {
        const bundle = await fetchPanels(this.env);
        await this.broadcast(sseFrame("panels", bundle));
      } catch {
        /* ClickHouse hiccup — skip this panels snapshot; the next tick retries */
      }
    }
    if (now - this.lastHeartbeat >= HEARTBEAT_MS) {
      await this.broadcast(sseComment("hb"));
      this.lastHeartbeat = now;
    }
    await this.scheduleAlarm();
  }

  // ── internals ───────────────────────────────────────────────────────────────────────────────

  /** Send the `init` snapshot to one writer — the full current layout + settle depth, tagged with seq. */
  private async sendInit(writer: WritableStreamDefaultWriter<Uint8Array>): Promise<void> {
    if (!this.layout) {
      try {
        const { layout, settleDepth } = await this.fetchLayout();
        this.layout = layout;
        this.settleDepth = settleDepth;
      } catch {
        // ClickHouse unreachable (e.g. local dev) → an empty init, so the stream still works.
        this.layout = emptyLayout(this.network);
        this.settleDepth = DEFAULT_SETTLE_DEPTH;
      }
    }
    await this.writeTo(
      writer,
      sseFrame(
        "init",
        { network: this.network, settleDepth: this.settleDepth, layout: this.layout },
        this.seq,
      ),
    );
  }

  /** Query the recent window and run the server-side ChainModel — pure (no field mutation). */
  private async fetchLayout(): Promise<{ layout: ChainLayout; settleDepth: number }> {
    const [blocks, forks, depthRows] = await Promise.all([
      query(this.env, chainBlocksSql(this.network, WINDOW_MINUTES)) as Promise<ChainBlockRow[]>,
      query(this.env, chainForksSql(this.network)) as Promise<ForkBranchRow[]>,
      query(this.env, settleDepthSql(this.network)) as Promise<Array<{ settle_depth: number }>>,
    ]);
    const settleDepth = Number(depthRows[0]?.settle_depth) || DEFAULT_SETTLE_DEPTH;
    const resp: ChainResponse = { network: this.network, settle_depth: settleDepth, blocks, forks };
    return { layout: buildLayout(resp), settleDepth };
  }

  /** Emit (and retain for replay) one `update` frame with a fresh sequence id, to every client. */
  private async emitUpdate(diff: ChainDiff, layout: ChainLayout): Promise<void> {
    const id = ++this.seq;
    const frame = sseFrame(
      "update",
      { network: this.network, settleDepth: this.settleDepth, diff, layout },
      id,
    );
    this.ring.push({ id, frame });
    if (this.ring.length > RING_MAX) this.ring.shift();
    await this.broadcast(frame);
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
