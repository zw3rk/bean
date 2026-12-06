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
package com.zw3rk.bean.node.mithril.history;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.network.protocols.leios.LeiosSpecPin;
import com.zw3rk.bean.node.mithril.BlockSource;
import com.zw3rk.bean.node.mithril.ImmutableBlock;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * One block, decoded once from its verbatim {@code [eraIdx, eraBlock]} ImmutableDB chunk-item bytes
 * (the shape {@link com.zw3rk.bean.consensus.runtime.ImmutableChunk#blocks} yields), into
 * everything the Mithril history backfill (MW4, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §5 MW4) needs: the chain-linkage
 * fields (for the configured-genesis-hash hash-chain check, M1), the per-tx hashes (for {@link
 * BlockSource}, I5), and the reconstruction input (for {@link ImmutableBlock} / {@link
 * com.zw3rk.bean.node.mithril.ImmutableFileReconstructor}, OQ-1a).
 *
 * <p>Two eras, one seam:
 *
 * <ul>
 *   <li><b>Byron</b> (era tag 0 EBB / 1 main) — header fields and the block-identity hash via
 *       {@link EraHeaderPoint#fromByronHeader}, exactly the formula {@code
 *       com.zw3rk.bean.ledger.byron.ByronBlock#decode} uses ({@code Blake2b256(0x82 ‖ tag ‖
 *       header)}), so the two can never disagree on chain linkage. Transaction hashes via {@link
 *       ByronTx#decodeBlockTxs} (an EBB always yields none — it is a deterministic boundary marker,
 *       never a range-shifting block, draft §3.2).
 *   <li><b>Segwit</b> (era tag ≥ 2, Shelley…Dijkstra) — header fields via {@link
 *       EraHeaderPoint#fromSegwitHeader} over the block's {@code [header_body, body_signature]}
 *       item; transaction hashes are {@code Blake2b256} of each verbatim {@code transaction_body}
 *       item ({@link ConwayTx#txId}), read through {@link TxPartGrammar#items} at the block's own
 *       decoder version ({@link TxPartGrammar#decoderVersionOfBlockArm}) so a Dijkstra (arm ≥ 8)
 *       header-first record splits the same way the node's own decoder would — <b>every</b> body is
 *       read, phase-2-invalid ones included (draft §3.2, REVIEW L3: the {@code
 *       invalid_transactions} set is never consulted here).
 * </ul>
 *
 * <p>{@code epochNo} is meaningful only for a Byron block ({@code isEbb} or not): mainnet/preprod's
 * ImmutableDB chunk size is exactly the Byron genesis epoch length ({@link
 * ImmutableChunkInfo#numRegularBlocks()} = {@code 10 * k} — {@link ImmutableChunkInfo}'s own class
 * Javadoc), so a Byron block's epoch and its chunk number coincide; {@link
 * ImmutableChunkInfo#chunkNoOfSlot} applied to this block's absolute slot gives it directly, with
 * no separate epoch field to track.
 */
public record DecodedBlock(
    int eraTag,
    boolean isEbb,
    long epochNo,
    long blockNo,
    long slot,
    byte[] hash,
    byte[] prevHash,
    List<byte[]> txHashes,
    byte[] rawItem) {

  public DecodedBlock {
    hash = hash.clone();
    prevHash = prevHash.clone();
    rawItem = rawItem.clone();
    List<byte[]> copied = new ArrayList<>(txHashes.size());
    for (byte[] h : txHashes) {
      copied.add(h.clone());
    }
    txHashes = List.copyOf(copied);
  }

  /** Decode one chunk-item's bytes, dispatching on its {@code eraIdx} (Byron vs segwit). */
  public static DecodedBlock decode(byte[] rawItem, ImmutableChunkInfo chunkInfo) {
    CborReader peek = new CborReader(MemorySegment.ofArray(rawItem));
    peek.readArrayHeader(); // [eraIdx, eraBlock]
    int eraTag = (int) peek.readUInt();
    return eraTag < 2 ? decodeByron(rawItem, eraTag, chunkInfo) : decodeSegwit(rawItem, eraTag);
  }

  private static DecodedBlock decodeByron(byte[] rawItem, int tag, ImmutableChunkInfo chunkInfo) {
    // Mirrors com.zw3rk.bean.ledger.byron.ByronBlock#decode's own header extraction exactly
    // (same [tag, [header, ...]] navigation) without depending on that class, which this package
    // does not own; EraHeaderPoint#fromByronHeader computes the identical hash formula, so the two
    // decoders can never disagree about a block's identity or linkage.
    CborReader r = new CborReader(MemorySegment.ofArray(rawItem));
    r.readArrayHeader(); // [tag, block]
    r.readUInt(); // tag (already known)
    MemorySegment inner = r.readRawItem(); // [header, body, extra] (main) or [header, extra] (EBB)
    CborReader ir = new CborReader(inner);
    ir.readArrayHeader();
    byte[] headerBytes = CborSegments.bytes(ir.readRawItem());

    EraHeaderPoint point =
        EraHeaderPoint.fromByronHeader(tag, headerBytes, chunkInfo.numRegularBlocks());
    List<byte[]> txHashes = new ArrayList<>();
    for (ByronTx tx : ByronTx.decodeBlockTxs(rawItem)) {
      txHashes.add(tx.txId());
    }
    long epochNo = chunkInfo.chunkNoOfSlot(point.slot());
    return new DecodedBlock(
        tag,
        tag == 0,
        epochNo,
        point.blockNo(),
        point.slot(),
        point.headerHash(),
        point.prevHash(),
        txHashes,
        rawItem);
  }

  private static DecodedBlock decodeSegwit(byte[] rawItem, int eraTag) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawItem));
    r.readArrayHeader(); // [eraIdx, eraBlock]
    r.readUInt(); // eraIdx (already known)
    int decoderVersion = TxPartGrammar.decoderVersionOfBlockArm(eraTag);
    // eraBlock = [header, bodies, witnessSets, aux, invalid?] (or [header, block_body], CN23)
    long blockFields = r.readArrayHeader();

    long headerStart = r.position();
    r.skipValue(); // header = [header_body, body_signature]
    byte[] headerBytes = r.copyBytes(headerStart, r.position());

    if (eraTag >= 8 && (blockFields < 0 || blockFields == 2)) {
      // CN23: a CIP-176 non-segregated Dijkstra block, [header, block_body] (the same test as
      // ChainStore.computeSegwitBodyHash / BlockView.isNonSegregatedDijkstra). Its single body
      // element is the whole block_body, not an array of transaction_body items: hashing its
      // top-level fields as transactions gave a wrong leaf for every Dijkstra block (and so wrong
      // CTx / master-MMR roots). Read the transactions with the one reader the follow path uses.
      byte[] blockBody = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      EraHeaderPoint dijkstraPoint = EraHeaderPoint.fromSegwitHeader(eraTag, headerBytes);
      List<ConwayBlockBody.BlockTransaction> txs =
          ConwayBlockBody.decodeNonSegregated(blockBody, LeiosSpecPin.ERA_PROTOCOL_MAJOR)
              .transactions();
      List<byte[]> txHashes = new ArrayList<>(txs.size());
      for (ConwayBlockBody.BlockTransaction t : txs) {
        txHashes.add(ConwayTx.txId(t.bodyBytes()));
      }
      return new DecodedBlock(
          eraTag,
          false,
          0,
          dijkstraPoint.blockNo(),
          dijkstraPoint.slot(),
          dijkstraPoint.headerHash(),
          dijkstraPoint.prevHash(),
          txHashes,
          rawItem);
    }

    long bodiesStart = r.position();
    TxPartGrammar.skipBodySegment(r, 0, decoderVersion); // transaction_bodies
    byte[] bodiesBytes = r.copyBytes(bodiesStart, r.position());

    EraHeaderPoint point = EraHeaderPoint.fromSegwitHeader(eraTag, headerBytes);
    List<byte[]> bodies = TxPartGrammar.items(bodiesBytes, TxPartGrammar.Part.BODY, decoderVersion);
    List<byte[]> txHashes = new ArrayList<>(bodies.size());
    for (byte[] body : bodies) {
      txHashes.add(ConwayTx.txId(body));
    }
    return new DecodedBlock(
        eraTag,
        false,
        0,
        point.blockNo(),
        point.slot(),
        point.headerHash(),
        point.prevHash(),
        txHashes,
        rawItem);
  }

  /**
   * This block as the I5 seam ({@link BlockSource}) the CTx/CDB population code is written against.
   */
  public BlockSource toBlockSource() {
    return new BlockSource(blockNo, slot, hash, prevHash, txHashes, rawItem);
  }

  /** This block as {@link ImmutableFileReconstructor}'s input. */
  public ImmutableBlock toImmutableBlock() {
    return new ImmutableBlock(slot, isEbb, epochNo, hash, rawItem);
  }
}
