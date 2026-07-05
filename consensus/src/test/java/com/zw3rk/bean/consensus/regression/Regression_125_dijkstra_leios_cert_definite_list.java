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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * Regression for #125 — a stock leios-node must be able to block-fetch (sync) a bean-forged no-cert
 * Dijkstra ranking block: the {@code leios_cert} body segment must decode as "no certificate", never
 * {@code ShutdownPeer} the connection with a {@code DeserialiseFailure}.
 *
 * <p><b>Format change (updated for #158).</b> This invariant is unchanged; the <em>correct byte</em>
 * that satisfies it changed when the net moved from the {@code leios-node.play.dev.cardano.org}
 * prototype to the live magic-164 <b>Musashi</b> testnet.
 *
 * <ul>
 *   <li><b>play.dev (original #125).</b> {@code dijkstra.cddl} was {@code leios_cert = []}; the stock
 *       node decoded the field with cborg's {@code decodeListLen}, so the no-cert form had to be an
 *       <b>empty CBOR array</b> ({@code 0x80}) and a bare {@code null} ({@code 0xf6}) threw {@code
 *       "expected list len"}. bean's fix at the time emitted {@code []}.
 *   <li><b>Musashi (current, #158).</b> {@code dijkstra.cddl@leios-prototype} is {@code
 *       leios_certificate : leios_certificate/ nil}; the stock node encodes/decodes it with {@code
 *       encodeNullStrictMaybe} / {@code decodeNullStrictMaybe decodeLeiosCert}. So the no-cert form
 *       is now CBOR {@code null} ({@code 0xf6}) — the form every real SPO emits — and a non-{@code
 *       nil} value (including the empty array {@code []}) is routed to {@code decodeLeiosCert}, which
 *       rejects it (a real cert is a populated array). bean now emits {@code nil}.
 * </ul>
 *
 * <p>This pins that a bean-forged no-cert arm-8 ranking block emits {@code leios_cert} as the
 * canonical {@code nil} ({@code 0xf6}) and {@code peras_cert} as {@code nil} — the form a stock
 * Musashi node's {@code decodeNullStrictMaybe} reads as "no certificate" — so a stock node can
 * block-fetch bean's RBs. (The {@code strictMaybe}-lenient decoder still accepts a legacy {@code []}
 * too, so following an old peer stays robust; see #158 for the canonical-form / KleioScan angle.)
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
  void forgedNoCertLeiosSegmentIsCanonicalNil(@TempDir Path dir) throws IOException {
    // Forge an empty (no-cert) arm-8 Dijkstra ranking block — the common case a relay serves.
    ForgeLoop loop = freshLoop(dir, Era.DIJKSTRA.protocolMajorLow());
    Ratio one = Ratio.of(1, 1); // f = sigma = 1 ⇒ leads every slot
    ForgeLoop.Forged forged = loop.forgeSlot(12_345, bytes(4, 32), one, one).orElseThrow();
    byte[] cardanoBlock = forged.block();

    List<byte[]> segs = bodySegments(cardanoBlock); // [tx_bodies, wits, aux, invalid, leios, peras]
    byte[] leiosCert = segs.get(4);
    byte[] perasCert = segs.get(5);

    // leios_cert MUST be the canonical Musashi `leios_certificate/ nil` no-cert form: CBOR null
    // (0xf6), which a stock node's `decodeNullStrictMaybe` reads as SNothing (no cert). NOT the old
    // play.dev empty-array [] (0x80), which is routed to `decodeLeiosCert` and rejected (#158).
    assertEquals(1, leiosCert.length, "leios_cert is a single byte");
    assertEquals(
        0xF6,
        leiosCert[0] & 0xFF,
        "leios_cert is canonical nil (0xf6), not the play.dev empty-array [] (0x80)");
    // peras_cert stays nil (0xf6), matching every observed magic-164 RB.
    assertEquals(0xF6, perasCert[0] & 0xFF, "peras_cert is nil (0xf6)");

    // A stock node decodes the field with decodeNullStrictMaybe: nil ⇒ "no certificate". bean's
    // lenient decoder agrees, and the forged header still binds its block_body_hash over these
    // exact segment bytes — so a stock node can block-fetch the RB without a ShutdownPeer.
    DijkstraBlock rb = DijkstraBlock.decode(cardanoBlock);
    assertFalse(rb.carriesLeiosCert(), "a nil leios_cert segment carries no certificate");
    assertTrue(
        rb.bodyHashValid(), "the body hash binds the nil leios_cert + nil peras_cert segments");
  }
}
