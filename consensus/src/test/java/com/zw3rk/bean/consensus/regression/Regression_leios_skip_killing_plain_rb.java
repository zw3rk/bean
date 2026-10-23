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

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.LeiosHeaderMode;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A plain RB that extends an announcing parent ends that EB: certification is one-shot, on the
 * direct child only. When the certify source declines that plain RB, the forge publishes nothing,
 * does not snapshot the mempool, and does not reserve an announcement. A ready certificate is
 * embedded anyway. An empty cert with the default source (decline false) still forges the plain
 * RB, which is the behaviour every existing source keeps.
 */
final class Regression_leios_skip_killing_plain_rb {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final int DIJKSTRA_MAJOR = 12;
  private static final byte[] NONCE = bytes(4, 32);

  @Test
  void declinedPlainRbPublishesNothing(@TempDir Path dir) throws IOException {
    ForgeLoop loop = dijkstraLoop(dir);
    ForgeLoop.Forged parent =
        loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    Scripted source = new Scripted();
    source.decline = true;
    loop.setLeiosCertifySource(source);
    AtomicBoolean snapshotted = new AtomicBoolean(false);
    AtomicBoolean announced = new AtomicBoolean(false);
    loop.setLeiosAnnounceSource(
        slot -> {
          announced.set(true);
          return Optional.empty();
        });

    assertTrue(
        loop.forgeSlot(
                111,
                NONCE,
                Ratio.of(1, 1),
                Ratio.of(1, 1),
                () -> {
                  snapshotted.set(true);
                  return List.of(tx());
                })
            .isEmpty(),
        "the slot is declined");
    assertEquals(1, source.declines, "the veto is consulted once");
    assertFalse(snapshotted.get(), "a declined slot does not snapshot the mempool");
    assertFalse(announced.get(), "a declined slot does not reserve an announcement");
    assertEquals(ForgeLoop.OutcomeReason.FORGE_VETO, loop.lastDecision().reason());
    assertEquals(111L, loop.lastDecision().slot());

    source.decline = false;
    ForgeLoop.Forged next =
        loop.forgeSlot(112, NONCE, Ratio.of(1, 1), Ratio.of(1, 1), List.of(tx())).orElseThrow();
    assertEquals(parent.blockNo() + 1, next.blockNo(), "the declined slot left no block");
    assertEquals(1, next.txCount());
  }

  @Test
  void readyCertificateIsEmbeddedEvenIfTheVetoWouldDecline(@TempDir Path dir) throws IOException {
    ForgeLoop loop = dijkstraLoop(dir);
    loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    byte[] certBytes =
        new LeiosCert(LeiosCert.bitfield(3, List.of(0, 1, 2)), bytes(9, 48)).encode();
    Scripted source = new Scripted();
    source.decline = true;
    source.cert = Optional.of(certBytes);
    loop.setLeiosCertifySource(source);
    AtomicBoolean snapshotted = new AtomicBoolean(false);

    ForgeLoop.Forged certRb =
        loop.forgeSlot(
                111,
                NONCE,
                Ratio.of(1, 1),
                Ratio.of(1, 1),
                () -> {
                  snapshotted.set(true);
                  return List.of(tx());
                })
            .orElseThrow();

    assertEquals(0, source.declines, "a ready cert is not offered the plain-RB veto");
    assertFalse(snapshotted.get());
    assertEquals(0, certRb.txCount());
    NonSegregatedBlockBody body =
        NonSegregatedBlockBody.decode(BlockView.decode(certRb.block()).bodySegments().get(0));
    assertEquals(certBytes.length, body.leiosCertificate().orElseThrow().length);
    assertTrue(PraosHeader.decode(certRb.header()).leiosCertified());
  }

  @Test
  void defaultSourceStillForgesThePlainRb(@TempDir Path dir) throws IOException {
    ForgeLoop loop = dijkstraLoop(dir);
    loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    loop.setLeiosCertifySource((slot, parentHash, parentSlot) -> Optional.empty());
    ForgeLoop.Forged rb =
        loop.forgeSlot(111, NONCE, Ratio.of(1, 1), Ratio.of(1, 1), List.of(tx())).orElseThrow();
    assertEquals(1, rb.txCount(), "decline defaults to false, so the plain RB is published");
    assertFalse(PraosHeader.decode(rb.header()).leiosCertified());
  }

  private static final class Scripted implements ForgeLoop.LeiosCertifySource {
    boolean decline;
    Optional<byte[]> cert = Optional.empty();
    int declines;

    @Override
    public Optional<byte[]> certFor(long slot, byte[] parentHash, long parentSlot) {
      return cert;
    }

    @Override
    public boolean declinePlainRb(long slot, byte[] parentHash, long parentSlot) {
      declines++;
      return decline;
    }
  }

  private static RawTx tx() {
    return new RawTx(cborBytes(0x10, 20), cborBytes(0x30, 12), null, true);
  }

  private static ForgeLoop dijkstraLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    com.zw3rk.bean.storage.ChainDb chainDb =
        new com.zw3rk.bean.storage.ChainDb(
            new com.zw3rk.bean.storage.ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, DIJKSTRA_MAJOR, 0);
    loop.setLeiosHeaderMode(LeiosHeaderMode.V2);
    return loop;
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] cborBytes(int b, int n) {
    return new com.zw3rk.bean.cbor.CborWriter().writeBytes(bytes(b, n)).toByteArray();
  }
}
