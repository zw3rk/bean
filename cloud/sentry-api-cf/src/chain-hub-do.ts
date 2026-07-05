// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// ChainHubDO — the per-network live-chain streaming hub (ADR-0026). One Durable Object per network
// holds the recent chain window in memory, computes the spine + reorg diff ONCE server-side (the
// shared ChainModel), and fans out updates to every connected observatory client — so all clients
// agree and a late joiner gets a consistent snapshot. Two transports ride the same broadcast seam:
// Server-Sent Events (the v1 path, what `EventSource` clients use) and WebSockets via the Hibernation
// API (the documented scale path, ADR-0026 §B-v3 / the transport-choice table) — both fed by one
// transport-agnostic `emit()`.
//
// Beyond the alarm poll (B-v1) it also accepts an ingest PUSH (B-v3, #20): `sentry-ingest` POSTs a
// freshly-seen block header to `POST /v1/stream/ingest`, which the hub folds into the in-memory window
// incrementally and rebroadcasts within milliseconds — sub-second liveness with no poll. To fold one
// block the hub retains the RAW window (rawByHash + forks + settleDepth) and rebuilds the layout from
// it; the alarm poll reconciles/bounds that same raw window so the two paths converge on one state.

import { buildLayout, diffLayout } from "./chain-model.ts";
import { chainBlocksSql, chainForksSql, settleDepthSql } from "./chain-sql.ts";
import { query, type ClickhouseEnv } from "./clickhouse.ts";
import { fetchPanels } from "./panels.ts";
import type { ChainBlockRow, ForkBranchRow, ChainResponse, ChainLayout, ChainDiff } from "./chain-types.ts";

const ALARM_MS = 2_000; // alarm cadence — the poll lands here in #14; the skeleton just heartbeats
const HEARTBEAT_MS = 15_000; // SSE comment keepalive (stops intermediaries idling the connection out)
const PANELS_MS = 15_000; // coarse cadence for the aggregate-panel snapshot (not every 2 s tick)
const ACTIVE_GRACE_MS = 120_000; // keep the alarm alive this long after the last seen client (eviction-safe)
const REFRESH_WINDOW_MS = 8_000; // on connect, reuse the cached layout/panels if younger than this (else refetch)
const WINDOW_MINUTES = 30; // the recent window the hub holds (~90 blocks at ~20 s/block)
const DEFAULT_SETTLE_DEPTH = 12; // K fallback when the network has no settle_depth event yet
const RING_MAX = 512; // recent `update` frames retained for Last-Event-ID replay (bounded memory)
const RAW_WINDOW_MAX = 600; // cap on raw blocks retained for push-folding; lowest-blockNo evicted past it
// E1 (H-1): max concurrent live-feed clients PER DO (i.e. per network). `/v1/stream` is unauthenticated,
// so without a ceiling a connection flood pins Worker/DO cost (each SSE writer / parked WS is held
// state). 256/network is generous for the observatory; excess connects get 429 + Retry-After. (The
// aggregate-panel query is already amortized across clients via the memoized `lastPanelsBundle`.)
const MAX_CLIENTS = 256;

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

/**
 * Serialize one event for the WebSocket transport (the Hibernation scale path): a single-line JSON
 * object `{event, data[, id]}` — the WS analogue of `sseFrame`. The optional `id` is the same
 * monotonic sequence the SSE frame carries; when absent the field is OMITTED (not null), so a client
 * can distinguish a sequenced `update` from an unsequenced `init`/`panels`. Pure string assembly,
 * kept exported so the wire format is unit-testable without the workers runtime.
 */
export function wsMessage(event: string, data: unknown, id?: number): string {
  return id === undefined
    ? JSON.stringify({ event, data })
    : JSON.stringify({ event, data, id });
}

/**
 * Constant-time-ish bearer check for the ingest push (#20): does `header` equal `Bearer <token>`?
 * FALSE when the token is unset/empty (the push endpoint is then closed — fail safe, never open by
 * default) or the header is missing. The compare folds over the FULL expected length so a mismatch
 * does not short-circuit on the first differing byte (no early-exit timing oracle on the token). Pure
 * and exported so the auth gate is testable without the workers runtime.
 */
export function authMatches(header: string | null, token: string | undefined): boolean {
  if (!token) return false; // no token configured ⇒ the ingest endpoint is closed
  if (header === null) return false;
  const expected = `Bearer ${token}`;
  // Equal-length, full-scan XOR accumulation (length difference forced into `diff` so it can't pass).
  let diff = header.length ^ expected.length;
  for (let i = 0; i < expected.length; i++) {
    diff |= (header.charCodeAt(i) || 0) ^ expected.charCodeAt(i);
  }
  return diff === 0;
}

export const PENDING_ORDER_DEXES = [
  "MINSWAP_V1",
  "MINSWAP_V2",
  "SUNDAESWAP_V3",
  "WINGRIDERS_V2",
  "MUESLISWAP_AMM",
  "MUESLISWAP_ORDERBOOK",
  "GENIUSYIELD",
  "SPECTRUM_LEGACY_CFMM",
  "SPLASH_CURRENT_CFMM",
  "SPLASH_WEIGHTED_V2",
] as const;

export type PendingOrderDex = (typeof PENDING_ORDER_DEXES)[number];

const pendingOrderDexSet = new Set<string>(PENDING_ORDER_DEXES);

function isPendingOrderDex(v: unknown): v is PendingOrderDex {
  return typeof v === "string" && pendingOrderDexSet.has(v);
}

export type PendingOrderEvent = {
  network: string;
  status: "pending" | "filled" | "expired";
  dex: PendingOrderDex;
  tx_id: string;
  output_index: number;
  coin: number | string;
  last_seen?: string;
  intent?: PendingOrderIntent;
};

export type PendingOrderIntent = {
  kind: "swap_exact_in" | "swap_exact_out";
  pool_id?: string;
  offer: PendingOrderIntentAmount;
  minimum_receive: PendingOrderIntentAmount;
  direction?: string;
};

export type PendingOrderIntentAmount = {
  asset: string;
  amount: number | string;
};

function isPositiveIntegerString(v: string): boolean {
  return /^[1-9][0-9]*$/.test(v);
}

function isPositiveInteger(v: unknown): boolean {
  return typeof v === "number"
    ? Number.isSafeInteger(v) && v > 0
    : typeof v === "string" && isPositiveIntegerString(v);
}

function isAssetId(v: unknown): boolean {
  return typeof v === "string" && (v === "lovelace" || /^[0-9a-f]{56}\.[0-9a-f]{0,64}$/.test(v));
}

function isPendingOrderIntentAmount(v: unknown): v is PendingOrderIntentAmount {
  if (typeof v !== "object" || v === null) return false;
  const a = v as Record<string, unknown>;
  return isAssetId(a.asset) && isPositiveInteger(a.amount);
}

function isPendingOrderIntent(v: unknown): v is PendingOrderIntent {
  if (typeof v !== "object" || v === null) return false;
  const i = v as Record<string, unknown>;
  return (
    (i.kind === "swap_exact_in" || i.kind === "swap_exact_out") &&
    (i.pool_id === undefined || (typeof i.pool_id === "string" && /^[0-9a-f]+$/.test(i.pool_id))) &&
    isPendingOrderIntentAmount(i.offer) &&
    isPendingOrderIntentAmount(i.minimum_receive) &&
    (i.direction === undefined || typeof i.direction === "string")
  );
}

function isUtcTimestamp(v: unknown): boolean {
  return (
    typeof v === "string" &&
    /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(v) &&
    !Number.isNaN(Date.parse(v))
  );
}

/** Minimal structural guard for the pending-order stream overlay. */
export function isPendingOrderEvent(v: unknown): v is PendingOrderEvent {
  if (typeof v !== "object" || v === null) return false;
  const o = v as Record<string, unknown>;
  return (
    typeof o.network === "string" &&
    (o.status === "pending" || o.status === "filled" || o.status === "expired") &&
    isPendingOrderDex(o.dex) &&
    typeof o.tx_id === "string" &&
    /^[0-9a-f]{64}$/.test(o.tx_id) &&
    Number.isSafeInteger(o.output_index) &&
    o.output_index >= 0 &&
    isPositiveInteger(o.coin) &&
    (o.last_seen === undefined || isUtcTimestamp(o.last_seen)) &&
    (o.intent === undefined || isPendingOrderIntent(o.intent))
  );
}

// ── the Durable Object ───────────────────────────────────────────────────────────────────────────

export class ChainHubDO {
  private network = "";
  private seq = 0; // per-network monotonic event id (Last-Event-ID resume, #15)
  private layout: ChainLayout | null = null; // the current server-side spine authority
  private settleDepth = DEFAULT_SETTLE_DEPTH;
  private lastHeartbeat = 0;
  private lastPanels = 0; // last `panels` snapshot emission (gates the coarse PANELS_MS cadence)
  private lastPanelsBundle: unknown = null; // most recent panels bundle — replayed to a fresh client on connect
  private lastLayoutAt = 0; // when this.layout was last fetched (drives the connect-time freshness refetch)
  private readonly ring: Array<{ id: number; frame: string }> = []; // recent `update` frames (resume)
  private readonly clients = new Set<WritableStreamDefaultWriter<Uint8Array>>();
  private readonly enc = new TextEncoder();
  // The RAW window the layout is built from — retained so an ingest PUSH (#20) can fold one block and
  // `rebuild()` without re-querying ClickHouse. The alarm poll RECONCILES this (replaces it from the
  // fresh query) so the push and poll paths converge on one bounded state. Keyed by block_hash.
  private readonly rawByHash = new Map<string, ChainBlockRow>();
  private forks: ForkBranchRow[] = []; // the current fork-branch verdicts (also from the poll)

  constructor(
    private readonly state: DurableObjectState,
    private readonly env: ChainHubEnv,
  ) {
    // CRITICAL: `network` is set per-connect from the request URL, but the ALARM runs with NO request —
    // and CF reconstructs the DO (this.network = "") after it evicts an idle-but-WS-connected hub. An
    // alarm with an empty network calls chainBlocksSql("") → validateNetwork throws → every poll is
    // swallowed and the push loop silently dies (the bug behind "it feels like polling"). So persist the
    // network on connect and restore it here, before any handler runs, so the alarm can poll post-eviction.
    this.state.blockConcurrencyWhile(async () => {
      this.network = (await this.state.storage.get<string>("network")) ?? "";
    });
  }

  /**
   * The DO's single entrypoint. Three shapes share it:
   *   - `POST …/v1/stream/ingest`  → the ingest PUSH (#20): fold one block, rebuild, rebroadcast.
   *   - `POST …/v1/stream/pending-order` → pending DEX order overlay event.
   *   - `Upgrade: websocket`       → the WebSocket transport (#21, Hibernation): accept + `init`.
   *   - everything else            → the SSE stream (unchanged v1 path; `EventSource` clients).
   * The Worker has already validated the network + bearer before routing here.
   */
  async fetch(req: Request): Promise<Response> {
    const url = new URL(req.url);
    const net = url.searchParams.get("network");
    if (net && net !== this.network) {
      this.network = net;
      await this.state.storage.put("network", net); // so the alarm can poll after an eviction (see ctor)
    }

    // (#20) The ingest push: a freshly-seen block header POSTed straight to the hub. The Worker has
    // already bearer-checked it; we fold + rebroadcast. Detected by method + path (never the body).
    if (req.method === "POST" && url.pathname.endsWith("/v1/stream/ingest")) {
      return this.handlePush(req);
    }
    if (req.method === "POST" && url.pathname.endsWith("/v1/stream/pending-order")) {
      return this.handlePendingOrderPush(req);
    }

    // E1 (H-1): admission control — cap concurrent clients per DO before accepting a new connect, so an
    // unauthenticated flood can't pin Worker/DO cost. Applies to BOTH transports; the POST push routes
    // above are bearer-gated writes (not clients) and are exempt. Existing clients are never dropped.
    const activeClients = this.clients.size + this.state.getWebSockets().length;
    if (activeClients >= MAX_CLIENTS) {
      return new Response(JSON.stringify({ error: "stream at capacity", retry_after: 30 }), {
        status: 429,
        headers: { "content-type": "application/json", "retry-after": "30", "access-control-allow-origin": "*" },
      });
    }

    // (#21) The WebSocket transport (Hibernation scale path). An idle WS is PARKED by the runtime so it
    // does not hold the DO loaded; it survives in `state.getWebSockets()`, the broadcast roster.
    if (req.headers.get("Upgrade") === "websocket") {
      return this.handleWebSocket();
    }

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
    // Emit the aggregate panels to THIS client immediately — don't wait for the alarm (the page must
    // populate on connect, not after the first PANELS_MS tick; and the alarm has proven flaky for SSE).
    void this.ensurePanels().then((b) => {
      if (b) void this.writeTo(writer, sseFrame("panels", b));
    });
    // Durably arm the poll/heartbeat loop BEFORE returning (await, so the setAlarm isn't dropped).
    await this.ensureAlarm();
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
    const now = Date.now();
    const hasClients = this.clients.size > 0 || this.state.getWebSockets().length > 0;
    // Liveness via a PERSISTED grace window. The in-memory `clients` set is lost when CF evicts the DO
    // (which happens for an idle SSE stream), so gating purely on it killed the loop after an eviction.
    // Instead we keep running while clients are present OR within ACTIVE_GRACE_MS of the last time they
    // were (the window is stored, so it survives eviction). Truly idle past the window → stop (no
    // reschedule = zero cost unwatched); a reconnect re-arms it (ensureAlarm force-sets the alarm).
    if (hasClients) {
      await this.state.storage.put("activeUntil", now + ACTIVE_GRACE_MS);
    } else if (now > ((await this.state.storage.get<number>("activeUntil")) ?? 0)) {
      return; // genuinely unwatched → lapse
    }

    if (hasClients) {
      try {
        const { layout: next, settleDepth } = await this.fetchLayout();
        const diff = diffLayout(this.layout, next, settleDepth);
        this.layout = next;
        this.settleDepth = settleDepth;
        if (changed(diff)) await this.emitUpdate(diff, next);
      } catch {
        /* ClickHouse hiccup — keep the last layout; retry next tick */
      }
      // Coarse aggregate-panel snapshot every PANELS_MS (not a per-block delta → no seq id / ring).
      if (now - this.lastPanels >= PANELS_MS) {
        this.lastPanels = now; // advance even on failure so one slow query can't pin the cadence
        try {
          const bundle = await fetchPanels(this.env, this.network); // per-network → light + un-conflated
          this.lastPanelsBundle = bundle;
          await this.emit("panels", bundle);
        } catch {
          /* ClickHouse hiccup — skip this panels snapshot; the next tick retries */
        }
      }
      if (now - this.lastHeartbeat >= HEARTBEAT_MS) {
        await this.broadcastSse(sseComment("hb")); // SSE keepalive; WS self-pings
        this.lastHeartbeat = now;
      }
    }
    await this.scheduleAlarm();
  }

  // ── internals ───────────────────────────────────────────────────────────────────────────────

  /** Send the `init` snapshot to one writer — the full current layout + settle depth, tagged with seq.
   * Refetches when the cached layout is missing OR stale (> REFRESH_WINDOW_MS) — since the client now
   * reconnects periodically to stay live (the alarm can't push), each connect must serve fresh data;
   * the window means concurrent reconnecting viewers still share ONE fetch per network. */
  private async sendInit(writer: WritableStreamDefaultWriter<Uint8Array>): Promise<void> {
    await this.ensureFreshLayout();
    await this.writeTo(
      writer,
      sseFrame(
        "init",
        { network: this.network, settleDepth: this.settleDepth, layout: this.layout ?? emptyLayout(this.network) },
        this.seq,
      ),
    );
  }

  /** Refresh and adopt the current layout before an init frame. Shared by SSE and WS connects. */
  private async ensureFreshLayout(): Promise<void> {
    if (this.layout && Date.now() - this.lastLayoutAt <= REFRESH_WINDOW_MS) return;
    try {
      const { layout, settleDepth } = await this.fetchLayout();
      this.layout = layout;
      this.settleDepth = settleDepth;
      this.lastLayoutAt = Date.now();
    } catch {
      // ClickHouse unreachable → keep the last layout, or an empty one so the stream still works.
      if (!this.layout) {
        this.layout = emptyLayout(this.network);
        this.settleDepth = DEFAULT_SETTLE_DEPTH;
        this.lastLayoutAt = Date.now();
      }
    }
  }

  /**
   * Query the recent window, RECONCILE the in-memory raw window (rawByHash + forks + settleDepth) from
   * it, then run the server-side ChainModel. Reconciling here is what lets the alarm poll BOUND the
   * window the ingest push folds into: the fresh ClickHouse query is the authority for membership (it
   * already drops blocks past the WINDOW_MINUTES horizon), so we replace rawByHash wholesale with it.
   * No field other than the raw window is mutated; the layout is returned, not assigned (the caller
   * diffs against the previous layout before adopting it).
   */
  private async fetchLayout(): Promise<{ layout: ChainLayout; settleDepth: number }> {
    const [blocks, forks, depthRows] = await Promise.all([
      query(this.env, chainBlocksSql(this.network, WINDOW_MINUTES)) as Promise<ChainBlockRow[]>,
      query(this.env, chainForksSql(this.network)) as Promise<ForkBranchRow[]>,
      query(this.env, settleDepthSql(this.network)) as Promise<Array<{ settle_depth: number }>>,
    ]);
    const settleDepth = Number(depthRows[0]?.settle_depth) || DEFAULT_SETTLE_DEPTH;
    // Replace the raw window from the fresh query (the poll is the membership authority + the bound).
    this.rawByHash.clear();
    for (const b of blocks) if (!this.rawByHash.has(b.block_hash)) this.rawByHash.set(b.block_hash, b);
    this.forks = forks;
    this.settleDepth = settleDepth;
    return { layout: this.rebuild(), settleDepth };
  }

  /**
   * Return the aggregate-panel bundle, fetching it ONCE if the alarm hasn't produced one yet. Called
   * on every connect so a fresh client populates immediately (the page must not depend on the alarm
   * having already run). The result is cached + reused; the alarm refreshes it every PANELS_MS.
   */
  private async ensurePanels(): Promise<unknown> {
    if (!this.lastPanelsBundle || Date.now() - this.lastPanels > REFRESH_WINDOW_MS) {
      try {
        this.lastPanelsBundle = await fetchPanels(this.env, this.network);
        this.lastPanels = Date.now();
      } catch {
        /* ClickHouse hiccup — keep the last bundle; the next connect retries */
      }
    }
    return this.lastPanelsBundle;
  }

  /** Rebuild the layout from the current raw window (rawByHash + forks + settleDepth). Pure read. */
  private rebuild(): ChainLayout {
    const resp: ChainResponse = {
      network: this.network,
      settle_depth: this.settleDepth,
      blocks: [...this.rawByHash.values()],
      forks: this.forks,
    };
    return buildLayout(resp);
  }

  /**
   * Bound the raw window: if it holds more than RAW_WINDOW_MAX blocks (a push could have grown it past
   * the cap between polls), evict the lowest-blockNo entries until it fits. The poll's wholesale
   * replace already keeps the window bounded; this guards the push-only path against unbounded growth.
   */
  private evictOverCap(): void {
    if (this.rawByHash.size <= RAW_WINDOW_MAX) return;
    const byBlockNoAsc = [...this.rawByHash.values()].sort((a, b) => a.block_no - b.block_no);
    const dropCount = this.rawByHash.size - RAW_WINDOW_MAX;
    for (let i = 0; i < dropCount; i++) this.rawByHash.delete(byBlockNoAsc[i].block_hash);
  }

  /**
   * Emit (and retain for replay) one `update` event with a fresh sequence id, to BOTH transports. The
   * SSE wire frame is what goes in the resume ring (that is the bytes an `EventSource` replays on
   * reconnect via Last-Event-ID); the WS side serializes the same event independently inside `emit`.
   */
  private async emitUpdate(diff: ChainDiff, layout: ChainLayout): Promise<void> {
    const id = ++this.seq;
    const data = { network: this.network, settleDepth: this.settleDepth, diff, layout };
    this.ring.push({ id, frame: sseFrame("update", data, id) });
    if (this.ring.length > RING_MAX) this.ring.shift();
    await this.emit("update", data, id);
  }

  // ── transport-agnostic emit / broadcast (the seam ADR-0026 keeps SSE and WS behind) ───────────────

  /**
   * Emit one event to EVERY connected client, serialized per transport: SSE writers get an `sseFrame`
   * (`event:`/`id:`/`data:`), WebSockets get a `wsMessage` (one-line JSON `{event,data[,id]}`). This is
   * the single fan-out seam ADR-0026 keeps both transports behind — adding WS did not touch the SSE
   * wire format. Used for `update`/`panels`; the SSE-only heartbeat (a comment) goes via `broadcastSse`.
   */
  private async emit(event: string, data: unknown, id?: number): Promise<void> {
    await Promise.all([this.broadcastSse(sseFrame(event, data, id)), this.broadcastWs(wsMessage(event, data, id))]);
  }

  /** Fan one already-formed SSE frame out to every SSE writer; a write failure drops that client. */
  private async broadcastSse(frame: string): Promise<void> {
    const bytes = this.enc.encode(frame);
    await Promise.all([...this.clients].map((w) => this.writeBytes(w, bytes)));
  }

  /**
   * Fan one already-serialized WS message out to every WebSocket. `getWebSockets()` is the roster that
   * survives hibernation; a `send` on a dead socket throws — swallowed (the runtime drops it and fires
   * `webSocketClose`, so the roster self-heals; no registry of our own to prune).
   */
  private broadcastWs(message: string): void {
    for (const ws of this.state.getWebSockets()) {
      try {
        ws.send(message);
      } catch {
        /* socket gone — getWebSockets() drops it; nothing to clean up here */
      }
    }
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

  /** Forget an SSE client (on disconnect or a failed write); best-effort close. */
  private drop(w: WritableStreamDefaultWriter<Uint8Array>): void {
    if (!this.clients.delete(w)) return;
    void w.close().catch(() => {});
  }

  // ── ingest push (#20) ─────────────────────────────────────────────────────────────────────────

  /**
   * Handle an ingest PUSH: parse the body as one `ChainBlockRow` (bare, or wrapped `{block}`), fold it
   * into the raw window, rebuild the layout, diff against the current one, and — only if something
   * changed — emit the `update` to both transports. Sub-second, poll-free. The Worker has already
   * bearer-checked the request; a malformed body is a 400 (never a throw — one bad push must not wedge
   * the hub). Folding also ensures the alarm is running so the window keeps getting reconciled/bounded.
   */
  private async handlePush(req: Request): Promise<Response> {
    let block: ChainBlockRow;
    try {
      const body = (await req.json()) as { block?: ChainBlockRow } | ChainBlockRow;
      const candidate = (body as { block?: ChainBlockRow }).block ?? (body as ChainBlockRow);
      if (!isChainBlockRow(candidate)) return jsonResponse({ error: "bad block" }, 400);
      block = candidate;
    } catch {
      return jsonResponse({ error: "bad body" }, 400); // unparseable JSON — never throw
    }

    // Fold the block (last write wins on a re-push of the same hash), bound the window, rebuild + diff.
    this.rawByHash.set(block.block_hash, block);
    this.evictOverCap();
    const next = this.rebuild();
    const diff = diffLayout(this.layout, next, this.settleDepth);
    this.layout = next;
    if (changed(diff)) await this.emitUpdate(diff, next);
    void this.ensureAlarm(); // keep the poll alive so the window stays reconciled + bounded
    return jsonResponse({ ok: true }, 200);
  }

  /** Broadcast one pending DEX order overlay event without folding it into confirmed chain state. */
  private async handlePendingOrderPush(req: Request): Promise<Response> {
    let order: PendingOrderEvent;
    try {
      const body = (await req.json()) as { order?: PendingOrderEvent } | PendingOrderEvent;
      const candidate = (body as { order?: PendingOrderEvent }).order ?? (body as PendingOrderEvent);
      if (!isPendingOrderEvent(candidate)) return jsonResponse({ error: "bad pending order" }, 400);
      order = candidate;
    } catch {
      return jsonResponse({ error: "bad body" }, 400);
    }
    if (order.network !== this.network) return jsonResponse({ error: "wrong network" }, 400);
    await this.emit("pending_order", order);
    void this.ensureAlarm();
    return jsonResponse({ ok: true }, 200);
  }

  // ── WebSocket transport (#21, Hibernation API) ────────────────────────────────────────────────

  /**
   * Accept a WebSocket via the Hibernation API: `acceptWebSocket(server)` registers it with the runtime
   * so an idle socket is PARKED (the DO can be evicted) yet survives in `getWebSockets()` for broadcast.
   * We send the `init` snapshot immediately (the layout + settle depth, tagged with seq, mirroring SSE)
   * and ensure the alarm so the poll keeps the window fresh while ≥1 WS is connected.
   */
  private async handleWebSocket(): Promise<Response> {
    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];
    this.state.acceptWebSocket(server); // Hibernation: the runtime owns the socket's lifecycle

    await this.ensureFreshLayout();
    server.send(
      wsMessage(
        "init",
        { network: this.network, settleDepth: this.settleDepth, layout: this.layout ?? emptyLayout(this.network) },
        this.seq,
      ),
    );
    void this.ensurePanels().then((b) => {
      if (b) try { server.send(wsMessage("panels", b)); } catch { /* socket gone */ }
    });
    await this.ensureAlarm();
    return new Response(null, { status: 101, webSocket: client });
  }

  /**
   * Hibernation message handler. We do not consume client→server data for the live feed; the one
   * courtesy is replying `"pong"` to a `"ping"` so a client can liveness-probe without its own timer.
   * Anything else is ignored.
   */
  async webSocketMessage(ws: WebSocket, message: ArrayBuffer | string): Promise<void> {
    if (message === "ping") ws.send("pong");
  }

  /** Hibernation close handler — nothing to do: `getWebSockets()` drops the socket from the roster. */
  async webSocketClose(_ws: WebSocket, _code: number, _reason: string, _wasClean: boolean): Promise<void> {
    /* no registry of our own to prune */
  }

  /** Hibernation error handler — same as close: the runtime drops it; best-effort close. */
  async webSocketError(ws: WebSocket, _err: unknown): Promise<void> {
    try {
      ws.close(1011, "error");
    } catch {
      /* already gone */
    }
  }

  /** On every connect: extend the persisted liveness window and FORCE a near-term alarm (overriding
   * any stuck/backoff alarm left by an earlier error), so a fresh client always revives the loop. */
  private async ensureAlarm(): Promise<void> {
    await this.state.storage.put("activeUntil", Date.now() + ACTIVE_GRACE_MS);
    await this.scheduleAlarm();
  }

  private async scheduleAlarm(): Promise<void> {
    await this.state.storage.setAlarm(Date.now() + ALARM_MS);
  }
}

/** Minimal structural guard for a pushed `ChainBlockRow` — the fields buildLayout/diffLayout read. */
function isChainBlockRow(v: unknown): v is ChainBlockRow {
  if (typeof v !== "object" || v === null) return false;
  const b = v as Record<string, unknown>;
  return (
    typeof b.block_hash === "string" &&
    typeof b.prev_hash === "string" &&
    typeof b.slot_no === "number" &&
    typeof b.block_no === "number" &&
    typeof b.pool_id === "string" &&
    typeof b.first_seen_ns === "string" &&
    typeof b.sensors === "number"
  );
}

/** A small JSON response helper for the push endpoint (CORS-open, no caching — it is a control call). */
function jsonResponse(o: unknown, status: number): Response {
  return new Response(JSON.stringify(o), {
    status,
    headers: { "content-type": "application/json", "access-control-allow-origin": "*" },
  });
}
