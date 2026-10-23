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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W42-10. In-process bean↔bean adoption while {@link LeiosPrototype#W42} is armed, without {@code
 * -Dcardano.bean.leios.w42.allowIncomplete}. A W42-armed forge writes a 12-field Praos header and
 * one non-segregated {@code block_body}. Bean B adopts through the follower predicates for that
 * shape: {@link HeaderValidator#verify}, {@link BlockView#decode}, and {@link
 * BlockView#bodyHashMatches}. The six-segment {@code DijkstraBlock} decoder does not accept this
 * body, so it is not the adoption predicate here.
 */
final class W42BeanToBeanAdoptionTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;

  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  @Test
  void w42ArmedBeanAdoptsAnotherBeansRankingBlockWithoutTheIncompleteOptIn(@TempDir Path dir)
      throws IOException {
    assertNull(System.getProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42));
    assertFalse(LeiosPrototype.incompleteW42Allowed());
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertEquals(LeiosPrototype.W42, LeiosPrototype.active());
    // A W42 boot installs the 12-field header rules. Forge and adopt under those rules.
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);

    ForgeLoop a = beanA(dir.resolve("A"));
    ChainDb b = new ChainDb(new ImmutableDb(dir.resolve("B").resolve("immutable")), 2160);
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1);

    ForgeLoop.Forged forged = a.forgeSlot(100, nonce, one, one).orElseThrow();
    assertTrue(
        HeaderValidator.verify(forged.header(), nonce, one, one, SLOTS_PER_KES_PERIOD),
        "Praos header validation of the 12-field forge");
    BlockView view = BlockView.decode(forged.block());
    assertTrue(view.isNonSegregatedDijkstra(), "W42 forge is one non-segregated body");
    assertTrue(
        view.bodyHashMatches(view.header().bodyHash()), "body binds to the committed header hash");
    NonSegregatedBlockBody body = NonSegregatedBlockBody.decode(view.bodySegments().get(0));
    assertArrayEquals(
        view.header().bodyHash(), body.bodyHash(), "Blake2b-256 of the raw non-segregated body");
    assertArrayEquals(new byte[0], prevHashOf(forged.header()), "genesis predecessor");
    assertTrue(adopt(b, forged, nonce, one), "bean B adopts A's forged block at slot 100");
    assertArrayEquals(forged.hash(), b.tip().orElseThrow().hash());
    assertEquals(100, b.tip().orElseThrow().slotNo());
    assertArrayEquals(a.chainDb().tip().orElseThrow().hash(), b.tip().orElseThrow().hash());
    assertEquals(LeiosPrototype.W42, LeiosPrototype.active(), "adoption does not disarm W42");
    assertNull(System.getProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42));
  }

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

  private static boolean adopt(ChainDb beanB, ForgeLoop.Forged forged, byte[] nonce, Ratio one) {
    if (!HeaderValidator.verify(forged.header(), nonce, one, one, SLOTS_PER_KES_PERIOD)) {
      return false;
    }
    BlockView view;
    try {
      view = BlockView.decode(forged.block());
    } catch (RuntimeException e) {
      return false;
    }
    if (!view.isNonSegregatedDijkstra() || !view.bodyHashMatches(view.header().bodyHash())) {
      return false;
    }
    byte[] bTip = beanB.tip().map(blk -> blk.hash()).orElse(new byte[0]);
    if (!Arrays.equals(prevHashOf(forged.header()), bTip)) {
      return false;
    }
    beanB.addBlock(
        new ChainDb.Block(
            forged.blockNo(), forged.slot(), forged.hash(), bTip, forged.header(), forged.block()));
    return true;
  }

  private static byte[] prevHashOf(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader();
    byte[] hb = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    CborReader h = new CborReader(MemorySegment.ofArray(hb));
    h.readArrayHeader();
    h.readUInt();
    h.readUInt();
    if (h.peekMajorType() == 7) {
      return new byte[0];
    }
    return h.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }
}
