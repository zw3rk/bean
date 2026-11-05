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
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;

/**
 * Decides whether a Haskell node's LocalTxSubmission refusal only says "I do not hold this
 * transaction's inputs" (its parent has not reached that node yet), which is not a verdict on the
 * transaction. Deliberately conservative: any structure it does not recognise exactly, any decode
 * doubt, answers {@code false}, so the caller keeps counting the refusal as a disagreement.
 *
 * <p>Wire shape (era 7, Dijkstra; cardano-ledger {@code 9df9f98c}): {@code [[7, [failure...]]]}
 * (the outer one-element array is the HFC envelope). Each
 * failure is a {@code DijkstraMempoolPredFailure} ({@code Rules/Mempool.hs}): {@code [3]}
 * AllInputsAreSpent (none of the inputs is in the node's mempool UTxO), {@code [1, ledger]}
 * LedgerFailure, {@code [2, text]} MempoolFailure. A ledger failure descends {@code
 * DijkstraLedgerPredFailure} tag 1 (UTXOW), {@code DijkstraUtxowPredFailure} tag 0 (UTXO), then a
 * {@code DijkstraUtxoPredFailure} tag.
 *
 * <p>Accepted UTXO tags, each justified from {@code Rules/Utxo.hs}: 1 BadInputsUTxO (the missing
 * inputs, required for the verdict unless AllInputsAreSpent is present); the consequences of the
 * missing inputs resolving to no value: 6 ValueNotConservedUTxO and 23
 * ValueNotConservedInLegacyMode (consumed is computed over the inputs that resolve), 11 InsufficientCollateral, 19
 * IncorrectTotalCollateralField and 12 ScriptsNotPaidUTxO (the collateral balance is computed over
 * collateral inputs that resolve). Everything else (a phase-2 failure, a fee, a validity interval,
 * a witness failure, a MempoolFailure text, ...) is a real verdict and disqualifies.
 */
final class NodeRefusalClassifier {

  static final int ERA_DIJKSTRA = 7;

  private NodeRefusalClassifier() {}

  /** Whether {@code reasonCbor} is exactly a "node lacks the inputs" refusal; false on doubt. */
  static boolean nodeLacksInputs(byte[] reasonCbor) {
    if (reasonCbor == null || reasonCbor.length == 0) {
      return false;
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(reasonCbor));
      if (definiteArray(r) != 1 || definiteArray(r) != 2 || r.readUInt() != ERA_DIJKSTRA) {
        return false;
      }
      long failures = definiteArray(r);
      if (failures < 1) {
        return false;
      }
      boolean inputsMissing = false;
      for (long i = 0; i < failures; i++) {
        int k = failure(r);
        if (k == 0) {
          return false;
        }
        inputsMissing |= k == 1;
      }
      return inputsMissing && !r.hasRemaining();
    } catch (RuntimeException e) { // CborException, underflow, a bad shape: doubt
      return false;
    }
  }

  /** 1 = inputs missing, 2 = consequence of missing inputs, 0 = anything else. */
  private static int failure(CborReader r) {
    long n = definiteArray(r);
    long tag = r.readUInt();
    if (tag == 3 && n == 1) {
      return 1; // AllInputsAreSpent
    }
    if (tag != 1 || n != 2) {
      return 0;
    }
    if (definiteArray(r) != 2 || r.readUInt() != 1) { // LedgerFailure -> UTXOW
      return 0;
    }
    if (definiteArray(r) != 2 || r.readUInt() != 0) { // UTXOW -> UtxoFailure
      return 0;
    }
    long fields = definiteArray(r);
    long utxo = r.readUInt();
    for (long i = 1; i < fields; i++) {
      r.skipValue();
    }
    return switch ((int) utxo) {
      case 1 -> fields == 2 ? 1 : 0;
      case 6, 23, 11, 19, 12 -> 2;
      default -> 0;
    };
  }

  private static long definiteArray(CborReader r) {
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new IllegalArgumentException("indefinite array");
    }
    return n;
  }
}
