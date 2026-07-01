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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Decode <b>any era's</b> block into the indexer's {@link BlockTransaction}s — the from-genesis
 * complement to {@link ImmutableDbBackfill#conway()} (which is Conway-only). The decoders all exist
 * already (the node validates the whole chain from genesis with them); this is the decode-only
 * <em>projection</em> seam — the indexer projects, it does not validate (no consensus, no ledger
 * rules), so it is much smaller than the node's replay. One decoder set, two consumers.
 *
 * <ul>
 *   <li><b>Byron</b> — {@link ByronTx} (a separate, non-segwit block + tx form). Byron has no
 *       assets/datums/scripts/certificates and no phase-2, so each tx maps to a Conway-model {@link
 *       Transaction} with {@code (address, coin)} outputs only, every tx valid.
 *   <li><b>Shelley → Babbage</b> — the segregated-witness envelope (same shape as Conway); the
 *       segments feed {@link ConwayBlockBody#decode(List, boolean)} with {@code preConway=true}
 *       (the lenient value domain). Shelley/Allegra/Mary carry three segments, Alonzo/Babbage four.
 *   <li><b>Conway</b> — the existing strict path via {@link BlockView#bodySegments()}.
 *   <li><b>Dijkstra / unknown</b> — empty (skipped); Dijkstra codecs are pending the CDDL freeze.
 * </ul>
 *
 * <p>{@link BlockView} resolves the era from its wire tag for <em>every</em> era, but only yields
 * body segments for Conway (its {@code codecsImplemented} gate, the node's fail-loud guard). So for
 * pre-Conway segwit blocks we extract the (byte-identical) envelope segments here.
 */
public final class MultiEraBlockDecoder {

  private static final byte[] EMPTY_WITNESS_BYTES =
      new CborWriter().writeMapHeader(0).toByteArray();
  private static final WitnessSet EMPTY_WITNESS = ConwayTx.decodeWitnessSet(EMPTY_WITNESS_BYTES);

  private MultiEraBlockDecoder() {}

  /**
   * The transactions of an era-tagged block for indexing, or empty if bean-index cannot decode the
   * era (Dijkstra pre-freeze / unknown). The chain point + block number are taken from the store/
   * header envelope by the caller, not from here.
   */
  public static Optional<List<BlockTransaction>> transactions(byte[] blockBytes) {
    // Dispatch on the raw cardanoBlock arm, not the Era registry: Byron is arm 0 (EBB) AND arm 1
    // (main block) — the main-block arm 1 is not a registry blockArm — so `era()` returns empty for
    // it. Byron blocks pass through verbatim (ByronTx reads the whole [arm, block]);
    // Shelley→Babbage
    // are arms 2-6 (preConway), Conway is arm 7, Dijkstra arm 8 (skipped, codecs pending).
    //
    // We read ONLY the union arm here, never the body — the arm alone decides the projection. For
    // the eras bean-index does not project (Dijkstra arm 8, unknown) this skips WITHOUT touching
    // the
    // body, so a malformed/empty or short body (e.g. the pre-freeze `[8, []]` placeholder, or a
    // truncated Dijkstra block) is skipped cleanly instead of underflowing on a segment read.
    // BlockView.decode eagerly reads the header + segments for the "parsed" eras (Conway AND
    // Dijkstra), so calling it up front on a body-less arm-8 block underflows; deferring it to the
    // Conway branch — the only arm that needs the decoded segments — also avoids that wasted
    // decode.
    int arm = blockArm(blockBytes);
    if (arm == 0) {
      // Byron EBB (epoch boundary block): carries no transactions and shares its slot with the
      // first
      // regular block of the epoch. Skip it (Optional.empty ⇒ the backfill drops the block) so the
      // index's strictly-monotonic apply never sees two blocks at one slot. Mainnet has a Byron EBB
      // per epoch; preprod's minimal Byron never exercised this, so only the mainnet fold exposed
      // it.
      return Optional.empty();
    }
    if (arm < Era.SHELLEY.blockArm()) { // 1 — Byron main block
      return Optional.of(byronTransactions(blockBytes));
    }
    if (arm == Era.CONWAY.blockArm()) { // 7
      return Optional.of(
          ConwayBlockBody.decode(BlockView.decode(blockBytes).bodySegments()).transactions());
    }
    if (arm < Era.CONWAY.blockArm()) { // 2-6 — Shelley/Allegra/Mary/Alonzo/Babbage
      return Optional.of(ConwayBlockBody.decode(segwitSegments(blockBytes), true).transactions());
    }
    return Optional.empty(); // Dijkstra (arm 8, codecs pending the CDDL freeze) or unknown
  }

  /**
   * Peek the {@code cardanoBlock} union arm (era index) from {@code [arm, eraBlock]} — optionally
   * wrapped in a tag-24 (Serialised) envelope — <b>without decoding the body</b>. The arm alone
   * drives the era dispatch in {@link #transactions}, and reading only it lets us skip an era
   * bean-index does not project (Dijkstra, unknown) before ever touching a possibly malformed/short
   * body. Mirrors the arm read in {@link BlockView#decode} and {@link #segwitSegments}.
   */
  private static int blockArm(byte[] blockBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(blockBytes));
    if (r.peekMajorType() == 6) { // optional tag-24 (Serialised) wrapper
      r = new CborReader(r.readCborInCbor());
    }
    r.readArrayHeader(); // [arm, eraBlock]
    return (int) r.readUInt();
  }

  /**
   * An {@link ImmutableDbBackfill.BlockDecoder} that folds every era (the from-genesis backfill).
   * Captures the block-producer pool id (the ledger-accounting reward-calc input) alongside the
   * transactions — {@link #conway()} already did this, but the all-era path previously dropped the
   * header, so from-genesis reward tallies were empty (W1b of
   * lode/plan/from-genesis-accounting-and-checkpoint.md).
   */
  public static ImmutableDbBackfill.BlockDecoder allEras() {
    return sb ->
        transactions(sb.body())
            .map(
                txs ->
                    new IngestBlock(
                        new IndexPoint(sb.slotNo(), sb.hash()),
                        sb.blockNo(),
                        txs,
                        IngestBlock.UNKNOWN_PROTO,
                        IngestBlock.UNKNOWN_PROTO,
                        issuerPoolId(sb.body())));
  }

  /**
   * The block producer's pool id ({@code Blake2b-224(issuer cold vkey)}) for an era-tagged block,
   * or an empty array when the era carries no pool issuer (Byron) or is not decodable (Dijkstra /
   * unknown). Era-dispatched by the raw {@code cardanoBlock} arm (mirrors {@code
   * MultiEraStakingReplay.issuerPoolId}): the Praos header reader for Babbage/Conway (arm 6/7), the
   * TPraos header's issuer field for Shelley→Alonzo (arm 2–5). Overlay/BFT blocks
   * (pre-decentralisation) carry a genesis-delegate issuer that simply won't match a registered
   * pool — correct, they earn no pool reward. One structural pass over the header envelope; the
   * segments (skipped) are not needed.
   */
  static byte[] issuerPoolId(byte[] blockBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(blockBytes));
    if (r.peekMajorType() == 6) { // optional tag-24 (Serialised) wrapper — the live BlockFetch path
      r = new CborReader(r.readCborInCbor());
    }
    r.readArrayHeader(); // [arm, eraBlock]
    int arm = Math.toIntExact(r.readUInt());
    if (arm < Era.SHELLEY.blockArm() || arm > Era.CONWAY.blockArm()) {
      // Byron (arm 0 EBB / 1 main) carries no stake; Dijkstra (arm 8) / unknown is skipped anyway.
      return new byte[0];
    }
    r.readArrayHeader(); // eraBlock = [header, seg0, …]
    byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    // Babbage/Conway (arm 6/7) use the Praos header; Shelley→Alonzo (arm 2–5) the TPraos header.
    return arm >= Era.BABBAGE.blockArm()
        ? BlockHeader.issuerPoolId(header)
        : Blake2b.hash224(TPraosHeader.decode(header).issuerVkey());
  }

  /**
   * Extract the segregated-witness body segments from a pre-Conway segwit block {@code [arm,
   * [header, seg0, seg1, seg2, (seg3)]]} — the header is skipped (the indexer takes the point from
   * the block store/envelope). Byte-identical to the Conway envelope; {@link BlockView} only yields
   * these for Conway (the codecs gate), so we extract them here for the earlier eras.
   */
  private static List<byte[]> segwitSegments(byte[] blockBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(blockBytes));
    if (r.peekMajorType() == 6) { // optional tag-24 (Serialised) wrapper
      r = new CborReader(r.readCborInCbor());
    }
    r.readArrayHeader(); // [arm, eraBlock]
    r.readUInt(); // arm — the era is resolved by BlockView
    long n = r.readArrayHeader(); // eraBlock = [header, seg0, …]
    r.readRawItem(); // header
    List<byte[]> segments = new ArrayList<>();
    for (long i = 1; i < n; i++) {
      segments.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    return segments;
  }

  /**
   * Map a Byron block's transactions to the indexer's model. Byron {@code (txId, inputs, (address,
   * coin) outputs)} → a Conway-model {@link Transaction}: inputs are output references, outputs
   * carry the Byron bootstrap address + an ada-only value, and there are no
   * assets/datums/scripts/witness-set-scripts/auxiliary-data — so every tx is valid with an empty
   * witness set.
   */
  private static List<BlockTransaction> byronTransactions(byte[] blockBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(blockBytes));
    // ByronTx reads a raw [arm, block]; unwrap the optional #6.24 wrapper the live BlockFetch path
    // carries (the settled-store path is already unwrapped).
    byte[] raw =
        r.peekMajorType() == 6 ? r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE) : blockBytes;
    List<ByronTx> byronTxs = ByronTx.decodeBlockTxs(raw);
    List<BlockTransaction> out = new ArrayList<>(byronTxs.size());
    for (ByronTx bt : byronTxs) {
      List<Transaction.Input> inputs =
          bt.inputs().stream().map(i -> new Transaction.Input(i.txId(), i.index())).toList();
      List<Transaction.Output> outputs =
          bt.outputs().stream()
              .map(
                  o ->
                      new Transaction.Output(
                          o.address(), new Transaction.Value(o.coin(), MultiAsset.EMPTY)))
              .toList();
      Transaction tx = new Transaction(bt.txId(), inputs, outputs, 0L);
      out.add(
          new BlockTransaction(tx, new byte[0], EMPTY_WITNESS, EMPTY_WITNESS_BYTES, null, true));
    }
    return out;
  }
}
