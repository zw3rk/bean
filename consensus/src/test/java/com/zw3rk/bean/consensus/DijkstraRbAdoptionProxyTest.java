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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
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
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B3.2 offline RB adoption-proxy gate (lode/plan/leios-block-adoption-milestone.md) — a bean-forged
 * empty Dijkstra arm-8 <b>ranking block</b> passes the exact Praos header trust chain a peer applies
 * to <em>adopt</em> it, and re-decodes cleanly. This is the offline stand-in for the (owner-gated)
 * Tier-1 gate where a leios prototype node adopts the block: there is no locally-runnable leios node,
 * so we assert the block is <em>adoptable</em> — {@link HeaderValidator#verify} accepts the forged
 * header (opcert + KES sig + VRF + leadership), the {@link DijkstraBlock} decoder rebinds the body
 * hash, and adversarial inputs are rejected.
 *
 * <p>Complements {@code ForgeLoopTest.forgesADijkstraRankingBlockAtTheDijkstraMajor} (decode +
 * body-hash) by adding the header-validation step — {@code HeaderValidator.verify} is exercised only
 * on Conway headers there; this pins that it also accepts a forged <em>Dijkstra</em> header (and
 * rejects one presented under the wrong epoch nonce, the #119 adoption failure mode). Purely
 * offline: real KES/VRF/blst, no network/node/snapshot.
 */
final class DijkstraRbAdoptionProxyTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** A fresh Dijkstra-major (12) forge loop over an empty ChainDB with deterministic pool keys. */
  private static ForgeLoop dijkstraLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(
        chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD,
        Era.DIJKSTRA.protocolMajorLow(), 0);
  }

  /** The era-union arm of a {@code cardanoBlock} ({@code [arm, era_block]}) — Dijkstra = 8. */
  private static int blockUnionArm(byte[] cardanoBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(cardanoBlock));
    r.readArrayHeader();
    return (int) r.readUInt();
  }

  @Test
  void forgedEmptyDijkstraRbPassesTheAdoptionHeaderCheckAndReDecodes(@TempDir Path dir)
      throws IOException {
    ForgeLoop loop = dijkstraLoop(dir);
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ leads every slot
    long slot = 12_345L;

    ForgeLoop.Forged forged = loop.forgeSlot(slot, nonce, one, one).orElseThrow();

    // THE ADOPTION PROXY: the full Praos trust chain a following peer runs to accept the header
    // (opcert → KES verify → VRF-vs-η leadership) must pass on a forged *Dijkstra* header.
    assertTrue(
        HeaderValidator.verify(forged.header(), nonce, one, one, SLOTS_PER_KES_PERIOD),
        "a peer's header validation accepts the forged Dijkstra RB header");

    // The re-served arm-8 cardanoBlock decodes as an empty Dijkstra RB whose body hash binds.
    byte[] cardanoBlock = loop.chainDb().tip().orElseThrow().body();
    assertEquals(Era.DIJKSTRA.blockArm(), blockUnionArm(cardanoBlock), "arm 8 (Dijkstra)");
    DijkstraBlock rb = DijkstraBlock.decode(cardanoBlock);
    assertEquals(slot, rb.header().slot(), "slot round-trips through decode");
    assertEquals(0, rb.transactionCount(), "an empty RB");
    assertFalse(rb.carriesLeiosCert(), "no leios cert (empty [] placeholder)");
    assertFalse(rb.carriesPerasCert(), "no peras cert (nil placeholder)");
    assertTrue(rb.bodyHashValid(), "the recomputed body hash binds to the forged header");
  }

  @Test
  void aDijkstraHeaderPresentedUnderTheWrongEpochNonceIsRejected(@TempDir Path dir)
      throws IOException {
    ForgeLoop loop = dijkstraLoop(dir);
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1);
    ForgeLoop.Forged forged = loop.forgeSlot(777, nonce, one, one).orElseThrow();

    // The block is valid under the η it was forged with...
    assertTrue(HeaderValidator.verify(forged.header(), nonce, one, one, SLOTS_PER_KES_PERIOD));
    // ...but a peer validating it against a DIFFERENT η rejects it: the VRF proof was computed over
    // the real η, so it fails the VRF input derived from the wrong η (exactly the #119 failure a
    // wrong-η producer hits — the network orphans the block).
    byte[] wrongNonce = bytes(0x99, 32);
    assertFalse(
        HeaderValidator.verify(forged.header(), wrongNonce, one, one, SLOTS_PER_KES_PERIOD),
        "a header forged over a different η must not validate");
  }

  @Test
  void aWrongEraArmIsRejectedByTheDijkstraDecoder() {
    // A Conway union arm (7) is not a Dijkstra block: the arm-8 decoder must reject it loudly.
    byte[] conwayArm =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(7) // Conway union arm
            .writeArrayHeader(1)
            .writeArrayHeader(0)
            .toByteArray();
    assertThrows(IllegalArgumentException.class, () -> DijkstraBlock.decode(conwayArm));
  }
}
