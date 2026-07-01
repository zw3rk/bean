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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #125 — a stock leios-node cannot block-fetch (sync) from bean's relay: it fails
 * decoding a bean-forged Dijkstra ranking block with {@code DeserialiseFailure "expected list len"}
 * and {@code ShutdownPeer}s the connection.
 *
 * <p><b>Root cause.</b> The Dijkstra block body's {@code leios_cert} segment (arm-8 body segment 4)
 * is, per {@code dijkstra.cddl}, {@code leios_cert / nil} where the no-cert placeholder is {@code
 * leios_cert = []} — an <b>empty CBOR array</b> ({@code 0x80}). A stock leios-node decodes this
 * field with cborg's {@code decodeListLen}, which requires a <em>definite</em> array-length header.
 * bean's forge emitted CBOR {@code null} ({@code 0xf6}) instead, so {@code decodeListLen} threw
 * {@code "expected list len"} inside {@code decodeBlock}. (The four Conway body segments and the
 * block's own 7-element array were already definite; only the {@code leios_cert} slot was wrong.)
 *
 * <p>This pins that a bean-forged no-cert arm-8 ranking block emits {@code leios_cert} as the
 * {@code []} definite-array placeholder ({@code 0x80}) — so a {@code decodeListLen} reader succeeds
 * — and {@code peras_cert} as {@code nil} ({@code 0xf6}), byte-matching the real testnet golden
 * {@code rb-81117} and every observed magic-164 RB. Before the fix, segment 4 was {@code 0xf6} and
 * the {@code readArrayHeader()} below (the exact operation the stock {@code decodeListLen}
 * performs) threw; after the fix it reads an empty list.
 */
final class Regression_125_dijkstra_leios_cert_definite_list {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static byte[] bytes(int seed, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (seed + i);
    }
    return a;
  }

  private static ForgeLoop freshLoop(Path dir, int protocolMajor) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(
        chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, protocolMajor, 0);
  }

  /** The arm-8 ranking block's body segments: {@code [8, [header, seg0..seg5]]} → seg0..seg5. */
  private static List<byte[]> bodySegments(byte[] cardanoBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(cardanoBlock));
    r.readArrayHeader(); // [arm, block]
    r.readUInt(); // arm 8
    long n = r.readArrayHeader(); // [header, seg0..seg5]
    r.readRawItem(); // skip header
    byte[][] segs = new byte[(int) n - 1][];
    for (int i = 0; i < n - 1; i++) {
      segs[i] = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    }
    return List.of(segs);
  }

  @Test
  void forgedNoCertLeiosSegmentIsADefiniteListNotNull(@TempDir Path dir) throws IOException {
    // Forge an empty (no-cert) arm-8 Dijkstra ranking block — the common case a relay serves.
    ForgeLoop loop = freshLoop(dir, Era.DIJKSTRA.protocolMajorLow());
    Ratio one = Ratio.of(1, 1); // f = sigma = 1 ⇒ leads every slot
    ForgeLoop.Forged forged = loop.forgeSlot(12_345, bytes(4, 32), one, one).orElseThrow();
    byte[] cardanoBlock = forged.block();

    List<byte[]> segs = bodySegments(cardanoBlock); // [tx_bodies, wits, aux, invalid, leios, peras]
    byte[] leiosCert = segs.get(4);
    byte[] perasCert = segs.get(5);

    // leios_cert MUST be the dijkstra.cddl `leios_cert = []` empty-array placeholder (0x80), NOT
    // CBOR null (0xf6): a stock leios-node reads this field with decodeListLen (#125).
    assertEquals(
        0x80,
        leiosCert[0] & 0xFF,
        "leios_cert is the [] definite-array placeholder (0x80), not CBOR null (0xf6)");
    // Replay the exact operation the stock decoder performs on this field: decodeListLen. It must
    // succeed and read an empty list. Before the fix this threw on 0xf6 ("expected list len").
    long len =
        assertDoesNotThrow(
            () -> new CborReader(MemorySegment.ofArray(leiosCert)).readArrayHeader(),
            "a stock decodeListLen over the leios_cert segment must not fail");
    assertEquals(0, len, "the no-cert placeholder is an empty list");

    // peras_cert stays nil (0xf6), matching golden rb-81117 and every observed magic-164 RB.
    assertEquals(0xF6, perasCert[0] & 0xFF, "peras_cert is nil (0xf6)");

    // The forged header still binds its block_body_hash over these exact segment bytes.
    assertTrue(
        DijkstraBlock.decode(cardanoBlock).bodyHashValid(),
        "the body hash binds the [] leios_cert + nil peras_cert placeholders");
  }
}
