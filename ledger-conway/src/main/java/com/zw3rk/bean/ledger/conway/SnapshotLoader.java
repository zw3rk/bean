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

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;

/**
 * Reads a Cardano ledger-state snapshot (the UTxO-HD {@code state} file:
 * {@code [1, [ledgerState, headerState]]}) and extracts the Conway protocol
 * parameters. The path is navigated with a generic CBOR skip — large interior
 * structures (the certificate state, governance proposals, the DRep pulser) are
 * length-skipped, not interpreted. See lode/research/ledger/snapshot-format.md.
 *
 * <p>Walk (released Conway, UTxO-HD):
 *
 * <pre>
 *   state[1] -&gt; ledgerState (telescope) -&gt; last arm (Conway current era)
 *            -&gt; [bound, [2, shelleyLedgerState]]
 *   shelleyLedgerState[1] -&gt; NewEpochState[3] -&gt; EpochState[1]
 *            -&gt; LedgerState[1] -&gt; UTxOState[3] -&gt; ConwayGovState[3] -&gt; PParams[0,1]
 * </pre>
 */
public final class SnapshotLoader {

  private SnapshotLoader() {}

  /** Extract the Conway protocol parameters from the snapshot {@code state} bytes. */
  public static ProtocolParams loadProtocolParams(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));

    r.readArrayHeader(); // [snapshotVersion, [ledgerState, headerState]]
    r.readUInt(); // snapshot encoding version (1)
    r.readArrayHeader(); // [ledgerState, headerState]

    // ledgerState is a HardForkState telescope; the current era (Conway) is its
    // last arm.
    long arms = r.readArrayHeader();
    for (long i = 0; i < arms - 1; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // current era = [bound, versionedState]
    r.skipValue(); // bound
    r.readArrayHeader(); // versionedState = [2, shelleyLedgerState]
    r.readUInt(); // shelley encoding version (2)

    // Walk down to PParams, skipping the preceding fields at each level.
    enterAndSkipTo(r, 1); // shelleyLedgerState -> NewEpochState (skip the ledger tip)
    enterAndSkipTo(r, 3); // NewEpochState     -> EpochState (skip epoch + block counts)
    enterAndSkipTo(r, 1); // EpochState        -> LedgerState (skip account state)
    enterAndSkipTo(r, 1); // LedgerState       -> UTxOState (skip the certificate state)
    enterAndSkipTo(r, 3); // UTxOState         -> ConwayGovState (skip utxo/deposited/fees)
    enterAndSkipTo(r, 3); // ConwayGovState    -> PParams (skip proposals/committee/constitution)

    r.readArrayHeader(); // PParams positional array
    long minFeeA = r.readUInt(); // idx 0
    long minFeeB = r.readUInt(); // idx 1
    return new ProtocolParams(minFeeA, minFeeB);
  }

  /** Enter the array the reader is positioned at and skip to element {@code index}. */
  private static void enterAndSkipTo(CborReader r, int index) {
    r.readArrayHeader();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
  }
}
