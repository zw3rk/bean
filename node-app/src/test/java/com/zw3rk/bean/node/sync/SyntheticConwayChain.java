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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;

/**
 * Test-only builder for a synthetic, linked <b>Conway</b> chain — real 10-field Praos header bodies
 * (so the VRF/lab-nonce fold evolves η exactly as the production {@code PeerHeaderValidator}/{@code
 * HeaderMonitor} fold does) inside era-tagged {@code cardanoBlock} arms with empty transaction
 * segments (so the UTxO fold is a no-op and no real witnesses are needed). Used to drive the TURBO
 * settled-residue catch-up + its multi-peer nonce checkpoint over a chain whose η at every point is
 * hand-derivable by folding the same headers — the "synthetic ground truth" pattern.
 *
 * <p>Shared by the {@code .sync} and {@code .node} test packages, hence public.
 */
public final class SyntheticConwayChain {

  private SyntheticConwayChain() {}

  public static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A bare Conway header {@code [header_body(10), kes_sig(448)]}. {@code vrf} seeds the (distinct
   * per block) VRF output the nonce fold consumes; {@code issuer}/{@code opcertCounter} drive the
   * op-cert-counter (CONS-5) state the checkpoint carries.
   */
  public static byte[] header(
      long blockNo, long slot, byte[] prevHash, int vrf, byte[] issuer, long opcertCounter) {
    return header(blockNo, slot, prevHash, vrf, issuer, opcertCounter, emptyBodyHash());
  }

  /** As {@link #header}, committing to the given {@code block_body_hash} (header item 7). */
  public static byte[] header(
      long blockNo,
      long slot,
      byte[] prevHash,
      int vrf,
      byte[] issuer,
      long opcertCounter,
      byte[] blockBodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo) // 0 block number
        .writeUInt(slot) // 1 slot
        .writeEncoded(
            prevHash.length == 0
                ? new byte[] {(byte) 0xf6}
                : new CborWriter().writeBytes(prevHash).toByteArray()) // 2 prev hash
        .writeBytes(issuer) // 3 issuer vkey (32)
        .writeBytes(filled(32, 0x22)) // 4 vrf vkey (32)
        .writeArrayHeader(2) // 5 vrf cert = [output(64), proof(80)]
        .writeBytes(filled(64, vrf))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1) // 6 block body size
        .writeBytes(blockBodyHash) // 7 block body hash
        .writeArrayHeader(4) // 8 operational cert = [hotVkey(32), counter, kesPeriod, sigma(64)]
        .writeBytes(filled(32, 0x55))
        .writeUInt(opcertCounter)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2) // 9 protocol version [major, minor]
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77)) // kes signature
        .toByteArray();
  }

  /**
   * A whole era-tagged Conway {@code cardanoBlock}: {@code [blockArm(7), [header, txBodies=[],
   * txWits=[], aux={}, invalid=[]]]}. The header sits at {@code eraBlock[0]} as the raw bare Praos
   * header (not tag-24-wrapped), exactly as on the wire — {@link
   * com.zw3rk.bean.node.replay.MultiEraReplay}/{@code BlockView} read it there.
   */
  public static byte[] block(
      long blockNo, long slot, byte[] prevHash, int vrf, byte[] issuer, long opcertCounter) {
    return blockCommitting(
        Era.CONWAY.blockArm(),
        blockNo,
        slot,
        prevHash,
        vrf,
        issuer,
        opcertCounter,
        emptyBodyHash());
  }

  /**
   * The {@code block_body_hash} of the empty body {@link #block} carries: {@code Blake2b256} over
   * the hashes of its four segments {@code [], [], {}, []} (cardano-ledger {@code hashTxSeq},
   * Conway/BlockBody.hs).
   */
  public static byte[] emptyBodyHash() {
    byte[][] segments = {{(byte) 0x80}, {(byte) 0x80}, {(byte) 0xa0}, {(byte) 0x80}};
    byte[] concat = new byte[segments.length * 32];
    for (int i = 0; i < segments.length; i++) {
      System.arraycopy(
          com.zw3rk.bean.crypto.Blake2b.hash256(segments[i]), 0, concat, i * 32, 32);
    }
    return com.zw3rk.bean.crypto.Blake2b.hash256(concat);
  }

  /**
   * As {@link #block} for the given Praos-family arm, the header committing to {@code bodyHash}.
   */
  public static byte[] blockCommitting(
      int arm,
      long blockNo,
      long slot,
      byte[] prevHash,
      int vrf,
      byte[] issuer,
      long opcertCounter,
      byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(arm) // 7 — the cardanoBlock arm (one above the ns8 index 6)
        .writeArrayHeader(5)
        .writeEncoded(header(blockNo, slot, prevHash, vrf, issuer, opcertCounter, bodyHash))
        .writeArrayHeader(0) // transaction bodies
        .writeArrayHeader(0) // transaction witness sets
        .writeMapHeader(0) // auxiliary data
        .writeArrayHeader(0) // invalid_transactions
        .toByteArray();
  }

  /**
   * The ns8 era-tagged Conway header {@code [telescopeIndex(6), #6.24(header)]} — the form the
   * ChainDb stores (what {@code BlockHeader.decode} + the nonce folds read), as opposed to the bare
   * {@code eraBlock[0]} header inside {@link #block}.
   */
  public static byte[] ns8Header(
      long blockNo, long slot, byte[] prevHash, int vrf, byte[] issuer, long opcertCounter) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(
            Era.CONWAY.telescopeIndex()) // 6 — the ns8 header index (one below the block arm)
        .writeCborInCbor(header(blockNo, slot, prevHash, vrf, issuer, opcertCounter))
        .toByteArray();
  }

  /**
   * The block/header hash of an era-tagged block (Blake2b of the bare header — arm-independent).
   */
  public static byte[] hashOf(byte[] eraTaggedBlock) {
    return point(eraTaggedBlock).headerHash();
  }

  /** The parent hash the era-tagged block links onto. */
  public static byte[] prevHashOf(byte[] eraTaggedBlock) {
    return point(eraTaggedBlock).prevHash();
  }

  private static EraHeaderPoint point(byte[] eraTaggedBlock) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(
            java.lang.foreign.MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    int arm = (int) r.readUInt();
    r.readArrayHeader();
    byte[] hdr = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    return EraHeaderPoint.fromSegwitHeader(arm, hdr);
  }
}
