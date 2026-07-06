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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #169 (Lat-1) opportunistic announce — the consensus half: {@link ForgeLoop#setAnnounceBuffer}
 * publishes each forged block into the fast-path buffer <b>at forge-time</b>, and the bytes it
 * publishes are byte-for-byte the {@code ns8Header} + {@code cardanoBlock} the ChainDB stored (so a
 * peer served from the buffer receives exactly what the ChainDB serve path would send). A forge
 * that does not happen (non-leader) publishes nothing; a loop with no buffer forges unchanged.
 */
final class ForgeLoopAnnounceBufferTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static ForgeLoop freshLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 10, 0);
  }

  /**
   * A leader slot forged with a buffer installed populates the buffer at forge-time with the SAME
   * header + block bytes the ChainDB stored — so the fast-path serve is byte-identical to the
   * ChainDB serve.
   */
  @Test
  void forgePublishesTheChainDbBytesAtForgeTime(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    PendingHeaderBuffer buffer = new PendingHeaderBuffer();
    loop.setAnnounceBuffer(buffer);
    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ always leads

    ForgeLoop.Forged forged = loop.forgeSlot(100, bytes(4, 32), one, one).orElseThrow();

    // The forged block is block 0 (a genesis successor: parent = origin), so the buffer serves it
    // to
    // a cursor at the origin — synchronously, right after forgeSlot returned (no thread hop).
    ServedHeader served = buffer.headerAfter(Point.ORIGIN).orElseThrow();
    assertArrayEquals(
        forged.hash(), served.point().hash(), "the buffered point is the forged block");

    // Byte-identity with what the ChainDB serves: the buffer holds the ns8Header + cardanoBlock the
    // ChainDB stored (NOT the bare Forged.header()/block(), which are the un-wrapped forms).
    byte[] chainDbHeader = loop.chainDb().next(null).orElseThrow().header();
    byte[] chainDbBody = loop.chainDb().get(forged.hash()).orElseThrow().body();
    assertArrayEquals(
        chainDbHeader,
        served.header(),
        "the fast-path header is byte-identical to the ChainDB one");
    byte[] fastBlock = buffer.blockAt(Point.at(forged.slot(), forged.hash())).orElseThrow();
    assertArrayEquals(
        chainDbBody, fastBlock, "the fast-path block is byte-identical to the ChainDB one");
  }

  /** A non-leader slot publishes nothing — the buffer stays empty. */
  @Test
  void nonLeaderSlotPublishesNothing(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    PendingHeaderBuffer buffer = new PendingHeaderBuffer();
    loop.setAnnounceBuffer(buffer);
    // Zero relative stake never leads.
    assertFalse(
        loop.forgeSlot(100, bytes(4, 32), Ratio.ZERO, Ratio.of(1, 1)).isPresent(),
        "a zero-stake pool does not forge");
    assertTrue(buffer.pendingPoint().isEmpty(), "a slot that did not forge publishes nothing");
  }

  /** With no buffer installed the forge is unchanged (nothing to publish, no NPE). */
  @Test
  void noBufferInstalledForgesUnchanged(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    Ratio one = Ratio.of(1, 1);
    assertTrue(
        loop.forgeSlot(100, bytes(4, 32), one, one).isPresent(),
        "a forge with no announce buffer still forges the block");
  }
}
