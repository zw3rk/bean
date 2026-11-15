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
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Standalone-CBOR Plutus and plain-transfer transactions for full-validation, phase-2-enforcing
 * mempool tests and the M-GOD2 monitor-hold bench. Every economic rule is off ({@link #FREE}), so
 * a fixture trips only what a test targets; each Plutus spend pledges vkey-locked collateral
 * (BEAN-AR2-02).
 */
final class Phase2AdmitFixture {

  /** Every economic rule off, including the {@code maxTxExUnits} cap (0 = unchecked). */
  static final ProtocolParams FREE = new ProtocolParams(0, 0);

  /** Succeeds at once. */
  static final String PASS = "(program 1.0.0 (lam ctx (con unit ())))";

  /** Loops until the declared budget is exhausted, then fails (mostly memory-bound). */
  static final String OMEGA = "(program 1.0.0 (lam ctx [(lam x [x x]) (lam x [x x])]))";

  /** Loops hashing a 1 KiB bytestring each turn until the budget is exhausted (CPU-bound). */
  static final String SHA_LOOP =
      "(program 1.0.0 (lam ctx [(lam x [x x]) (lam x [(lam u [x x]) [(builtin sha2_256) (con"
          + " bytestring #"
          + "ab".repeat(1024)
          + ")]])]))";

  private Phase2AdmitFixture() {}

  static WitnessSet.PlutusScript v3(String program) {
    UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse(program));
    // One CBOR byte-string wrapper around the flat bytes, as on chain (P-PEEL refuses raw flat).
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(p)).toByteArray());
  }

  static Transaction.Input input(int fill, int index) {
    return new Transaction.Input(filled(32, fill), index);
  }

  /** A script-locked input for {@code script}, worth {@code coin}. */
  static UtxoEntry scriptLocked(WitnessSet.PlutusScript script, long coin) {
    return new UtxoEntry(coin, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY);
  }

  /** A full-validation, phase-2-enforcing mempool over {@code utxo} (copied). */
  static Mempool mempool(Map<Transaction.Input, UtxoEntry> utxo) {
    Mempool mempool = new Mempool(new HashMap<>(utxo), FREE, -1, 1L << 26);
    mempool.setPhase2Enforce(true);
    return mempool;
  }

  /**
   * {@code [body, wits, true, null]} spending script-locked {@code in} with {@code script} and one
   * SPEND redeemer declaring {@code (mem, steps)}.
   */
  static byte[] plutusTx(
      Transaction.Input in,
      Transaction.Input collateral,
      long coin,
      WitnessSet.PlutusScript script,
      long mem,
      long steps) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeEncoded(inputs(in))
            .writeUInt(1)
            .writeEncoded(outputs(out(coin)))
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(13)
            .writeEncoded(inputs(collateral))
            .toByteArray();
    byte[] redeemers =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0) // tag: spend
            .writeUInt(0) // index
            .writeArrayHeader(2)
            .writeUInt(0) // redeemer data: I 0
            .writeArrayHeader(2)
            .writeUInt(mem)
            .writeUInt(steps)
            .toByteArray();
    byte[] wits =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(5)
            .writeEncoded(redeemers)
            .writeUInt(7)
            .writeArrayHeader(1)
            .writeBytes(script.cbor())
            .toByteArray();
    return standalone(body, wits);
  }

  /** {@code [body, {}, true, null]}: a script-free transfer of {@code in}'s full coin. */
  static byte[] transferTx(Transaction.Input in, long coin) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeEncoded(inputs(in))
            .writeUInt(1)
            .writeEncoded(outputs(out(coin)))
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return standalone(body, new CborWriter().writeMapHeader(0).toByteArray());
  }

  /**
   * Whether {@code t} is inside {@link Phase2Validator} — script decode and CEK evaluation. The CEK
   * itself runs on a deep-stack worker that {@code t} joins, so {@code t}'s own stack shows the
   * validator frame for the whole evaluation, and a {@code plutus.*} frame only intermittently.
   */
  static boolean inEvaluator(Thread t) {
    boolean validator = false;
    for (StackTraceElement e : t.getStackTrace()) {
      if (e.getClassName().equals(ScriptWellFormedness.class.getName())) {
        // NDC-2: phase-1 script well-formedness decodes each script through Phase2Validator, in
        // the admission's first monitor section. That is a bounded decode under the monitor, not
        // the CEK the regression is about: it must not satisfy "evaluating scripts".
        return false;
      }
      validator |= e.getClassName().equals(Phase2Validator.class.getName());
    }
    return validator;
  }

  /** The txid of a standalone transaction built here. */
  static byte[] txId(byte[] standalone) {
    return Mempool.Tx.decode(standalone).transaction().txId();
  }

  private static byte[] standalone(byte[] body, byte[] wits) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] inputs(Transaction.Input... inputs) {
    CborWriter w = new CborWriter().writeArrayHeader(inputs.length);
    for (Transaction.Input in : inputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  private static byte[] outputs(byte[]... outputs) {
    CborWriter w = new CborWriter().writeArrayHeader(outputs.length);
    for (byte[] o : outputs) {
      w.writeEncoded(o);
    }
    return w.toByteArray();
  }

  /** A Babbage-form output {@code {0: enterprise address, 1: coin}} on network 0. */
  private static byte[] out(long coin) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    address[0] = (byte) 0x60;
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
