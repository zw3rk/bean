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
 * distributed by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * PLT-2 — the mempool evaluated full CEK phase-2 scripts before the phase-1 structural, witness
 * and UTxO checks, so a zero-signature, missing-input, zero-fee or expired submission forced the
 * node to run Plutus evaluation up to {@code maxTxExUnits} before phase-1 rejected it.
 *
 * <p>Oracle: upstream runs the ledger's phase-1 rules before scripts can consume budget; here the
 * verdict is structural: a transaction that fails <em>both</em> a cheap phase-1 rule and phase-2
 * must be rejected with the phase-1 reason, proving the cheap checks ran first. Each fixture pairs
 * a phase-1 fault with an always-failing script, so the pre-fix order reports the phase-2 failure
 * instead.
 */
final class Regression_sec_plt2_phase1_before_phase2 {

  private static final long COIN = 5_000_000L;
  private static final ProtocolParams FREE = new ProtocolParams(0, 0);

  /** An always-failing V3 script, matching the existing mempool plutus fixtures. */
  private static WitnessSet.PlutusScript failingScript() {
    UplcAst.Program parsed =
        UplcParser.toDeBruijn(UplcParser.parse("(program 1.0.0 (lam ctx (error)))"));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, UplcFlatEncoder.encode(parsed));
  }

  private static Mempool mempool(Map<Transaction.Input, UtxoEntry> utxo) {
    Mempool m = new Mempool(new HashMap<>(utxo), FREE, -1, 1 << 20);
    m.setPhase2Enforce(true);
    return m;
  }

  private static Mempool.Rejected admit(Mempool m, byte[] tx) {
    return assertInstanceOf(
        Mempool.Rejected.class, m.admit(tx), () -> "expected a rejection, got accept");
  }

  @Test
  void missingInputIsReportedBeforePhase2Runs() {
    WitnessSet.PlutusScript script = failingScript();
    Transaction.Input missing = input(0x10, 0);
    Transaction.Input collateral = input(0xCC, 1);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateral, keyLocked(1_000_000L, 0xCC));
    Mempool m = mempool(utxo);
    byte[] tx =
        standalone(
            body().inputs(missing).outputs(out(1_000_000L)).fee(0).collateral(collateral).build(),
            plutusWits(script));
    Mempool.Rejected rejected = admit(m, tx);
    assertTrue(
        // IL1 (CN78): every input spent is the MEMPOOL rule's "All inputs are spent" (a phase-1
        // refusal, as before); a partly spent transaction still reads "not found in UTxO".
        rejected.reason().contains("not found in UTxO")
            || rejected.reason().contains("All inputs are spent"),
        () -> "a missing input must fail phase-1 first, got: " + rejected.reason());
  }

  @Test
  void expiredIntervalIsReportedBeforePhase2Runs() {
    WitnessSet.PlutusScript script = failingScript();
    Transaction.Input in = input(0x20, 0);
    Transaction.Input collateral = input(0xCC, 2);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, scriptLocked(COIN, script));
    utxo.put(collateral, keyLocked(1_000_000L, 0xCC));
    Mempool m = mempool(utxo);
    m.setCurrentSlot(1_000);
    byte[] tx =
        standalone(
            body().inputs(in).outputs(out(COIN)).fee(0).ttl(10).collateral(collateral).build(),
            plutusWits(script));
    Mempool.Rejected rejected = admit(m, tx);
    assertTrue(
        rejected.reason().contains("expired"),
        () -> "an expired interval must fail phase-1 first, got: " + rejected.reason());
  }

  @Test
  void missingWitnessIsReportedBeforePhase2Runs() {
    WitnessSet.PlutusScript script = failingScript();
    Transaction.Input in = input(0x30, 0);
    Transaction.Input collateral = input(0xCC, 3);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, scriptLocked(COIN, script));
    utxo.put(collateral, keyLocked(1_000_000L, 0xCC));
    Mempool m = mempool(utxo);
    // No vkey witnesses at all: the key-locked collateral has no signature.
    byte[] tx =
        standalone(
            body().inputs(in).outputs(out(COIN)).fee(0).collateral(collateral).build(),
            plutusWits(script));
    Mempool.Rejected rejected = admit(m, tx);
    assertTrue(
        rejected.reason().contains("missing required vkey witness"),
        () -> "a missing witness must fail phase-1 first, got: " + rejected.reason());
  }

  // ── fixtures ─────────────────────────────────────────────────────────────────────────────

  private static UtxoEntry scriptLocked(long coin, WitnessSet.PlutusScript script) {
    return new UtxoEntry(coin, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY);
  }

  private static UtxoEntry keyLocked(long coin, int fill) {
    return new UtxoEntry(
        coin, Credential.keyHash(Blake2b.hash224(filled(32, fill))), MultiAsset.EMPTY);
  }

  private static Transaction.Input input(int fill, int index) {
    return new Transaction.Input(filled(32, fill), index);
  }

  private static byte[] out(long coin) {
    // A Babbage-form output on the wildcard network (-1 skips the network rule).
    byte[] addr = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    addr[0] = 0x60;
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A witness set carrying one V3 script (key 7) and one SPEND redeemer (key 5). */
  private static byte[] plutusWits(WitnessSet.PlutusScript script) {
    byte[] redeemers =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0) // tag: spend
            .writeUInt(0) // index
            .writeArrayHeader(2)
            .writeUInt(0) // redeemer data: I 0
            .writeArrayHeader(2)
            .writeUInt(10_000_000) // ex_units memory
            .writeUInt(10_000_000) // ex_units steps
            .toByteArray();
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(5)
        .writeEncoded(redeemers)
        .writeUInt(7)
        .writeArrayHeader(1)
        .writeBytes(script.cbor())
        .toByteArray();
  }

  private static byte[] standalone(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** A transaction_body map, emitted in ascending key order. */
  private static final class Body {
    private final TreeMap<Long, byte[]> fields = new TreeMap<>();

    Body inputs(Transaction.Input... inputs) {
      CborWriter w = new CborWriter().writeArrayHeader(inputs.length);
      for (Transaction.Input in : inputs) {
        w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
      }
      fields.put(0L, w.toByteArray());
      return this;
    }

    Body outputs(byte[]... outputs) {
      CborWriter w = new CborWriter().writeArrayHeader(outputs.length);
      for (byte[] o : outputs) {
        w.writeEncoded(o);
      }
      fields.put(1L, w.toByteArray());
      return this;
    }

    Body fee(long fee) {
      fields.put(2L, new CborWriter().writeUInt(fee).toByteArray());
      return this;
    }

    Body ttl(long slot) {
      fields.put(3L, new CborWriter().writeUInt(slot).toByteArray());
      return this;
    }

    Body collateral(Transaction.Input... inputs) {
      CborWriter w = new CborWriter().writeArrayHeader(inputs.length);
      for (Transaction.Input in : inputs) {
        w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
      }
      fields.put(13L, w.toByteArray());
      return this;
    }

    byte[] build() {
      CborWriter w = new CborWriter().writeMapHeader(fields.size());
      fields.forEach((key, value) -> w.writeUInt(key).writeEncoded(value));
      return w.toByteArray();
    }
  }

  private static Body body() {
    return new Body();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
