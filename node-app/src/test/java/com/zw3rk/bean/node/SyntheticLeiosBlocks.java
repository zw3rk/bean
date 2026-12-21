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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.OperationalCert;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Optional;

/**
 * Test fixtures: structurally-valid magic-164-respin (v2 / 12-field header, non-segwit body)
 * Dijkstra blocks with dummy signatures — enough for every decode path (BlockView, PraosHeader,
 * NonSegregatedBlockBody) without a KES/VRF key ceremony. Used by the WP7 certification-gated
 * EB-fold tests and any test needing an announcing/certifying block shape.
 */
public final class SyntheticLeiosBlocks {

  private SyntheticLeiosBlocks() {}

  /** A built block: the bare cardanoBlock arm bytes and the header hash (the block id). */
  public record Built(byte[] block, byte[] headerHash) {}

  /**
   * A {@code leios_certificate} the block-body decoder admits: {@code [signers, signature]} with a
   * 4-byte signers bitfield and, as signature, the compressed point at infinity of BLS12-381 G1
   * ({@code 0xc0} then 47 zero bytes), which the Haskell decoder admits and the installed point
   * check ({@code DijkstraCertificateSlots}) accepts. It is not a valid BLS signature over
   * anything. Use it where a test needs a certifying block and does not care about the
   * certificate's content (cardano-ledger {@code d93c654699c8f10c883a625168f65dd387abc695}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-206}).
   */
  public static byte[] wellFormedCertificate() {
    byte[] infinity = new byte[48];
    infinity[0] = (byte) 0xc0;
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(new byte[4])
        .writeBytes(infinity)
        .toByteArray();
  }

  /** The raw CBOR {@code leios_announcement = [announced_eb(32), announced_eb_size]}. */
  public static byte[] announcement(byte[] ebHash, long ebSize) {
    return new CborWriter().writeArrayHeader(2).writeBytes(ebHash).writeUInt(ebSize).toByteArray();
  }

  /**
   * A v2 Dijkstra block {@code [8, [header, block_body]]}: 12-field header (dummy VRF/KES/opcert
   * bytes) + the non-segwit 4-element body. {@code announcementCbor}/{@code leiosCert} may be null;
   * {@code bodyTxs} are 3-element {@code [body, wits, aux/nil]} transactions (usually empty).
   *
   * <p>{@code leiosCert} is spliced in verbatim as one element of the body, so it must be exactly
   * one CBOR item, as a certificate is. A run of bytes that is not one item closes the body array
   * early and leaves bytes after the block: fifty {@code 0x77} are two 23-byte text strings and two
   * bytes over, so the block ends before {@code 77 77 f6}. No node decodes that as a block. The
   * block-fetch client fails on "trailing bytes in CBOR-in-CBOR" (ouroboros-network {@code
   * 2fb69829a1}, {@code ouroboros-network/api/lib/Ouroboros/Network/Block.hs:477-483}, {@code
   * fromSerialised}), the stores on {@code TrailingDataError} (ouroboros-consensus {@code
   * 0ce94ef215}, {@code Storage/ImmutableDB/Impl/Iterator.hs:741-754}), and {@code
   * BlockView.decode} refuses it too. So this builder refuses such a certificate instead of
   * building bytes that only look like a certifying block; use {@link #wellFormedCertificate()}
   * when the content does not matter.
   */
  public static Built v2Block(
      long blockNo,
      long slot,
      byte[] prevHash,
      byte[] announcementCbor,
      boolean certified,
      byte[] leiosCert,
      List<byte[]> bodyTxs) {
    return v2Block(blockNo, slot, prevHash, announcementCbor, certified, leiosCert, bodyTxs, null);
  }

  /**
   * As {@link #v2Block}, with an in-body Peras certificate segment (one CBOR item, spliced verbatim
   * as the body's peras_certificate field; {@code null} = absent/nil). R2 C-1 fold tests.
   */
  public static Built v2Block(
      long blockNo,
      long slot,
      byte[] prevHash,
      byte[] announcementCbor,
      boolean certified,
      byte[] leiosCert,
      List<byte[]> bodyTxs,
      byte[] perasCertSegment) {
    if (leiosCert != null) {
      requireOneCborItem("leiosCert", leiosCert);
    }
    if (perasCertSegment != null) {
      requireOneCborItem("perasCertSegment", perasCertSegment);
    }
    byte[] body =
        NonSegregatedBlockBody.assemble(
            Optional.empty(),
            bodyTxs,
            Optional.ofNullable(leiosCert),
            Optional.ofNullable(perasCertSegment));
    byte[] headerBody =
        BlockForge.headerBodyV2(
            blockNo,
            slot,
            prevHash,
            filled(32, 0x21), // issuer vkey (dummy)
            filled(32, 0x22), // vrf vkey (dummy)
            new BlockForge.VrfCert(filled(64, 0x23), filled(80, 0x24)),
            body.length,
            Blake2b.hash256(body),
            new OperationalCert(filled(32, 0x25), 0, 0, filled(64, 0x26)),
            12,
            0,
            certified,
            Optional.ofNullable(announcementCbor));
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(headerBody)
            .writeBytes(filled(448, 0x27)) // dummy Sum6KES signature
            .toByteArray();
    byte[] block =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8) // the Dijkstra cardanoBlock arm
            .writeArrayHeader(2)
            .writeEncoded(header)
            .writeEncoded(body)
            .toByteArray();
    return new Built(block, Blake2b.hash256(header));
  }

  /** Fail loudly when {@code cbor} is not exactly one CBOR item (see {@link #v2Block}). */
  private static void requireOneCborItem(String what, byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    try {
      r.skipValue();
    } catch (RuntimeException notCbor) {
      throw new IllegalArgumentException(what + " is not a CBOR item", notCbor);
    }
    if (r.hasRemaining()) {
      throw new IllegalArgumentException(
          what
              + " must be exactly one CBOR item, but "
              + (cbor.length - r.position())
              + " of its "
              + cbor.length
              + " bytes follow the first item: the block built around it would not be one block."
              + " Use SyntheticLeiosBlocks.wellFormedCertificate().");
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
