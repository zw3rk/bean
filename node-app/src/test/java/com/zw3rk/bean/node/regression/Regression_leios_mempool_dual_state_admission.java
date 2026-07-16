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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * M9.2 P3 (§7) — <b>Leios mempool dual-state admission.</b> On a Leios net the mempool is promoted
 * to full Conway phase-1 validation over the <em>dual state</em> (Ranking-Block tip + the certified
 * Endorser Block's tx view), not the bare RB tip. In production that view is {@code
 * SnapshotUtxoLsm.liveView()} resolving each input through the certified-EB fork the multi-fork
 * follower publishes via {@code adoptHandle} — the same authoritative state P2's {@code
 * EbFoldingBlockSink} / {@code LeiosEbValidatingGate} produce. This regression pins the admission
 * contract against that view directly, reusing the P2 {@link LedgerHandleTxApplier} + ledger-handle
 * machinery so the test exercises the real seam, not a hand-rolled map:
 *
 * <ol>
 *   <li>seed a settled store with an RB-tip input, fork a base {@link LedgerHandle} (the RB tip),
 *       then fold ONE Endorser-Block transaction through {@link LedgerHandleTxApplier} — exactly as
 *       the live EB fold does — yielding the <b>dual-state</b> handle (the RB input tombstoned, the
 *       EB-produced output live);
 *   <li>expose each handle as a lookup-only {@code TxIn → TxOut} map (the {@code liveView} shape)
 *       and arm a {@link Mempool} in full-validation mode over it.
 * </ol>
 *
 * <p>The pinned behaviour is the admission <b>flip</b> between the two states — the SAME two
 * transactions get opposite verdicts, so admission provably tracks the dual state, not the tip:
 *
 * <ul>
 *   <li>(+) a tx spending the <b>EB-produced output</b> is ADMITTED against the dual state (the
 *       output exists there) but REJECTED against the RB tip (it does not exist yet) — so a mempool
 *       validating only the RB tip would wrongly reject a valid post-EB spend;
 *   <li>(-) a tx <b>double-spending the input the EB already consumed</b> is REJECTED against the
 *       dual state (tombstoned) but ADMITTED against the RB tip (still live there) — so a mempool
 *       validating only the RB tip would wrongly admit (and diffuse) a double-spend of EB-settled
 *       state.
 * </ul>
 *
 * <p>Off-Leios this identical view is simply the plain RB tip (no EB fold), so relaxed/off-Leios
 * behaviour is untouched — the change is entirely the Leios-only choice of base view (+ the 24 MiB
 * sizing, {@code FullNodeMain.LEIOS_MEMPOOL_BYTES}).
 */
final class Regression_leios_mempool_dual_state_admission {

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long SLOT = 100;
  private static final long MEMPOOL_BYTES = 1 << 20;

  @Test
  void mempoolAdmissionTracksTheDualStateNotTheRbTip(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    byte[] addr = enterprise(keyHash); // outputs re-spendable by the same witness key
    byte[] rbInTxId = filled(32, 0xAB);
    Transaction.Input rbIn = new Transaction.Input(rbInTxId, 0);

    // The certified EB's single tx: spends the RB-tip input (2_000_000) → an EB output (1_000_000)
    // + fee 1_000_000. Folding it through the P2 applier is exactly what the live certified-EB fold
    // performs, so the resulting handle IS the dual state (RB + EB-tx).
    byte[] ebBody = conwayShapedBody(rbInTxId, 0, addr, 1_000_000, 1_000_000);
    byte[] ebBodyId = Blake2b.hash256(ebBody);
    byte[] ebTx = standaloneDijkstraTx(ebBody, vkeyWitnessSet(vkey, ebBodyId));
    Transaction.Input ebOut = new Transaction.Input(ebBodyId, 0); // the EB-produced output

    // A mempool tx spending the EB-PRODUCED output — valid iff the base sees the EB fold.
    byte[] spendEbBody = conwayShapedBody(ebBodyId, 0, addr, 400_000, 600_000);
    byte[] spendEbTx =
        standaloneConwayTx(spendEbBody, vkeyWitnessSet(vkey, Blake2b.hash256(spendEbBody)));

    // A mempool tx double-spending the input the EB ALREADY consumed — valid only against the RB
    // tip (where that input is still live); a double-spend against the dual state.
    byte[] doubleSpendBody = conwayShapedBody(rbInTxId, 0, addr, 1_000_000, 1_000_000);
    byte[] doubleSpendTx =
        standaloneConwayTx(doubleSpendBody, vkeyWitnessSet(vkey, Blake2b.hash256(doubleSpendBody)));

    try (LsmUtxoStore s = settledWith(dir, rbInTxId, addr, 2_000_000)) {
      LedgerHandle rbTip = LedgerHandle.base(s); // the Ranking-Block tip view
      // Fold the certified EB's tx → the dual-state handle (RB input tombstoned, EB output live).
      LedgerHandle dual = new LedgerHandleTxApplier(SLOT).apply(rbTip, ebTx);

      // Sanity: the EB output exists only in the dual state; the RB input only in the RB tip.
      assertTrue(rbTip.get(rbInTxId, 0).isPresent(), "RB input live in the RB tip");
      assertTrue(rbTip.get(ebBodyId, 0).isEmpty(), "EB output absent from the RB tip");
      assertTrue(dual.get(ebBodyId, 0).isPresent(), "EB output live in the dual state");
      assertTrue(dual.get(rbInTxId, 0).isEmpty(), "RB input consumed by the EB in the dual state");

      // (A) Full-validation mempool over the DUAL state (RB + EB-tx) — the Leios admission path.
      Mempool dualMempool = new Mempool(viewOf(dual), null, -1, MEMPOOL_BYTES);
      assertInstanceOf(
          Mempool.Accepted.class,
          dualMempool.admit(spendEbTx),
          "a tx spending the EB-produced output IS admitted against the dual state");
      assertInstanceOf(
          Mempool.Rejected.class,
          dualMempool.admit(doubleSpendTx),
          "a tx double-spending the EB-consumed input is REJECTED against the dual state");
      assertEquals(1, dualMempool.size(), "only the valid post-EB spend is held");

      // (B) The FLIP: the same two txs against the bare RB tip get the opposite verdicts — proving
      // the Leios admission decision is the dual state, not the tip.
      Mempool tipMempool = new Mempool(viewOf(rbTip), null, -1, MEMPOOL_BYTES);
      assertInstanceOf(
          Mempool.Rejected.class,
          tipMempool.admit(spendEbTx),
          "the EB-output spend is REJECTED against the bare RB tip (the output does not exist"
              + " yet)");
      assertInstanceOf(
          Mempool.Accepted.class,
          tipMempool.admit(doubleSpendTx),
          "the EB-consumed input is still live in the bare RB tip, so a tip-only mempool would"
              + " wrongly admit the double-spend");
      assertEquals(1, tipMempool.size(), "only the (tip-live) input spend is held there");
    }
  }

  // ---- lookup-only TxIn -> UtxoEntry view over a LedgerHandle (the liveView shape) --------------

  /**
   * Adapt a {@link LedgerHandle} into the lookup-only {@code TxIn → UtxoEntry} map the mempool's
   * full-validation base is — resolving each input through {@link LedgerHandle#get} and decoding
   * the raw Conway TxOut on demand ({@link ConwayTx#decodeTxOutEntry}), exactly as {@code
   * SnapshotUtxoLsm.liveView()} does over the selected fork. {@code get}/{@code containsKey} only;
   * the mempool's {@code OverlayUtxoMap} never enumerates it.
   */
  private static Map<Transaction.Input, UtxoEntry> viewOf(LedgerHandle handle) {
    return new AbstractMap<>() {
      @Override
      public UtxoEntry get(Object key) {
        return key instanceof Transaction.Input in
            ? handle.get(in.txId(), in.index()).map(ConwayTx::decodeTxOutEntry).orElse(null)
            : null;
      }

      @Override
      public boolean containsKey(Object key) {
        return get(key) != null;
      }

      @Override
      public int size() {
        return 1; // lookup-only; validation uses get/containsKey, never size/enumeration
      }

      @Override
      public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
        throw new UnsupportedOperationException("lookup-only ledger-handle view");
      }
    };
  }

  // ---- wire builders (mirrored from LedgerHandleTxApplierTest / MempoolTest) --------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A Conway-shaped tx_body {0: set[input], 1: [output], 2: fee} — keys 0-22 unchanged in Dijkstra.
   */
  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0) // inputs
        .writeTag(258) // set
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2) // fee
        .writeUInt(fee)
        .toByteArray();
  }

  /**
   * The raw CBOR of one post-alonzo output {0: addr, 1: coin} — what a settled UTxO entry holds.
   */
  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A vkey witness set {0: [[vkey, sig]]} signing {@code bodyId} with {@link #SEED}. */
  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /** Wrap into the 3-element Dijkstra transaction [body, witness_set, aux/null]. */
  private static byte[] standaloneDijkstraTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  /** Wrap into the 4-element Conway transaction [body, witness_set, is_valid, aux/null]. */
  private static byte[] standaloneConwayTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** A settled store seeded with one key-locked UTxO at {@code (inputTxId, 0)} of {@code coin}. */
  private static LsmUtxoStore settledWith(Path dir, byte[] inputTxId, byte[] address, long coin)
      throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(inputTxId, 0, txOut(address, coin), 5);
    s.flush(5);
    return s;
  }

  /** A 29-byte enterprise testnet address: header 0x60 (key-hash payment, no stake) ‖ hash. */
  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
