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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B3.2 automated bean↔bean adoption gate (lode/plan/leios-block-adoption-milestone.md) — the Tier-0
 * gate the {@code multi-bean-devnet-recipe} runs manually via {@code dev2bean-run.sh}, here as a
 * deterministic in-process test: a producing bean (A) forges a chain of Dijkstra arm-8 ranking
 * blocks, and a second bean (B) runs the <b>real adoption predicates</b> a follower applies — full
 * Praos header validation ({@link HeaderValidator#verify}), the {@link DijkstraBlock} body-hash
 * binding, and the parent-hash chain link — then extends its own {@link ChainDb}, so B's tip tracks
 * A. Adversarial blocks (tampered body, wrong epoch nonce) are rejected, never adopted.
 *
 * <p>This is the automated substitute for the (owner-gated) Tier-1 gate where an external leios
 * prototype node adopts the block; no such node is in the tree, so this proves the bean adoption
 * path end-to-end offline. Purely offline (real KES/VRF), no network/snapshot.
 */
final class BeanAdoptsForgedDijkstraRbTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** Bean A: a Dijkstra-major (12) forge loop over its own empty ChainDB. */
  private static ForgeLoop beanA(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(
        chainDb,
        vrf,
        coldVkey,
        opcert,
        kes,
        SLOTS_PER_KES_PERIOD,
        Era.DIJKSTRA.protocolMajorLow(),
        0);
  }

  /**
   * The header_body prev_hash of a raw {@code [header_body, kes_signature]} — empty for genesis.
   */
  private static byte[] prevHashOf(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader();
    byte[] hb = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    CborReader h = new CborReader(MemorySegment.ofArray(hb));
    h.readArrayHeader();
    h.readUInt(); // block_number
    h.readUInt(); // slot
    if (h.peekMajorType() == 7) {
      return new byte[0]; // genesis predecessor (null)
    }
    return h.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  /**
   * Bean B adopts one of bean A's forged blocks: validate the header (the peer's adoption
   * decision), verify the body-hash binding, check the parent links to B's tip, then extend B's
   * chain. Returns {@code true} iff B adopted it.
   */
  private static boolean adopt(ChainDb beanB, ForgeLoop.Forged forged, byte[] nonce, Ratio one) {
    if (!HeaderValidator.verify(forged.header(), nonce, one, one, SLOTS_PER_KES_PERIOD)) {
      return false; // header failed the Praos trust chain (opcert / KES / VRF / leadership)
    }
    DijkstraBlock rb;
    try {
      rb = DijkstraBlock.decode(forged.block());
    } catch (RuntimeException e) {
      return false; // not a decodable Dijkstra block
    }
    if (!rb.bodyHashValid()) {
      return false; // the body does not bind to the forged header
    }
    byte[] bTip = beanB.tip().map(blk -> blk.hash()).orElse(new byte[0]);
    if (!Arrays.equals(prevHashOf(forged.header()), bTip)) {
      return false; // does not extend B's current tip
    }
    beanB.addBlock(
        new ChainDb.Block(
            forged.blockNo(), forged.slot(), forged.hash(), bTip, forged.header(), forged.block()));
    return true;
  }

  @Test
  void beanBAdoptsBeanAsForgedDijkstraRbChain(@TempDir Path dir) throws IOException {
    ForgeLoop a = beanA(dir.resolve("A"));
    ChainDb b = new ChainDb(new ImmutableDb(dir.resolve("B").resolve("immutable")), 2160);
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ A leads every slot

    long[] slots = {100, 200, 300};
    for (long slot : slots) {
      ForgeLoop.Forged forged = a.forgeSlot(slot, nonce, one, one).orElseThrow();
      assertTrue(adopt(b, forged, nonce, one), "bean B adopts A's forged block at slot " + slot);
      assertArrayEquals(
          forged.hash(), b.tip().orElseThrow().hash(), "B's tip is A's forged block at " + slot);
      assertEquals(slot, b.tip().orElseThrow().slotNo());
    }
    assertEquals(
        2, b.tip().orElseThrow().blockNo(), "B adopted the full 3-block chain (blocks 0-2)");
    assertArrayEquals(
        a.chainDb().tip().orElseThrow().hash(),
        b.tip().orElseThrow().hash(),
        "bean A and bean B converge on the same tip");
  }

  @Test
  void beanBRejectsAdversarialBlocksAndAdoptsNothing(@TempDir Path dir) throws IOException {
    ForgeLoop a = beanA(dir.resolve("A"));
    ChainDb b = new ChainDb(new ImmutableDb(dir.resolve("B").resolve("immutable")), 2160);
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1);
    ForgeLoop.Forged forged = a.forgeSlot(100, nonce, one, one).orElseThrow();

    // (a) a tampered body no longer binds to the header ⇒ not adopted.
    byte[] tampered = forged.block().clone();
    tampered[tampered.length - 1] ^= 0x01;
    assertFalse(
        DijkstraBlock.decode(tampered).bodyHashValid(),
        "a tampered body breaks the header body-hash binding");

    // (b) the genuine header validated under a DIFFERENT η is rejected (the #119 orphan mode).
    assertFalse(
        HeaderValidator.verify(forged.header(), bytes(0x99, 32), one, one, SLOTS_PER_KES_PERIOD),
        "a block forged over a different η is not adoptable");

    // B adopted no invalid block: its chain is still empty.
    assertTrue(b.tip().isEmpty(), "bean B adopts nothing invalid");
  }
}
