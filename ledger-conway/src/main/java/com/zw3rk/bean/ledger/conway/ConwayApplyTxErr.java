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

import java.util.List;

/**
 * A structured Conway LEDGER predicate failure — the inner payload of a LocalTxSubmission {@code
 * MsgRejectTx} reject reason. cardano-cli decodes the reject reason as a {@code HardForkApplyTxErr}
 * (an N-ary sum over the Cardano eras), so bean must emit a structurally-valid Conway {@code
 * ApplyTxError} rather than the text string it historically used (which made the client die with
 * {@code DeserialiseFailure … "expected list len"}; see {@code
 * lode/research/ouroboros-network/localtxsubmission-reject-reason.md}).
 *
 * <p>This is a {@code sealed} hierarchy modelling the failures bean's mempool actually produces. It
 * starts with {@link BadInputsUtxo} (the {@code input not found in UTxO} case — the only one the
 * on-chain tooling has exercised so far via M4.5) and is designed to grow (fee, value-conservation,
 * witness, …) as bean's {@link Mempool}/{@link LedgerValidator} learn to surface structured errors.
 * The wire encoding — including the HardFork + era-index envelope — lives in {@link
 * HardForkApplyTxErrCodec}, kept separate so the data model stays codec-agnostic.
 */
public sealed interface ConwayApplyTxErr permits ConwayApplyTxErr.BadInputsUtxo {

  /**
   * {@code AlonzoUtxoPredFailure.BadInputsUTxO} — one or more transaction inputs are not present in
   * the UTxO. bean raises this as {@code "input not found in UTxO"} ({@link LedgerValidator}); the
   * Haskell ledger nests it Conway {@code UTXOW → UTXO → AlonzoInBabbage → BadInputsUTxO} and
   * cardano-cli prints it as {@code BadInputsUTxO (fromList [<txin> …])}.
   *
   * <p>The {@code inputs} are defensively copied; their order is irrelevant here (the encoder sorts
   * them into the Haskell {@code Set} ordering).
   */
  record BadInputsUtxo(List<Transaction.Input> inputs) implements ConwayApplyTxErr {
    public BadInputsUtxo {
      inputs = List.copyOf(inputs);
      if (inputs.isEmpty()) {
        throw new IllegalArgumentException("BadInputsUtxo requires >= 1 input");
      }
    }
  }
}
