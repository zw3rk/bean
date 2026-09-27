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
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Synthetic {@link ChainDb.Block}s that survive the production settled-store content check.
 *
 * <p><b>Why this exists.</b> Since S-IMM-CRC, {@link FullNodeMain#openChainDb} opens the settled
 * store with {@link FullNodeMain#verifySettledBlockContent}: every settled read decodes the stored
 * header, checks that it names the block number, slot and hash the record is indexed under, and
 * runs the block-fetch verifier so the header's {@code block_body_hash} covers the body. A block
 * planted as {@code new ChainDb.Block(n, slot, madeUpHash, prev, madeUpHeader, madeUpBody)} does
 * not hash to its identity, so it reads back as a {@code StorageException} once it settles. That is
 * the check working, not a defect, and it must not be weakened for tests.
 *
 * <p>These blocks are built the other way round: a real Conway header (fixed filler for the keys
 * and proofs, which the content check does not verify) commits to an empty body's hash, and the
 * identity, block number, slot and parent hash are all DERIVED from that header. So they pass the
 * content check and the volatile-sidecar recovery validator, and they link into a chain that {@link
 * ChainDb#addBlock} accepts. They carry no transactions and no valid signatures: use them for
 * storage, rollback and boot-path tests, not for header or ledger validation.
 */
public final class SettledBlockFixtures {

  /** transaction_bodies=[] · transaction_witness_sets=[] · auxiliary_data_set={} · invalid=[]. */
  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private SettledBlockFixtures() {}

  /**
   * One block at {@code blockNo}/{@code slot} whose parent is {@code prevHash}. An empty or {@code
   * null} {@code prevHash} writes the genesis successor's CBOR {@code null}, which the store reads
   * as the empty hash of an origin parent.
   */
  public static ChainDb.Block block(long blockNo, long slot, byte[] prevHash) {
    byte[] bareHeader = bareHeader(blockNo, slot, prevHash);
    byte[] ns8Header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.CONWAY.telescopeIndex())
            .writeCborInCbor(bareHeader)
            .toByteArray();
    CborWriter body =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + EMPTY_BODY.size())
            .writeEncoded(bareHeader);
    EMPTY_BODY.forEach(body::writeEncoded);
    BlockHeader decoded = BlockHeader.decode(ns8Header);
    return new ChainDb.Block(
        decoded.blockNo(),
        decoded.slot(),
        decoded.headerHash(),
        decoded.prevHash(),
        ns8Header,
        body.toByteArray());
  }

  /**
   * A linked chain from origin: block {@code n} (0-based) sits at slot {@code slotSpacing * n + 1}
   * and names block {@code n - 1} as its parent; block 0 names origin.
   */
  public static List<ChainDb.Block> chainFromOrigin(int count, long slotSpacing) {
    List<ChainDb.Block> chain = new ArrayList<>(count);
    byte[] prev = new byte[0];
    for (int n = 0; n < count; n++) {
      ChainDb.Block b = block(n, slotSpacing * n + 1, prev);
      chain.add(b);
      prev = b.hash();
    }
    return List.copyOf(chain);
  }

  private static byte[] bareHeader(long blockNo, long slot, byte[] prevHash) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(blockNo) // 0 block_number
            .writeUInt(slot); // 1 slot
    if (prevHash == null || prevHash.length == 0) {
      w.writeNull(); // 2 prev_hash: nil at the genesis successor
    } else {
      w.writeBytes(prevHash); // 2 prev_hash
    }
    return w.writeBytes(filled(32, 0x11)) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_result
        .writeUInt(bodySize()) // 6 block_body_size
        .writeBytes(bodyHash()) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // 8 operational_cert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 protocol_version
        .writeBytes(filled(448, 0x77)) // body_signature
        .toByteArray();
  }

  private static int bodySize() {
    return EMPTY_BODY.stream().mapToInt(segment -> segment.length).sum();
  }

  /** block_body_hash = Blake2b256( || Blake2b256(segment_i) ). */
  private static byte[] bodyHash() {
    byte[] concatenated = new byte[EMPTY_BODY.size() * 32];
    for (int i = 0; i < EMPTY_BODY.size(); i++) {
      System.arraycopy(Blake2b.hash256(EMPTY_BODY.get(i)), 0, concatenated, i * 32, 32);
    }
    return Blake2b.hash256(concatenated);
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
