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
package com.zw3rk.bean.wallet.reject;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.List;

/**
 * Manufactured-invalid transactions for the reject-side <b>differential</b> (HE-D6,
 * {@code lode/plan/honest-enforcing-node.md} WS-D). Each vector is a structurally-decodable Conway
 * tx that violates exactly one phase-1 ledger rule, so a stock {@code cardano-node} <b>rejects</b>
 * it with a known {@code PredicateFailure} — the oracle that pins bean's reject set to the node's
 * (not bean's opinion). {@link RejectDifferentialMain} submits these to a stock node over N2C
 * {@code LocalTxSubmission} and asserts the node rejects each (an {@code AcceptTx} is a fail-open
 * gap).
 *
 * <p>The builders are pure (no I/O), so the tx/genTx encoding is unit-tested offline even though the
 * differential run needs a live node. The verdict classes are grounded in upstream cardano-ledger
 * (Conway {@code UTXO}/{@code UTXOW} rules); each vector mirrors a {@code Phase1RejectCorpusTest}
 * vector bean already rejects — HE-D6 confirms the node agrees.
 */
public final class RejectVectors {

  private RejectVectors() {}

  /**
   * A manufactured-invalid vector: its stable name (mirrors the {@code Phase1RejectCorpusTest}
   * vector), the stock-node {@code PredicateFailure} it is expected to provoke, and the era-wrapped
   * {@code GenTx} bytes ready to submit over {@code LocalTxSubmission}.
   */
  public record Vector(String name, String expectedNodeVerdict, byte[] genTx) {
    public Vector {
      genTx = genTx.clone();
    }

    /** WARNING: returns the internal array (not a copy) — do not mutate. */
    @Override
    public byte[] genTx() {
      return genTx;
    }
  }

  /** The representative subset submitted to the stock node. Extend as the corpus grows. */
  public static List<Vector> all() {
    return List.of(
        // TX-13: the Conway UTXO rule rejects an empty input set (InputSetEmptyUTxO). bean rejects
        // it too (Phase1RejectCorpusTest.rejectsAnEmptyInputSet).
        new Vector("phase1/InputSetEmptyUTxO", "InputSetEmptyUTxO", emptyInputs()),
        // The Conway UTXO rule rejects a tx whose input is not in the UTxO (BadInputsUTxO). bean
        // rejects it too (Phase1RejectCorpusTest.rejectsSpendingAnInputNotInTheUtxo). (A node may
        // surface MissingVKeyWitnessesUTXOW first for the unwitnessed fabricated input — still a
        // reject, which is the differential point.)
        new Vector("phase1/BadInputsUTxO", "BadInputsUTxO", unknownInput()));
  }

  // ── tx construction (minimal structurally-valid Conway tx, one broken rule) ────────────────

  /**
   * Era-wrap a signed-tx CBOR as a HardFork GenTx: {@code [eraTelescopeIndex, #6.24(bstr .cbor
   * tx)]} (Conway = 6). The era tx must be CBOR-in-CBOR (tag 24) wrapped — a stock cardano-node's
   * {@code LocalTxSubmission} decoder requires the tag (it fails {@code "expected tag"} on a raw
   * inner tx); bean's own N2C server is lenient and also accepts the unwrapped form.
   */
  private static byte[] genTx(byte[] txCbor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex())
        .writeCborInCbor(txCbor)
        .toByteArray();
  }

  /** A structurally-valid Conway tx with NO inputs — violates the non-empty-input-set rule. */
  private static byte[] emptyInputs() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(0) // (empty set)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(adaOutput())
            .writeUInt(2) // fee
            .writeUInt(200_000)
            .toByteArray();
    return genTx(conwayTx(body, true));
  }

  /** A Conway tx spending a fabricated input not in any UTxO — violates the inputs-resolve rule. */
  private static byte[] unknownInput() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(new byte[32]) // fabricated tx id (all zero) — not on any chain
            .writeUInt(0) // output index
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(adaOutput())
            .writeUInt(2) // fee
            .writeUInt(200_000)
            .toByteArray();
    return genTx(conwayTx(body, false));
  }

  /** A legacy ada-only output {@code [address, coin]} to a fabricated testnet enterprise address. */
  private static byte[] adaOutput() {
    byte[] addr = new byte[29]; // 0x60 (testnet enterprise) ‖ 28-byte payment key hash
    addr[0] = 0x60;
    for (int i = 1; i < addr.length; i++) {
      addr[i] = 0x11;
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(addr)
        .writeUInt(1_000_000)
        .toByteArray();
  }

  /**
   * Wrap a tx body into a full Conway transaction {@code [body, witnessSet, isValid, auxiliary]}.
   * {@code withDummyWitness} adds one (invalid) vkey witness so the tx is well-formed enough to
   * reach the UTXO rule rather than being dropped at decode.
   */
  private static byte[] conwayTx(byte[] body, boolean withDummyWitness) {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeEncoded(body);
    if (withDummyWitness) {
      w.writeMapHeader(1)
          .writeUInt(0) // vkey witnesses
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(new byte[32]) // vkey
          .writeBytes(new byte[64]); // signature
    } else {
      w.writeMapHeader(0); // empty witness set
    }
    return w.writeBool(true) // is_valid
        .writeNull() // auxiliary_data
        .toByteArray();
  }
}
