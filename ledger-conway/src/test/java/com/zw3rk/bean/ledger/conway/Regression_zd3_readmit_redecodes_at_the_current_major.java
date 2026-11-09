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
import org.junit.jupiter.api.Test;

/**
 * ZD3: a rollback's re-admit pass restores a drained transaction through the same two steps the
 * rebuild path ({@code readd}) gives a survivor: the canonical envelope of the current tip's era,
 * then a re-decode of the raw bytes at the current protocol major.
 *
 * <p>The rule that tells the two apart is decode-time only. Below decoder version 12 a record may
 * be framed header-first ({@code 9f ff f1 ... fk}); from 12 that framing is refused (D-ENV-RECD-
 * QUIRK, WS75). A transaction admitted under Conway with such a proposal record and drained by a
 * block that is then rolled back across the hard fork must not come back into a Dijkstra mempool,
 * where {@code validate} (which reads the decoded model only) would let it be forged. Upstream
 * re-decodes every held transaction at the fork and drops one that no longer decodes
 * ({@code Dijkstra/Translation.hs:53-67}, cardano-ledger {@code a8202cd7f3}).
 */
final class Regression_zd3_readmit_redecodes_at_the_current_major {

  private static final byte[] SEED = filled(32, 0x11);
  private static final long INPUT_COIN = 1_000_000L;
  private static final long FEE = 100_000L;
  private static final long CONFIRMING_SLOT = 1_000L;
  private static final long ROLLED_BACK_TO = 500L;

  /** (−) A header-first proposal record admitted under Conway is not re-admitted into Dijkstra. */
  @Test
  void aHeaderFirstRecordIsNotReadmittedIntoADijkstraMempool() {
    Mempool mempool = drain(spendTx(0x01, true));

    mempool.setDijkstraTip(() -> true);
    int readmitted = mempool.reAdmitDrainedAbove(ROLLED_BACK_TO);

    assertEquals(0, readmitted, "the bytes no longer decode at the Dijkstra major");
    assertEquals(0, mempool.size());
  }

  /** (+) The same record is re-admitted while the tip is still Conway: the major is unchanged. */
  @Test
  void aHeaderFirstRecordIsReadmittedWhileTheTipIsConway() {
    Mempool mempool = drain(spendTx(0x01, true));

    int readmitted = mempool.reAdmitDrainedAbove(ROLLED_BACK_TO);

    assertEquals(1, readmitted);
    assertEquals(1, mempool.size());
  }

  /** (+) An ordinary transaction crosses the fork: it comes back, in the Dijkstra shape. */
  @Test
  void anOrdinaryTransactionIsReadmittedIntoADijkstraMempool() {
    Mempool mempool = drain(spendTx(0x01, false));

    mempool.setDijkstraTip(() -> true);
    int readmitted = mempool.reAdmitDrainedAbove(ROLLED_BACK_TO);

    assertEquals(1, readmitted);
    assertEquals(1, mempool.size());
  }

  // ---- fixtures ---------------------------------------------------------------------------

  /** A Conway mempool that admitted {@code tx}, then drained it as confirmed. */
  private static Mempool drain(byte[] tx) {
    Mempool mempool =
        new Mempool(baseWith(input(0x01)), new ProtocolParams(0, 0, 0, 0, 16_384), 0, 1 << 20);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx));
    List<byte[]> ids = mempool.snapshot().stream().map(t -> t.transaction().txId()).toList();
    mempool.remove(ids, CONFIRMING_SLOT);
    assertEquals(0, mempool.size(), "precondition: the transaction is drained as confirmed");
    return mempool;
  }

  private static byte[] spendTx(int inputByte, boolean headerFirstProposal) {
    byte[] body = spendBody(txId(inputByte), headerFirstProposal);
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

  private static byte[] spendBody(byte[] inTxId, boolean headerFirstProposal) {
    CborWriter body = new CborWriter();
    body.writeMapHeader(headerFirstProposal ? 4 : 3);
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
    if (headerFirstProposal) {
      // proposal_procedures: one [deposit 0, reward account, InfoAction, anchor], framed
      // header-first: the indefinite header `9f ff`, then the four fields as siblings.
      byte[] account = new byte[29];
      account[0] = (byte) 0xE0;
      Arrays.fill(account, 1, 29, (byte) 0xAA);
      body.writeUInt(20).writeArrayHeader(1);
      body.writeEncoded(new byte[] {(byte) 0x9f, (byte) 0xff});
      body.writeUInt(0).writeBytes(account);
      body.writeArrayHeader(1).writeUInt(6);
      body.writeArrayHeader(2).writeText("abc").writeBytes(filled(32, 0x33));
    }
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
