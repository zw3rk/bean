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
package com.zw3rk.bean.plutus.uplc;

import com.zw3rk.bean.crypto.BytesKey;
import java.util.Objects;

/**
 * The cross-transaction identity of a decoded Plutus program for the L1 program cache ({@link
 * PlutusProgramCache}).
 *
 * <p>A decoded program depends on exactly these four inputs, so they are the key:
 *
 * <ul>
 *   <li>{@code scriptHash} — bean's own {@code Blake2b-224(languageTag ‖ scriptCbor)} (never a
 *       transaction-claimed hash). The language tag byte ({@code 0x01..0x04}) already separates V3
 *       from V4: the same flat bytes under different tags hash differently.
 *   <li>{@code language} — the evaluator profile (PlutusV4 runs as PlutusV3), i.e. the decoder's
 *       builtin-availability gate.
 *   <li>{@code plutusMajor} — the protocol version the plutus release reads its tables at ({@link
 *       PlutusRules#protocolVersion(int)} of the ledger's major), selecting the Plutus Core version
 *       and decode bounds.
 *   <li>{@code rules} — the linked plutus release (1.68 vs 1.71) whose tables judge the program.
 * </ul>
 *
 * <p>The key is necessary but not sufficient: a hit must additionally verify the stored flat bytes
 * against the caller's ({@link PlutusProgramCache#lookup}), so a hash collision can never serve the
 * wrong program.
 */
public record ProgramKey(
    BytesKey scriptHash,
    CostModelParamOrder.PlutusLanguage language,
    int plutusMajor,
    PlutusRules rules) {
  public ProgramKey {
    Objects.requireNonNull(scriptHash, "scriptHash");
    Objects.requireNonNull(language, "language");
    Objects.requireNonNull(rules, "rules");
  }
}
