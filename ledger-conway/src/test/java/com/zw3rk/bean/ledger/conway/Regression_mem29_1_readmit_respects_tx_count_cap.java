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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * MEM29-1 — rollback re-admission must honor the transaction-count cap.
 *
 * <p>{@code reAdmitDrainedAbove} re-admits transactions drained as "confirmed" when their
 * confirming block is rolled back, subject only to the byte budget ({@code bytes + tx.size() >
 * maxBytes}). With {@code maxTxCount} configured, a rollback could re-admit past the cap the
 * admission path enforces. The fix applies the same {@code maxTxCount > 0 && accepted.size() >=
 * maxTxCount} gate as {@code admitWithEviction}'s count shed-cap, leaving the overflow buffered for
 * a later attempt.
 */
final class Regression_mem29_1_readmit_respects_tx_count_cap {

  private static final byte[] SEED = filled(32, 0x11);
  private static final long INPUT_COIN = 1_000_000L;
  private static final long FEE = 100_000L;
  private static final long CONFIRMING_SLOT = 1_000L;
  private static final long ROLLED_BACK_TO = 500L;

  @Test
  @DisplayName("re-admission past the tx-count cap leaves the overflow buffered")
  void readmitNeverExceedsMaxTxCount() {
    byte[] first = spendTx(0x01);
    byte[] second = spendTx(0x02);
    Mempool mempool = roomyMempool();
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(first));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(second));
    List<byte[]> ids = mempool.snapshot().stream().map(t -> t.transaction().txId()).toList();
    assertEquals(2, ids.size());
    mempool.remove(ids, CONFIRMING_SLOT);
    assertEquals(0, mempool.size(), "precondition: both txs drained as confirmed");

    mempool.setMaxTxCount(1);
    int readmitted = mempool.reAdmitDrainedAbove(ROLLED_BACK_TO);

    assertEquals(1, readmitted, "only one drained tx fits under the cap");
    assertEquals(1, mempool.size(), "rollback re-admission must never exceed maxTxCount");
  }

  @Test
  @DisplayName("re-admission without a cap still restores every drained tx")
  void readmitWithoutCapRestoresBoth() {
    byte[] first = spendTx(0x01);
    byte[] second = spendTx(0x02);
    Mempool mempool = roomyMempool();
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(first));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(second));
    List<byte[]> ids = mempool.snapshot().stream().map(t -> t.transaction().txId()).toList();
    mempool.remove(ids, CONFIRMING_SLOT);

    int readmitted = mempool.reAdmitDrainedAbove(ROLLED_BACK_TO);

    assertEquals(2, readmitted, "no cap configured: both drained txs come back");
    assertEquals(2, mempool.size());
  }

  // ---- fixtures --------------------------------------------------------------

  private static Mempool roomyMempool() {
    return new Mempool(
        baseWith(input(0x01), input(0x02)), new ProtocolParams(0, 0, 0, 0, 16_384), 0, 1 << 20);
  }

  /** A plain signed spend of {@code inputByte} to one key-owned output. */
  private static byte[] spendTx(int inputByte) {
    byte[] body = spendBody(txId(inputByte));
    byte[] bodyId = Blake2b.hash256(body);
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(Ed25519.derivePublicKey(SEED))
            .writeBytes(Ed25519.sign(SEED, bodyId))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(witnesses)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] spendBody(byte[] inTxId) {
    CborWriter body = new CborWriter();
    body.writeMapHeader(3);
    body.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2).writeBytes(inTxId).writeUInt(0);
    byte[] outAddr = new byte[29];
    outAddr[0] = 0x60;
    System.arraycopy(signerHash(), 0, outAddr, 1, 28);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(outAddr)
        .writeUInt(1)
        .writeUInt(INPUT_COIN - FEE);
    body.writeUInt(2).writeUInt(FEE);
    return body.toByteArray();
  }

  private static byte[] signerHash() {
    return Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  }

  private static Map<Transaction.Input, UtxoEntry> baseWith(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (Transaction.Input in : inputs) {
      base.put(in, new UtxoEntry(INPUT_COIN, null, MultiAsset.EMPTY));
    }
    return base;
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(txId(b), 0);
  }

  private static byte[] txId(int b) {
    return filled(32, b);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
