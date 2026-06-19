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

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Encodes a Conway LocalTxSubmission reject reason as a {@code HardForkApplyTxErr}, the exact wire
 * form cardano-cli decodes for {@code MsgRejectTx = [2, rejectReason]}.
 *
 * <p>The envelope + nesting were traced end-to-end from the pinned reference sources (not
 * inferred); full derivation in {@code
 * lode/research/ouroboros-network/localtxsubmission-reject-reason.md}:
 *
 * <pre>
 *   encodeEitherMismatch [Right]  (Common.hs)  -> encodeListLen 1            -> [ _ ]
 *   encodeNS                      (Common.hs)  -> [eraIndex, eraApplyTxErr]  -> [6, _]
 *   ApplyTxError (enc ver >= 9)   (Mempool.hs) -> list of pred-failures      -> [ pf, ... ]
 *   ConwayLedgerPredFailure.ConwayUtxowFailure (Ledger.hs:161, Sum 1)        -> [1, _]
 *   BabbageUtxowPredFailure.UtxoFailure        (Utxow.hs:156,  Sum 2)        -> [2, _]
 *   BabbageUtxoPredFailure.AlonzoInBabbage…     (Utxo.hs:451,   Sum 1)        -> [1, _]
 *   AlonzoUtxoPredFailure.BadInputsUTxO         (Utxo.hs:609,   Sum 0)        -> [0, set]
 *   Set TxIn (enc ver >= 2)        (Encoder.hs) -> plain array, NO 258 tag    -> [ [txid,ix], ... ]
 *   TxIn                           (TxIn.hs)     -> [bstr32 txId, uint index]
 * </pre>
 *
 * <p>List/Set use the ledger's length-threshold rule (enc ver &ge; 2): an exact-length array for
 * &le; {@value #LENGTH_THRESHOLD} elements, indefinite-length above. The {@code Set} is emitted in
 * Haskell {@code Ord TxIn} order (txId unsigned-lexicographic, then index) for byte-fidelity.
 *
 * <p>The structure + tags are authoritative (read from source); a final byte-for-byte check against
 * a real cardano-node reject is the recommended gate before this becomes the default reply.
 */
public final class HardForkApplyTxErrCodec {

  /** Conway's position in the Cardano HardFork era list (Byron 0 … Conway 6, Dijkstra 7). */
  public static final int CONWAY_ERA_INDEX = 6;

  /** Ledger {@code lengthThreshold}: collections with &gt; 23 elements use indefinite length. */
  private static final int LENGTH_THRESHOLD = 23;

  private static final Comparator<Transaction.Input> TXIN_ORDER =
      Comparator.comparing(Transaction.Input::txId, Arrays::compareUnsigned)
          .thenComparingLong(Transaction.Input::index);

  private HardForkApplyTxErrCodec() {}

  /** Convenience for the single-failure common case. */
  public static byte[] encode(ConwayApplyTxErr failure) {
    return encode(List.of(failure));
  }

  /**
   * Encode a non-empty list of Conway ledger predicate failures as the full {@code
   * HardForkApplyTxErr} wire form {@code [ [eraIndex, [pf, …]] ]}.
   */
  public static byte[] encode(List<ConwayApplyTxErr> failures) {
    if (failures.isEmpty()) {
      throw new IllegalArgumentException("ApplyTxError must carry >= 1 predicate failure");
    }
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1); // encodeEitherMismatch [Right a] (HardFork-NTC enabled)
    w.writeArrayHeader(2); // encodeNS = [eraIndex, eraApplyTxErr]
    w.writeUInt(CONWAY_ERA_INDEX);
    boolean indef = beginColl(w, failures.size()); // ApplyTxError = list of predicate failures
    for (ConwayApplyTxErr f : failures) {
      encodeLedgerFailure(w, f);
    }
    endColl(w, indef);
    return w.toByteArray();
  }

  private static void encodeLedgerFailure(CborWriter w, ConwayApplyTxErr f) {
    switch (f) {
      case ConwayApplyTxErr.BadInputsUtxo b -> {
        beginAlonzoUtxoFailure(w);
        w.writeArrayHeader(2).writeUInt(0); // AlonzoUtxoPredFailure.BadInputsUTxO
        List<Transaction.Input> ordered = b.inputs().stream().sorted(TXIN_ORDER).toList();
        boolean indef = beginColl(w, ordered.size()); // Set TxIn (no 258 tag for enc ver >= 2)
        for (Transaction.Input in : ordered) {
          w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index()); // TxIn = [txId, index]
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.FeeTooSmall fee -> {
        beginAlonzoUtxoFailure(w);
        // AlonzoUtxoPredFailure.FeeTooSmallUTxO (tag 4) = [4, minFee, theFee] — two Coins (uints).
        w.writeArrayHeader(3).writeUInt(4).writeUInt(fee.minFee()).writeUInt(fee.suppliedFee());
      }
    }
  }

  /**
   * Open the envelope shared by every Conway {@code AlonzoUtxoPredFailure}: {@code
   * ConwayUtxowFailure(1) → UtxoFailure(2) → AlonzoInBabbageUtxoPredFailure(1)}. The caller then
   * writes the specific Alonzo UTXO failure array (e.g. {@code [0, set]} or {@code [4, c1, c2]}).
   */
  private static void beginAlonzoUtxoFailure(CborWriter w) {
    w.writeArrayHeader(2).writeUInt(1); // ConwayLedgerPredFailure.ConwayUtxowFailure
    w.writeArrayHeader(2).writeUInt(2); //   BabbageUtxowPredFailure.UtxoFailure
    w.writeArrayHeader(2).writeUInt(1); //     BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure
  }

  /** Open a collection header per the ledger threshold rule; returns whether it is indefinite. */
  private static boolean beginColl(CborWriter w, int size) {
    if (size <= LENGTH_THRESHOLD) {
      w.writeArrayHeader(size);
      return false;
    }
    w.beginIndefiniteArray();
    return true;
  }

  private static void endColl(CborWriter w, boolean indef) {
    if (indef) {
      w.writeBreak();
    }
  }
}
