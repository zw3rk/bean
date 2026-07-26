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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.follow.FollowBlock;
import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Builds a <b>linked, decode-valid</b> Conway chain for the relay-follow tests: each block is a
 * real {@code ns8}-tagged Conway header ({@code [6, [header_body, kes_sig]]}) whose {@code
 * prev_hash} links the previous block's header hash, so {@link BlockHeader#decode} parses it and
 * the upstream/relay agree on the chain identity. The body is a minimal era-tagged Conway block;
 * the relay never decodes it (it validates nothing) — it round-trips the bytes verbatim.
 */
public final class RelayChainFixtures {

  private RelayChainFixtures() {}

  private static final byte[] EMPTY_HASH = new byte[0];

  /** transaction_bodies=[] · transaction_witness_sets=[] · auxiliary_data_set={} · invalid=[]. */
  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  /** A block in the fixture chain: its identity + the verbatim bytes the upstream stores/serves. */
  public record Blk(
      long blockNo, long slot, byte[] headerHash, byte[] prevHash, byte[] ns8Header, byte[] body) {
    public Point point() {
      return Point.at(slot, headerHash);
    }

    public FollowBlock followBlock() {
      return new FollowBlock(blockNo, slot, headerHash, prevHash, ns8Header, body);
    }

    ChainDb.Block stored() {
      return new ChainDb.Block(blockNo, slot, headerHash, prevHash, ns8Header, body);
    }
  }

  /** A genesis-rooted chain of {@code count} blocks (block 0 with a null prev_hash). */
  public static List<Blk> chain(int count) {
    return chainFrom(0, count, EMPTY_HASH, 100);
  }

  /**
   * {@code count} blocks starting at {@code firstBlockNo}, the first linking {@code firstPrev} (an
   * empty array ⇒ a genesis successor, null prev_hash), slots starting at {@code firstSlot}.
   */
  public static List<Blk> chainFrom(
      long firstBlockNo, int count, byte[] firstPrev, long firstSlot) {
    List<Blk> out = new ArrayList<>(count);
    byte[] prev = firstPrev;
    for (int i = 0; i < count; i++) {
      long blockNo = firstBlockNo + i;
      long slot = firstSlot + i * 10L;
      byte[] header = conwayHeader(blockNo, slot, prev, bodyHashOf(EMPTY_BODY));
      byte[] hash = Blake2b.hash256(header);
      out.add(new Blk(blockNo, slot, hash, prev, ns8(header), conwayBlock(header, EMPTY_BODY)));
      prev = hash;
    }
    return out;
  }

  /** Seed {@code chainDb} with the fixture blocks (in order; each links the previous tip). */
  public static void seed(ChainDb chainDb, List<Blk> blocks) {
    for (Blk b : blocks) {
      if (!chainDb.addBlock(b.stored())) {
        throw new IllegalStateException("fixture block " + b.blockNo() + " did not link the tip");
      }
    }
  }

  // ---- header / block synthesis -----------------------------------------------------------------

  /**
   * A Conway header [header_body(10 fields), body_signature]; prev_hash null when {@code prev}
   * empty.
   */
  private static byte[] conwayHeader(long blockNo, long slot, byte[] prev, byte[] bodyHash) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(blockNo) // 0 block_number
            .writeUInt(slot); // 1 slot
    if (prev.length == 0) {
      w.writeNull(); // 2 prev_hash (genesis successor)
    } else {
      w.writeBytes(prev); // 2 prev_hash
    }
    return w.writeBytes(filled(32, 0x11)) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert = [output, proof]
        .writeUInt(4) // 6 block_body_size
        .writeBytes(bodyHash) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // 8 operational_cert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 protocol_version = [major, minor]
        .writeBytes(filled(448, 0x77)) // body_signature
        .toByteArray();
  }

  /** The ns8 era-tagged header ChainSync delivers: {@code [CONWAY_ERA, conwayHeader]}. */
  private static byte[] ns8(byte[] conwayHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(conwayHeader)
        .toByteArray();
  }

  /** An era-tagged Conway block {@code [7, [header, ...segments]]}. */
  private static byte[] conwayBlock(byte[] header, List<byte[]> segments) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(7) // Conway block union arm
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(header);
    for (byte[] segment : segments) {
      w.writeEncoded(segment);
    }
    return w.toByteArray();
  }

  /** block_body_hash = Blake2b256( || Blake2b256(segment_i) ). */
  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
