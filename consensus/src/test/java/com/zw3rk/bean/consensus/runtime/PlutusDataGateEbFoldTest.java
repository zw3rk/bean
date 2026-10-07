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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * An Endorser-Block closure entry (a standalone transaction) whose output carries an inline datum
 * that is not a Plutus {@code Data} value no longer decodes (cardano-ledger {@code a8202cd7f3}
 * {@code Plutus/Data.hs:99-103, :220-239}). The sigma fold's existing containment drops such an
 * entry before any mutation and counts it (monitor posture, {@code recordFoldFailure}); the valid
 * twin is folded. Hand-built bytes.
 */
final class PlutusDataGateEbFoldTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A CIP-19 base address (testnet): header 0x00, 28 payment bytes, 28 stake bytes. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  /**
   * {@code [body, {}, true, null]}: one output of 100 lovelace with the inline datum {@code data}.
   */
  private static byte[] standaloneTx(byte[] data) {
    CborWriter w = new CborWriter().writeArrayHeader(4);
    w.writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(baseAddress(0x55))
        .writeUInt(1)
        .writeUInt(100)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeTag(24)
        .writeBytes(data)
        .writeUInt(2)
        .writeUInt(0);
    w.writeMapHeader(0).writeBool(true).writeNull();
    return w.toByteArray();
  }

  @Test
  void aNotDataEbEntryIsDroppedBeforeAnyMutationAndCounted() {
    LedgerStateTracker tracker = new LedgerStateTracker();
    tracker.applyTxBody(standaloneTx(new CborWriter().writeBytes(filled(65, 0x11)).toByteArray()));
    assertEquals(
        0L,
        tracker.ledgerState().utxoStakeOf(Credential.keyHash(filled(28, 0x55))),
        "the state is untouched");
    assertEquals(1, tracker.sigmaFoldCensus().total(), "the drop is counted, not silent");
  }

  @Test
  void theValidTwinIsFolded() {
    LedgerStateTracker tracker = new LedgerStateTracker();
    tracker.applyTxBody(standaloneTx(new CborWriter().writeBytes(filled(64, 0x11)).toByteArray()));
    assertEquals(100L, tracker.ledgerState().utxoStakeOf(Credential.keyHash(filled(28, 0x55))));
    assertTrue(tracker.sigmaFoldCensus().clean(), tracker.sigmaFoldCensus().statusLine());
  }
}
