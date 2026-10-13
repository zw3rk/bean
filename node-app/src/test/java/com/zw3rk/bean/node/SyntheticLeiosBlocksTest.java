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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The synthetic Leios block builder builds what a node can decode: one era-tagged block and nothing
 * after it.
 *
 * <p>A block is read whole on every path the Haskell node reads one. The era wrapper is a definite
 * pair (ouroboros-consensus {@code 0ce94ef215}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/AcrossEras.hs:145-149},
 * {@code decodeNS}: {@code enforceSize "decodeNS" 2}). The block-fetch client fails on bytes after
 * the block ({@code Serialisation/SerialiseNodeToNode.hs:123}, {@code unwrapCBORinCBOR}, and
 * ouroboros-network {@code 2fb69829a1}, {@code
 * ouroboros-network/api/lib/Ouroboros/Network/Block.hs:477-483}, {@code fromSerialised}: "trailing
 * bytes in CBOR-in-CBOR"), and so do the stores ({@code
 * Storage/ImmutableDB/Impl/Iterator.hs:741-754} and {@code Storage/VolatileDB/Impl.hs:341-354},
 * {@code TrailingDataError}). {@link BlockView#decode} follows that rule.
 *
 * <p>The builder splices its {@code leiosCert} argument in verbatim. Two dozen test classes passed
 * it opaque filler (fifty {@code 0x77}, sixteen {@code 0x0c}), which is not one CBOR item: the body
 * array closed inside the filler and the rest trailed the block. Their certifying blocks were
 * therefore not blocks, and once the decoder read a block whole the fold sink took them for
 * undecodable and applied them body-only. The builder now refuses such a certificate.
 */
final class SyntheticLeiosBlocksTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SyntheticLeiosBlocks.Built certifying(byte[] certificate) {
    return SyntheticLeiosBlocks.v2Block(2, 111, filled(32, 1), null, true, certificate, List.of());
  }

  /** The valid neighbour: a certifying block is one block, and its certificate is in its slot. */
  @Test
  void aCertifyingBlockIsExactlyOneBlock() {
    byte[] certificate = SyntheticLeiosBlocks.wellFormedCertificate();
    SyntheticLeiosBlocks.Built certRb = certifying(certificate);

    BlockView view = BlockView.decode(certRb.block()); // refuses a wrapper that is not a pair, and
    // bytes after the block
    assertTrue(view.isNonSegregatedDijkstra());
    assertArrayEquals(certRb.headerHash(), view.headerHash());
    assertArrayEquals(
        certificate,
        NonSegregatedBlockBody.decode(view.bodySegments().get(0)).leiosCertificate().orElseThrow(),
        "the certificate is the body's leios_certificate element, whole");
    assertTrue(
        view.bodyHashMatches(view.header().bodyHash()),
        "the header commits to the body the block carries");
  }

  /** Opaque content is fine as long as it is one item: only the framing is the builder's rule. */
  @Test
  void anOpaqueCertificateOfOneItemStillBuildsOneBlock() {
    byte[] opaque = new CborWriter().writeBytes(filled(50, 0x77)).toByteArray();

    BlockView view = BlockView.decode(certifying(opaque).block());
    assertArrayEquals(
        opaque,
        NonSegregatedBlockBody.decode(view.bodySegments().get(0)).leiosCertificate().orElseThrow());
  }

  /**
   * The filler the fixtures used is not a certificate: fifty {@code 0x77} are a 23-byte text string
   * and 26 bytes more (a second text string and two bytes over), sixteen {@code 0x0c} are sixteen
   * integers.
   */
  @Test
  void aCertificateThatIsNotOneCborItemIsRefused() {
    IllegalArgumentException fifty =
        assertThrows(IllegalArgumentException.class, () -> certifying(filled(50, 0x77)));
    assertTrue(
        fifty.getMessage().contains("26 of its 50 bytes follow the first item"), fifty::getMessage);

    IllegalArgumentException sixteen =
        assertThrows(IllegalArgumentException.class, () -> certifying(filled(16, 0x0C)));
    assertTrue(
        sixteen.getMessage().contains("15 of its 16 bytes follow the first item"),
        sixteen::getMessage);
  }
}
