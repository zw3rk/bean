/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.index.ingest;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.analytics.JsonEachRowSinks;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Backfill job for {@code sentry.block_version}: scans the settled block store in block order,
 * reads <b>only the block header</b> for each block, and pushes one {@link BlockVersionRecord} row
 * per block to the supplied sink.
 *
 * <h2>Why this exists</h2>
 *
 * <p>The sentry event stream is <em>forward-only</em> — it captures new headers as peers announce
 * them, so it cannot fill historical gaps. The bean node keeps the full settled chain, so we scan
 * it once and backfill the complete history cheaply. The resulting {@code sentry.block_version}
 * table is a {@code ReplacingMergeTree} keyed by {@code (network, block_no)}, making re-runs
 * idempotent: duplicate rows are collapsed on merge, so a partial or interrupted run can simply be
 * restarted from the beginning.
 *
 * <h2>Cost model</h2>
 *
 * <p>The scan is <em>header-only</em>: the {@link #headerOnly()} decoder parses the era arm and the
 * Praos header fields (blockNo, slot, issuer cold-vkey hash, protocol version) and returns an
 * {@link IngestBlock} with <em>empty transactions</em>. It never calls {@link
 * com.zw3rk.bean.ledger.conway.ConwayBlockBody#decode(java.util.List)
 * ConwayBlockBody.decode}, which is the expensive part (allocates {@code Transaction} objects for
 * all txs). For a full mainnet chain (~123 M blocks as of mid-2026) this amounts to a sequential
 * disk read at settled store speed — roughly 1–2 hours at ≥155 MB/s, producing ~15 GB of output
 * rows at ~120 bytes/row.
 *
 * <h2>Task alignment</h2>
 *
 * <p>Column names ({@code protocol_major}, {@code protocol_minor}, {@code issuer_vkey_hash}) are
 * intentionally identical to those in the live {@code sentry.block_header_seen} view so a
 * ClickHouse UNION or JOIN query can build a continuous per-block protocol-version timeline
 * spanning both the historical backfill table and the live sentry-captured view. The observatory
 * should UNION both surfaces; see the comment in {@code config/sentry-clickhouse/schema.sql}.
 */
public final class BlockVersionBackfill {

  /** The ClickHouse table this backfill targets. */
  public static final String TABLE = "block_version";

  private BlockVersionBackfill() {}

  // ── public API ──────────────────────────────────────────────────────────────────────────────

  /**
   * Scan every settled block in {@code db} in block-number order, extract the protocol version and
   * identity fields from each header, and push one {@link BlockVersionRecord} to {@code sink} per
   * block. The push rate is logged every 250 000 blocks via {@link ImmutableDbBackfill}.
   *
   * @return the count of blocks pushed (equal to the settled block count minus skipped Byron EBBs).
   */
  public static long run(
      SettledBlockReader reader, String network, Consumer<BlockVersionRecord> sink) {
    return ImmutableDbBackfill.run(
        reader,
        block -> sink.accept(BlockVersionRecord.from(block, network)),
        headerOnly(),
        null); // no resume — idempotent from the start
  }

  /**
   * Convenience overload: push each row to a {@link JsonEachRowSinks.RowSink} targeting {@link
   * #TABLE}. This is the ClickHouse push path: the caller supplies a {@link
   * JsonEachRowSinks.ClickHouseSink} wrapping the target node's HTTP endpoint.
   */
  public static long runToSink(
      SettledBlockReader reader, String network, JsonEachRowSinks.RowSink sink) {
    return run(reader, network, row -> sink.accept(TABLE, row.toJson()));
  }

  // ── header-only BlockDecoder ─────────────────────────────────────────────────────────────────

  /**
   * A lightweight {@link ImmutableDbBackfill.BlockDecoder} that reads <b>only the block header</b>
   * — no transaction decode, no body segments parsed. Returns an {@link IngestBlock} with:
   *
   * <ul>
   *   <li>{@code point} — from the settled reader's block envelope.
   *   <li>{@code blockNo} — from the settled reader's block envelope.
   *   <li>{@code protoMajor/protoMinor} — from the block header for Conway/Dijkstra; the era's
   *       floor major for pre-Conway eras (Shelley→Babbage).
   *   <li>{@code issuerPoolId} — Blake2b-224 of the cold vkey, from the Praos/TPraos header.
   *   <li>{@code transactions} — always empty; the caller only needs header fields.
   * </ul>
   *
   * <p>Byron EBBs (arm 0) and blocks with bad/missing bytes return {@link Optional#empty()} and are
   * silently skipped, matching the {@link ImmutableDbBackfill} skip convention.
   */
  public static ImmutableDbBackfill.BlockDecoder headerOnly() {
    return block -> {
      try {
        byte[] body = block.bodyCbor();
        int arm = MultiEraBlockDecoder.blockArm(body);
        IndexPoint point = new IndexPoint(block.point().slot(), block.point().hash());

        if (arm == 0) {
          // Byron EBB: epoch-boundary block carries no stake, no protocol version.
          // Skip it — matching the full decoder's convention in
          // MultiEraBlockDecoder.transactions().
          return Optional.empty();
        }

        if (arm == Era.CONWAY.blockArm() || arm == Era.DIJKSTRA.blockArm()) {
          // Conway and Dijkstra share the 10-field Praos header layout. BlockView.decode() parses
          // the header (cheap — one CBOR pass) but does NOT decode body transactions (those live in
          // the raw bodySegments byte-slices, untouched). This is the critical difference from the
          // full ImmutableDbBackfill.cardano() decoder which calls ConwayBlockBody.decode().
          BlockView view = BlockView.decode(body);
          if (view.header() == null) {
            return Optional.empty(); // unrecognised era arm
          }
          int protoMajor = (int) view.header().protocolMajor();
          int protoMinor = (int) view.header().protocolMinor();
          byte[] issuer = view.header().issuerVkeyHash(); // Blake2b-224 of the cold vkey
          return Optional.of(
              new IngestBlock(
                  point, block.blockNumber(), List.of(), protoMajor, protoMinor, issuer));
        }

        // Pre-Conway (Byron main = arm 1, Shelley→Babbage = arms 2–6): use the era-floor protocol
        // major (the smallest major number associated with this era's hard-fork boundary) as the
        // version tag. This matches the T5.4-E carry in MultiEraBlockDecoder.allEras() and gives
        // the accounting projection a consistent era-crossing signal. The minor is always 0 (the
        // era floor), matching the convention in MultiEraBlockDecoder.block().
        int protoMajor = MultiEraBlockDecoder.eraProtoMajorForArm(arm);
        byte[] issuer = MultiEraBlockDecoder.issuerPoolId(body);
        return Optional.of(
            new IngestBlock(point, block.blockNumber(), List.of(), protoMajor, 0, issuer));

      } catch (RuntimeException ignored) {
        // A bad block (truncated CBOR, corrupted bytes) must not abort the scan.
        // The ImmutableDb's own integrity checks prevent this in normal operation,
        // but a defensive skip here mirrors the full decoder's graceful-skip contract.
        return Optional.empty();
      }
    };
  }
}
