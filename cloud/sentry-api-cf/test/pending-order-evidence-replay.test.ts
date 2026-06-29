// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import {
  renderMempoolPanelHtml,
  updatePendingOrderOverlay,
} from "../public/panel-format.js";

const PENDING_TX_ID = "aa".repeat(32);
const SPENDING_TX_ID = "bb".repeat(32);
const OFFER_ASSET = "lovelace";
const MIN_RECEIVE_ASSET =
  "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157";

type PendingOrder = {
  network: string;
  status: string;
  dex: string;
  tx_id: string;
  output_index: number;
  coin: number | string;
  last_seen?: string;
  intent?: unknown;
};

type TxBodySeen = {
  network: string;
  tx_id: string;
  raw_object_key: string;
  observed_at: string;
};

type FetchRow = {
  method: string;
  path: string;
  status: string;
  body_bytes: string;
  body_sha256: string;
  fetched_at: string;
};

test("replays a pending-order evidence bundle through the public mempool panel renderer", () => {
  const dir = withSyntheticEvidenceBundle("good");
  try {
    const html = renderReplay(dir);

    assert.match(html, /<span class="kind filled">filled<\/span>/);
    assert.doesNotMatch(html, /<span class="kind pending">pending<\/span>/);
    assert.match(html, /aaaaaaaa\.\.\.aaaaaa#0/);
    assert.match(html, /swap exact in: 5 ₳ -&gt; min 1,234 PAW/);
    assert.match(html, /2s ago/);
    assert.match(html, /body captured/);
    assert.match(html, /17 B/);
    assert.match(html, /18 B/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("evidence replay rejects stream-frame payload drift", () => {
  const dir = withSyntheticEvidenceBundle("filled-frame-drift");
  try {
    assert.throws(
      () => renderReplay(dir),
      /stream-frames\.txt filled payload does not match pending-order-posts\.jsonl/,
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("evidence replay rejects missing filled frames", () => {
  const dir = withSyntheticEvidenceBundle("missing-filled-frame");
  try {
    assert.throws(
      () => renderReplay(dir),
      /stream-frames\.txt pending and filled events do not reference the same order/,
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

const externalEvidenceDir = process.env.PENDING_ORDER_EVIDENCE_DIR;
if (externalEvidenceDir) {
  test("replays generated pending-order local evidence bundle", () => {
    const html = renderReplay(externalEvidenceDir);

    assert.match(html, /<span class="kind filled">filled<\/span>/);
    assert.match(html, /swap exact in: 5 ₳ -&gt; min 1,234 [A-Z0-9][A-Z0-9._-]*/);
    assert.match(html, /body captured/);
  });
}

function renderReplay(dir: string): string {
  const txRows = readJsonLines<TxBodySeen>(join(dir, "tx-body-seen.jsonl"), "tx-body-seen.jsonl");
  const postEvents = eventsByStatus(
    readJsonLines<PendingOrder>(join(dir, "pending-order-posts.jsonl"), "pending-order-posts.jsonl"),
    "pending-order-posts.jsonl",
  );
  const frameEvents = eventsByStatus(
    readPendingOrderFrames(join(dir, "stream-frames.txt")),
    "stream-frames.txt",
  );
  requireMatchingFramePayloads(postEvents, frameEvents);

  const activeNetwork = requireSingleNetwork(txRows);
  let overlay: PendingOrder[] = [];
  for (const event of [frameEvents.pending, frameEvents.filled]) {
    overlay = updatePendingOrderOverlay(overlay, event, activeNetwork);
  }

  return renderMempoolPanelHtml(overlay, mempoolRowsFromEvidence(dir, txRows), {
    nowMs: Date.parse("2026-06-29T00:00:03Z"),
  });
}

function mempoolRowsFromEvidence(dir: string, txRows: TxBodySeen[]) {
  const fetches = readFetches(join(dir, "coordinator-fetches.tsv"));
  return txRows.map((tx) => {
    const expectedPath = `/v1/bodies/${tx.raw_object_key.replace(/^raw\//, "")}`;
    const fetch = fetches.find(
      (row) => row.method === "GET" && row.path === expectedPath && row.status === "200",
    );
    return {
      tx_id: tx.tx_id,
      last_seen: tx.observed_at,
      have_body: fetch ? 1 : 0,
      size_bytes: fetch ? Number(fetch.body_bytes) : 0,
      sensors: 1,
    };
  });
}

function eventsByStatus(rows: PendingOrder[], label: string) {
  const pending = rows.filter((row) => row.status === "pending");
  const filled = rows.filter((row) => row.status === "filled");
  if (pending.length !== 1 || filled.length !== 1 || orderKey(pending[0]) !== orderKey(filled[0])) {
    throw new Error(`${label} pending and filled events do not reference the same order`);
  }
  return { pending: pending[0], filled: filled[0] };
}

function orderKey(order: PendingOrder): string {
  return `${order.network}:${order.dex}:${order.tx_id}#${order.output_index}`;
}

function requireMatchingFramePayloads(
  posts: { pending: PendingOrder; filled: PendingOrder },
  frames: { pending: PendingOrder; filled: PendingOrder },
) {
  for (const status of ["pending", "filled"] as const) {
    if (canonicalJson(posts[status]) !== canonicalJson(frames[status])) {
      throw new Error(`stream-frames.txt ${status} payload does not match pending-order-posts.jsonl`);
    }
  }
}

function readJsonLines<T>(file: string, label: string): T[] {
  return readFileSync(file, "utf8")
    .split(/\r?\n/)
    .map((line, index) => ({ line, lineNo: index + 1 }))
    .filter(({ line }) => line.trim().length > 0)
    .map(({ line, lineNo }) => parseJson<T>(line, `${label} line ${lineNo}`));
}

function readPendingOrderFrames(file: string): PendingOrder[] {
  const rows: PendingOrder[] = [];
  const blocks = readFileSync(file, "utf8")
    .split(/\r?\n\r?\n/)
    .filter((block) => block.trim().length > 0);
  let frameNo = 0;
  for (const block of blocks) {
    const lines = block.split(/\r?\n/);
    if (!lines.some((line) => line === "event: pending_order")) continue;
    frameNo += 1;
    const dataLine = lines.find((line) => line.startsWith("data: "));
    if (!dataLine) throw new Error(`stream-frames.txt pending_order frame ${frameNo} has no data line`);
    rows.push(
      parseJson<PendingOrder>(
        dataLine.slice("data: ".length),
        `stream-frames.txt pending_order frame ${frameNo}`,
      ),
    );
  }
  return rows;
}

function readFetches(file: string): FetchRow[] {
  const lines = readFileSync(file, "utf8")
    .split(/\r?\n/)
    .filter((line) => line.length > 0);
  const header = lines[0]?.split("\t") ?? [];
  return lines.slice(1).map((line) => {
    const values = line.split("\t");
    const row: Record<string, string> = {};
    header.forEach((column, index) => {
      row[column] = values[index] ?? "";
    });
    return row as FetchRow;
  });
}

function requireSingleNetwork(txRows: TxBodySeen[]): string {
  const networks = new Set(txRows.map((row) => row.network));
  if (networks.size !== 1) throw new Error("tx-body-seen.jsonl must contain exactly one network");
  return [...networks][0];
}

function parseJson<T>(line: string, label: string): T {
  try {
    const parsed = JSON.parse(line);
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
      throw new Error("not an object");
    }
    return parsed as T;
  } catch (error) {
    throw new Error(`${label} is not valid JSON: ${(error as Error).message}`);
  }
}

function canonicalJson(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(",")}]`;
  if (value !== null && typeof value === "object") {
    return `{${Object.keys(value)
      .sort()
      .map((key) => `${JSON.stringify(key)}:${canonicalJson((value as Record<string, unknown>)[key])}`)
      .join(",")}}`;
  }
  return JSON.stringify(value);
}

function withSyntheticEvidenceBundle(mode: "good" | "filled-frame-drift" | "missing-filled-frame"): string {
  const dir = mkdtempSync(join(tmpdir(), "pending-order-evidence-replay-"));
  mkdirSync(join(dir, "bodies", "mainnet"), { recursive: true });
  writeFileSync(join(dir, "bodies", "mainnet", `${PENDING_TX_ID}.cbor`), "pending-body-cbor");
  writeFileSync(join(dir, "bodies", "mainnet", `${SPENDING_TX_ID}.cbor`), "spending-body-cbor");

  writeFileSync(
    join(dir, "tx-body-seen.jsonl"),
    [
      JSON.stringify({
        network: "mainnet",
        tx_id: PENDING_TX_ID,
        raw_object_key: `raw/mainnet/tx/${PENDING_TX_ID}`,
        observed_at: "2026-06-29T00:00:00Z",
      }),
      JSON.stringify({
        network: "mainnet",
        tx_id: SPENDING_TX_ID,
        raw_object_key: `raw/mainnet/tx/${SPENDING_TX_ID}`,
        observed_at: "2026-06-29T00:00:01Z",
      }),
    ].join("\n") + "\n",
  );
  writeFileSync(
    join(dir, "coordinator-fetches.tsv"),
    [
      "method\tpath\tstatus\tbody_bytes\tbody_sha256\tfetched_at",
      `GET\t/v1/bodies/mainnet/tx/${PENDING_TX_ID}\t200\t17\t${"0".repeat(64)}\t2026-06-29T00:00:02Z`,
      `GET\t/v1/bodies/mainnet/tx/${SPENDING_TX_ID}\t200\t18\t${"1".repeat(64)}\t2026-06-29T00:00:03Z`,
    ].join("\n") + "\n",
  );

  const pending = pendingEvent("pending", "2026-06-29T00:00:00Z", "1234");
  const filled = pendingEvent("filled", "2026-06-29T00:00:01Z", "1234");
  const filledFrame =
    mode === "filled-frame-drift" ? pendingEvent("filled", "2026-06-29T00:00:01Z", "1235") : filled;
  writeFileSync(
    join(dir, "pending-order-posts.jsonl"),
    `${JSON.stringify(pending)}\n${JSON.stringify(filled)}\n`,
  );
  writeFileSync(
    join(dir, "stream-frames.txt"),
    mode === "missing-filled-frame"
      ? `event: pending_order\ndata: ${JSON.stringify(pending)}\n\n`
      : `event: pending_order\ndata: ${JSON.stringify(pending)}\n\nevent: pending_order\ndata: ${JSON.stringify(filledFrame)}\n\n`,
  );
  return dir;
}

function pendingEvent(status: "pending" | "filled", lastSeen: string, minReceiveAmount: string): PendingOrder {
  return {
    network: "mainnet",
    status,
    dex: "MINSWAP_V1",
    tx_id: PENDING_TX_ID,
    output_index: 0,
    coin: 9000000,
    last_seen: lastSeen,
    intent: {
      kind: "swap_exact_in",
      offer: { asset: OFFER_ASSET, amount: "5000000" },
      minimum_receive: { asset: MIN_RECEIVE_ASSET, amount: minReceiveAmount },
    },
  };
}
