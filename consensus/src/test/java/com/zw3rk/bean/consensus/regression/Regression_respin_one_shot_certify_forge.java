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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.LeiosHeaderMode;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (Musashi respin) — the <b>one-shot certify</b> mechanics on the v2 forge path ({@code
 * lode/research/leios/respin-wire-2026-07.md} §"The certify rule", upstream {@code
 * Shelley/Ledger/Forge.hs decideCertify}): the {@link ForgeLoop.LeiosCertifySource} is consulted
 * with the PARENT block being extended (its hash + slot); when it returns a cert, the forged block
 * must carry <b>an EMPTY tx list</b> (its txs come from the certified EB's closure at apply time),
 * the cert as body element 3, and header field 10 {@code leios_certified = true}; the mempool is
 * not even snapshotted. When it returns empty, the block is a plain RB — mempool txs, nil cert
 * slot, flag false. The source is never consulted at genesis (no parent) nor on the v1 (10-field)
 * legacy path.
 */
final class Regression_respin_one_shot_certify_forge {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final int DIJKSTRA_MAJOR = 12;
  private static final byte[] NONCE = bytes(4, 32);

  @Test
  void certifyingForgeEmbedsTheCertWithAnEmptyTxListAndTheHeaderFlag(@TempDir Path dir)
      throws IOException {
    ForgeLoop loop = dijkstraLoop(dir, LeiosHeaderMode.V2);
    // Block 1 — the (simulated) announcing RB: forged at slot 100, becomes the tip/parent.
    ForgeLoop.Forged parent =
        loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();

    // The certify decision: scripted to certify EXACTLY when extending the parent with gap > 10.
    byte[] certBytes =
        new LeiosCert(LeiosCert.bitfield(3, List.of(0, 1, 2)), bytes(9, 48)).encode();
    AtomicReference<byte[]> consultedParent = new AtomicReference<>();
    AtomicReference<Long> consultedParentSlot = new AtomicReference<>();
    loop.setLeiosCertifySource(
        (slot, parentHash, parentSlot) -> {
          consultedParent.set(parentHash.clone());
          consultedParentSlot.set(parentSlot);
          return slot - parentSlot > 10 ? Optional.of(certBytes) : Optional.empty();
        });

    // Forge at slot 111 (gap 11 > 10) WITH a non-empty mempool: the cert rule must win — the
    // supplier must never even be consulted, and the wire body carries ZERO transactions.
    AtomicReference<Boolean> mempoolSnapshotted = new AtomicReference<>(false);
    RawTx tx = new RawTx(cborBytes(0x10, 20), cborBytes(0x30, 12), null, true);
    ForgeLoop.Forged certRb =
        loop.forgeSlot(
                111,
                NONCE,
                Ratio.of(1, 1),
                Ratio.of(1, 1),
                () -> {
                  mempoolSnapshotted.set(true);
                  return List.of(tx);
                })
            .orElseThrow();

    assertArrayEquals(parent.hash(), consultedParent.get(), "consulted with the parent's hash");
    assertEquals(100L, consultedParentSlot.get(), "consulted with the parent's slot");
    assertFalse(mempoolSnapshotted.get(), "a certifying forge never snapshots the mempool");
    assertEquals(0, certRb.txCount(), "a certifying RB carries no txs");

    BlockView view = BlockView.decode(certRb.block());
    assertTrue(view.isNonSegregatedDijkstra());
    NonSegregatedBlockBody body = NonSegregatedBlockBody.decode(view.bodySegments().get(0));
    assertEquals(0, body.transactions().size(), "EMPTY tx list on the wire");
    assertArrayEquals(
        certBytes, body.leiosCertificate().orElseThrow(), "the cert rides body element 3");
    assertTrue(body.perasCertificate().isEmpty(), "peras stays nil");
    PraosHeader header = PraosHeader.decode(certRb.header());
    assertTrue(header.leiosCertified(), "header field 10 leios_certified = true");
    assertTrue(header.leiosAnnouncement().isEmpty(), "never announce+certify in one block");
    assertArrayEquals(
        Blake2b.hash256(view.bodySegments().get(0)),
        header.blockBodyHash(),
        "the flat body hash binds the embedded cert");
  }

  @Test
  void nonCertifyingForgeStaysAPlainRbWithMempoolTxs(@TempDir Path dir) throws IOException {
    ForgeLoop loop = dijkstraLoop(dir, LeiosHeaderMode.V2);
    loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow(); // the parent
    loop.setLeiosCertifySource((slot, parentHash, parentSlot) -> Optional.empty());

    RawTx tx = new RawTx(cborBytes(0x10, 20), cborBytes(0x30, 12), null, true);
    ForgeLoop.Forged rb =
        loop.forgeSlot(111, NONCE, Ratio.of(1, 1), Ratio.of(1, 1), List.of(tx)).orElseThrow();

    assertEquals(1, rb.txCount(), "a plain RB carries the mempool txs");
    NonSegregatedBlockBody body =
        NonSegregatedBlockBody.decode(BlockView.decode(rb.block()).bodySegments().get(0));
    assertEquals(1, body.transactions().size());
    assertTrue(body.leiosCertificate().isEmpty(), "no cert ⇒ the cert slot is nil");
    assertFalse(
        PraosHeader.decode(rb.header()).leiosCertified(), "leios_certified stays false");
  }

  @Test
  void certifySourceIsNeverConsultedAtGenesisNorOnTheLegacyV1Path(@TempDir Path dir)
      throws IOException {
    AtomicReference<Boolean> consulted = new AtomicReference<>(false);
    ForgeLoop.LeiosCertifySource probe =
        (slot, parentHash, parentSlot) -> {
          consulted.set(true);
          return Optional.empty();
        };

    // Genesis (no parent): a v2 forge cannot certify — the source must not be consulted.
    ForgeLoop v2 = dijkstraLoop(dir.resolve("v2"), LeiosHeaderMode.V2);
    v2.setLeiosCertifySource(probe);
    v2.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    assertFalse(consulted.get(), "no parent at genesis — never consulted");

    // The legacy v1 (10-field / segwit) path keeps the deployed behaviour — never consulted.
    ForgeLoop v1 = dijkstraLoop(dir.resolve("v1"), LeiosHeaderMode.V1);
    v1.setLeiosCertifySource(probe);
    v1.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    v1.forgeSlot(120, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    assertFalse(consulted.get(), "the v1 legacy path never consults the respin certify source");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static ForgeLoop dijkstraLoop(Path dir, LeiosHeaderMode mode) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    com.zw3rk.bean.storage.ChainDb chainDb =
        new com.zw3rk.bean.storage.ChainDb(
            new com.zw3rk.bean.storage.ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, DIJKSTRA_MAJOR, 0);
    loop.setLeiosHeaderMode(mode);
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
