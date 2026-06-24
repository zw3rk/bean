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

  /**
   * The representative subset submitted to the stock node. Extend as the corpus grows.
   *
   * <p><b>Honesty note on the devnet UTxO.</b> The reject differential runs against a stock node
   * whose UTxO is tiny (a fresh devnet). Several of these vectors spend a <i>fabricated</i> input
   * (it can't be funded without a known on-chain UTxO), so the node's UTXO rule fires
   * <i>first</i> — the verdict <b>coalesces to a {@code BadInputsUTxO} ("All inputs are spent")</b>
   * rather than the named class (a fee/balance/witness rule can only be reached for inputs that
   * resolve). The {@code expectedNodeVerdict} below is therefore a <b>best-effort label of the rule
   * the vector is <i>built to</i> violate</b>, not a promise of the exact {@code PredicateFailure}
   * string the devnet node will emit. The differential's primary, load-bearing assertion is "the
   * node <b>rejects</b> ({@code RejectTx})"; the verdict class is documentation. {@code
   * InputSetEmptyUTxO} is the one class that does not depend on a resolvable input, so it is
   * expected verbatim.
   */
  public static List<Vector> all() {
    return List.of(
        // TX-13: the Conway UTXO rule rejects an empty input set (InputSetEmptyUTxO). bean rejects
        // it too (Phase1RejectCorpusTest.rejectsAnEmptyInputSet). No input to resolve ⇒ the node
        // emits this verdict verbatim (it precedes the inputs-resolve check).
        new Vector("phase1/InputSetEmptyUTxO", "InputSetEmptyUTxO", emptyInputs()),
        // The Conway UTXO rule rejects a tx whose input is not in the UTxO (BadInputsUTxO). bean
        // rejects it too (Phase1RejectCorpusTest.rejectsSpendingAnInputNotInTheUtxo). (A node may
        // surface MissingVKeyWitnessesUTXOW first for the unwitnessed fabricated input — still a
        // reject, which is the differential point.)
        new Vector("phase1/BadInputsUTxO", "BadInputsUTxO", unknownInput()),
        // TX-11: a tx with fee 0 violates the minimum-fee rule (FeeTooSmallUTxO). Built to under-pay
        // the fee; bean rejects this class (LedgerValidator min-fee check). On the devnet the
        // fabricated input can't resolve, so the node's verdict COALESCES to BadInputsUTxO before it
        // gets to weigh the fee — still a reject (the differential point).
        new Vector("phase1/FeeTooSmallUTxO", "FeeTooSmallUTxO", feeTooSmall()),
        // UTXOW: a tx that spends an input but supplies NO vkey witness violates the
        // MissingVKeyWitnessesUTXOW rule. Mirrors the witness rule class
        // (Phase1RejectCorpusTest.rejectsAnInvalidVkeyWitness). On the devnet the fabricated input
        // can't resolve, so the node's UTXO rule fires first and the verdict COALESCES to
        // BadInputsUTxO — but a real funded run would surface MissingVKeyWitnessesUTXOW. Either way
        // a reject. (Distinct from BadInputsUTxO above: that one carries a dummy witness; this one
        // deliberately carries an EMPTY witness set to exercise the missing-witness path.)
        new Vector("phase1/MissingVKeyWitnessesUTXOW", "MissingVKeyWitnessesUTXOW", missingWitness()),
        // TX-11: outputs (+ fee) exceed any plausible input value (ValueNotConservedUTxO).
        // 1_000_000_000_000 ADA out + a tiny fee, balanced against an input that cannot exist.
        // Mirrors Phase1RejectCorpusTest.rejectsValueNotConserved. On the devnet the fabricated
        // input can't resolve, so the verdict COALESCES to BadInputsUTxO before conservation is
        // checked — still a reject. A funded run with an under-valued real input surfaces
        // ValueNotConservedUTxO.
        new Vector("phase1/ValueNotConservedUTxO", "ValueNotConservedUTxO", valueNotConserved()),
        // A malformed/oversized vector: a single output far above maxTxSize / maxValSize via a giant
        // (≈64 KiB) bytestring "address". The node rejects this at the wire/size guard — it is NOT a
        // clean phase-1 PredicateFailure class. Labeled accordingly; the assertion remains "the node
        // rejects". This guards the fail-closed behaviour on adversarial oversized input.
        new Vector("malformed/OversizedTx", "TxTooLarge/decode-reject", oversizedTx()));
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

  /**
   * A Conway tx with fee 0 — violates the minimum-fee rule (FeeTooSmallUTxO). Structurally it is a
   * single-input single-output tx; the only deliberate break is the zero fee. (It carries a dummy
   * witness so it reaches the rule rather than being dropped at decode. The input is fabricated, so
   * a devnet node's verdict coalesces to BadInputsUTxO — see {@link #all()}.)
   */
  private static byte[] feeTooSmall() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x0F)) // fabricated tx id
            .writeUInt(0) // output index
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(adaOutput())
            .writeUInt(2) // fee
            .writeUInt(0) // fee = 0 — below any minimum
            .toByteArray();
    return genTx(conwayTx(body, true));
  }

  /**
   * A Conway tx that spends an input but supplies an EMPTY witness set — violates
   * MissingVKeyWitnessesUTXOW. Distinct from {@link #unknownInput()} (which carries a dummy
   * witness): here the witness set is empty so the missing-witness path is exercised. (The input is
   * fabricated, so a devnet node's verdict coalesces to BadInputsUTxO — see {@link #all()}.)
   */
  private static byte[] missingWitness() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x0E)) // fabricated tx id
            .writeUInt(0) // output index
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(adaOutput())
            .writeUInt(2) // fee
            .writeUInt(200_000)
            .toByteArray();
    return genTx(conwayTx(body, false)); // empty witness set — no vkey for the spent input
  }

  /**
   * A Conway tx whose output value can't be conserved — outputs (+ fee) far exceed any plausible
   * input (ValueNotConservedUTxO). The single output mints 10^12 ADA (10^18 lovelace) from a
   * fabricated input. (The input is fabricated, so a devnet node's verdict coalesces to
   * BadInputsUTxO before conservation is checked — see {@link #all()}.)
   */
  private static byte[] valueNotConserved() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    for (int i = 1; i < addr.length; i++) {
      addr[i] = 0x11;
    }
    byte[] hugeOutput =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(addr)
            .writeUInt(1_000_000_000_000_000_000L) // 10^18 lovelace = 1e12 ADA, unconservable
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x0D)) // fabricated tx id
            .writeUInt(0) // output index
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(hugeOutput)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .toByteArray();
    return genTx(conwayTx(body, true));
  }

  /**
   * A malformed/oversized tx: a single output with a ≈64 KiB bytestring "address", pushing the tx
   * past maxTxSize / maxValSize. The node rejects it at the size/wire guard — this is NOT a clean
   * phase-1 PredicateFailure class (it never reaches the rules). It exercises fail-closed behaviour
   * on adversarial oversized input; the assertion is simply "the node rejects".
   */
  private static byte[] oversizedTx() {
    byte[] giantAddr = filled(64 * 1024, 0x42); // 64 KiB — well past any address/value size bound
    byte[] giantOutput =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(giantAddr)
            .writeUInt(1_000_000)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x0C)) // fabricated tx id
            .writeUInt(0) // output index
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(giantOutput)
            .writeUInt(2) // fee
            .writeUInt(200_000)
            .toByteArray();
    return genTx(conwayTx(body, true));
  }

  /** A byte array of length {@code n} filled with the low 8 bits of {@code b}. */
  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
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
