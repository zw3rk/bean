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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * MEM42-1 — {@code Mempool.resolves} must replay-check collateral, not just spend/reference.
 *
 * <p>{@code admitWithEviction} replays the byte-fit survivors over the live base and cascade-drops
 * any survivor orphaned by an evicted ancestor. The check used {@code externalReadInputs} (spend ∪
 * reference), so a survivor whose <em>collateral</em> input spends an output created by the evicted
 * transaction was kept: the held set then contained a transaction whose collateral can never
 * resolve.
 *
 * <p>The fix checks {@code adoptionInputs} (spend ∪ reference ∪ collateral) instead. This test pins
 * the discriminating case: {@code survivor} pledges the evicted transaction's output as collateral,
 * a replacement {@code newcomer} evicts that transaction, and the survivor must be cascade-dropped
 * while the newcomer is admitted.
 */
final class Regression_mem42_1_eviction_drops_collateral_orphaned_survivor {

  private static final byte[] SEED = filled(32, 0x11);
  private static final long INPUT_COIN = 1_000_000L;
  private static final long FEE = 100_000L;
  private static final long OUT_COIN = INPUT_COIN - FEE;

  @Test
  @DisplayName("a survivor whose collateral spends the evicted tx output is cascade-dropped")
  void collateralOrphanedSurvivorIsDroppedWhileTheReplacementIsAdmitted() {
    byte[] first = spendTx(0x01, null);
    byte[] firstId = ConwayTx.txId(bodyOf(first));
    byte[] survivor = spendTx(0x02, new Transaction.Input(firstId, 0));
    byte[] newcomer = spendTx(0x03, null);

    Mempool mempool =
        new Mempool(
            baseWith(input(0x01), input(0x02), input(0x03)),
            new ProtocolParams(0, 0, 0, 0, 16_384),
            0,
            first.length + survivor.length + 2 * Mempool.PER_TX_OVERHEAD);
    Mempool.Result gotFirst = mempool.admit(first);
    assertInstanceOf(Mempool.Accepted.class, gotFirst, () -> "first rejected: " + gotFirst);
    Mempool.Result gotSurvivor = mempool.admit(survivor);
    assertInstanceOf(
        Mempool.Accepted.class,
        gotSurvivor,
        () -> "precondition: survivor rejected: " + gotSurvivor);
    assertEquals(2, mempool.size());

    // `newcomer` fits only after evicting `first` (same shape, same size): the admission goes
    // through admitWithEviction with `survivor` as the byte-fit survivor.
    Mempool.Result gotNewcomer = mempool.admit(newcomer);
    assertInstanceOf(
        Mempool.Accepted.class, gotNewcomer, () -> "the replacement rejected: " + gotNewcomer);

    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(1, held.size(), "the evicted tx is gone and its collateral orphan with it");
    assertArrayEquals(
        ConwayTx.txId(bodyOf(newcomer)),
        held.get(0).transaction().txId(),
        "the replacement is what remains held");
  }

  @Test
  @DisplayName("the same collateral pledge stays held when nothing is evicted")
  void collateralPledgeSurvivesANonEvictingAdmission() {
    byte[] first = spendTx(0x01, null);
    byte[] firstId = ConwayTx.txId(bodyOf(first));
    byte[] survivor = spendTx(0x02, new Transaction.Input(firstId, 0));
    byte[] newcomer = spendTx(0x03, null);

    Mempool mempool =
        new Mempool(
            baseWith(input(0x01), input(0x02), input(0x03)),
            new ProtocolParams(0, 0, 0, 0, 16_384),
            0,
            first.length + survivor.length + newcomer.length + 3 * Mempool.PER_TX_OVERHEAD);
    Mempool.Result gotFirst = mempool.admit(first);
    assertInstanceOf(Mempool.Accepted.class, gotFirst, () -> "first rejected: " + gotFirst);
    Mempool.Result gotSurvivor = mempool.admit(survivor);
    assertInstanceOf(
        Mempool.Accepted.class, gotSurvivor, () -> "survivor rejected: " + gotSurvivor);
    Mempool.Result gotNewcomer = mempool.admit(newcomer);
    assertInstanceOf(
        Mempool.Accepted.class, gotNewcomer, () -> "newcomer rejected: " + gotNewcomer);

    assertEquals(3, mempool.size(), "no eviction, no cascade-drop");
    assertTrue(
        mempool.snapshot().stream()
            .anyMatch(t -> Arrays.equals(t.transaction().txId(), ConwayTx.txId(bodyOf(survivor)))),
        "the collateral-dependent survivor is still held");
  }

  // ---- fixtures --------------------------------------------------------------

  /**
   * A plain signed spend of {@code inputByte} to one output, optionally pledging {@code collateral}
   * (Conway body key 13). All three transactions share the shape (and size); the survivor
   * additionally carries the ~38-byte collateral entry.
   */
  private static byte[] spendTx(int inputByte, Transaction.Input collateral) {
    byte[] body = spendBody(txId(inputByte), collateral);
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

  private static byte[] spendBody(byte[] inTxId, Transaction.Input collateral) {
    CborWriter body = new CborWriter();
    body.writeMapHeader(collateral == null ? 3 : 4);
    body.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2).writeBytes(inTxId).writeUInt(0);
    // The output is owned by the signing key: pledging or spending it later must present
    // this key's witness (a zero payment hash would demand an unownable signature).
    byte[] outAddr = new byte[29];
    outAddr[0] = 0x60;
    System.arraycopy(signerHash(), 0, outAddr, 1, 28);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(outAddr)
        .writeUInt(1)
        .writeUInt(OUT_COIN);
    body.writeUInt(2).writeUInt(FEE);
    if (collateral != null) {
      body.writeUInt(13)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(collateral.txId())
          .writeUInt(collateral.index());
    }
    return body.toByteArray();
  }

  private static byte[] signerHash() {
    return Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  }

  /** The raw body (element 0) of a standalone transaction. */
  private static byte[] bodyOf(byte[] standaloneTx) {
    return ConwayTx.decodeTransaction(standaloneTx).rawBody();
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
