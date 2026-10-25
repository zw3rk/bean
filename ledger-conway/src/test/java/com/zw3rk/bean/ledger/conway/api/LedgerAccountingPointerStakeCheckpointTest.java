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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for T6: pre-Conway pointer-address incremental stake ({@code byPointer} / {@code
 * pointerIndex}) lost across {@code LedgerAccountingProvider} checkpoint/restore. A from-genesis
 * fold that checkpoints in Shelley..Babbage (where pointer stake is active) and restores must keep
 * the pointer stake; otherwise pre-checkpoint pointer-address outputs drop out of the live snapshot
 * and spends of those outputs are no-ops.
 */
final class LedgerAccountingPointerStakeCheckpointTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input input(int txByte, long index) {
    return new Transaction.Input(filled(32, txByte), index);
  }

  private static Addresses.StakePointer pointer(long slot, int txIx, int certIx) {
    return new Addresses.StakePointer(slot, txIx, certIx);
  }

  private static byte[] writeLiveIndex4(
      Map<Transaction.Input, IncrementalStake.StakeRef> index,
      Map<Addresses.StakePointer, Long> byPointer,
      Map<Transaction.Input, IncrementalStake.PointerStakeRef> pointerIndex) {
    CborWriter w = new CborWriter();
    LedgerAccountingProviderCheckpointCodec.writeLiveIndex(w, index, byPointer, pointerIndex);
    return w.toByteArray();
  }

  private static LedgerAccountingProviderCheckpointCodec.DecodedLiveIndex readLiveIndex4(
      byte[] bytes) {
    return LedgerAccountingProviderCheckpointCodec.readLiveIndexAndPointerStake(
        new CborReader(MemorySegment.ofArray(bytes)));
  }

  @Test
  void pointerStakeRoundTripsThroughCheckpointField() {
    Map<Transaction.Input, IncrementalStake.StakeRef> index = new HashMap<>();
    index.put(input(1, 0), new IncrementalStake.StakeRef(Credential.keyHash(filled(28, 7)), 100L));
    Map<Addresses.StakePointer, Long> byPointer = new HashMap<>();
    byPointer.put(pointer(10, 2, 0), 500L);
    byPointer.put(pointer(10, 2, 1), 300L);
    Map<Transaction.Input, IncrementalStake.PointerStakeRef> pointerIndex = new HashMap<>();
    pointerIndex.put(input(2, 0), new IncrementalStake.PointerStakeRef(pointer(10, 2, 0), 500L));
    pointerIndex.put(input(3, 1), new IncrementalStake.PointerStakeRef(pointer(10, 2, 1), 300L));

    LedgerAccountingProviderCheckpointCodec.DecodedLiveIndex decoded =
        readLiveIndex4(writeLiveIndex4(index, byPointer, pointerIndex));
    assertEquals(index, decoded.index());
    assertEquals(byPointer, decoded.byPointer());
    assertEquals(pointerIndex, decoded.pointerIndex());
  }

  @Test
  void emptyPointerStakeIsByteIdenticalToLegacyEncoding() {
    Map<Transaction.Input, IncrementalStake.StakeRef> index = new HashMap<>();
    index.put(input(1, 0), new IncrementalStake.StakeRef(Credential.keyHash(filled(28, 7)), 100L));

    CborWriter legacy = new CborWriter();
    LedgerAccountingProviderCheckpointCodec.writeLiveIndex(legacy, index);
    assertArrayEquals(legacy.toByteArray(), writeLiveIndex4(index, Map.of(), Map.of()));

    LedgerAccountingProviderCheckpointCodec.DecodedLiveIndex decoded =
        readLiveIndex4(writeLiveIndex4(index, Map.of(), Map.of()));
    assertEquals(index, decoded.index());
    assertTrue(decoded.byPointer().isEmpty());
    assertTrue(decoded.pointerIndex().isEmpty());
  }

  @Test
  void validationRejectsCrossIndexDuplicatesAndMismatchedAggregates() {
    Map<Credential, Long> byCredential = new HashMap<>();
    byCredential.put(Credential.keyHash(filled(28, 7)), 100L);
    Map<Transaction.Input, IncrementalStake.StakeRef> index = new HashMap<>();
    index.put(input(1, 0), new IncrementalStake.StakeRef(Credential.keyHash(filled(28, 7)), 100L));
    Map<Addresses.StakePointer, Long> byPointer = new HashMap<>();
    byPointer.put(pointer(10, 2, 0), 500L);
    Map<Transaction.Input, IncrementalStake.PointerStakeRef> pointerIndex = new HashMap<>();
    pointerIndex.put(input(2, 0), new IncrementalStake.PointerStakeRef(pointer(10, 2, 0), 500L));
    Map<Transaction.Input, Long> liveOutputCoins = new HashMap<>();
    liveOutputCoins.put(input(1, 0), 100L);
    liveOutputCoins.put(input(2, 0), 500L);

    // Consistent maps validate.
    LedgerAccountingCheckpointCodec.validateLiveStake(
        byCredential, index, byPointer, pointerIndex, liveOutputCoins);

    // The same input in both indices is rejected.
    Map<Transaction.Input, IncrementalStake.PointerStakeRef> dup = new HashMap<>(pointerIndex);
    dup.put(input(1, 0), new IncrementalStake.PointerStakeRef(pointer(10, 2, 0), 100L));
    Map<Transaction.Input, Long> dupCoins = new HashMap<>(liveOutputCoins);
    assertThrows(
        IllegalStateException.class,
        () ->
            LedgerAccountingCheckpointCodec.validateLiveStake(
                byCredential, index, byPointer, dup, dupCoins));

    // A pointer aggregate that does not match its per-output index is rejected.
    Map<Addresses.StakePointer, Long> badAggregate = new HashMap<>(byPointer);
    badAggregate.put(pointer(10, 2, 0), 499L);
    assertThrows(
        IllegalStateException.class,
        () ->
            LedgerAccountingCheckpointCodec.validateLiveStake(
                byCredential, index, badAggregate, pointerIndex, liveOutputCoins));
  }
}
