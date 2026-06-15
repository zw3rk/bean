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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression: phase-2's {@code txInfoValidRange} must be in POSIX time (the ledger's unit), not raw
 * slots — on EVERY path that evaluates phase-2. {@link LedgerValidator} (used by the block-follow
 * phase-1 monitor and the mempool) and {@code Mempool} were calling {@code
 * Phase2Validator.evaluateScripts} with a <b>null</b> {@code SlotTime}, so their phase-2 contexts
 * carried raw slot numbers; a time-checking validator then falsely failed, and bean would treat the
 * tx as phase-2-invalid (collateral) / reject it from the mempool — a self-inflicted divergence
 * from the network (which accepted the tx). Only {@code BlockValidator.phase2Divergences} was wired
 * with the {@code SlotTime}.
 *
 * <p>Fix: thread the network {@link SlotTime} into {@code LedgerValidator} and {@code Mempool}.
 * This test asserts a {@code LedgerValidator} built WITH a {@code SlotTime} produces a POSIX
 * validRange, and WITHOUT one (the legacy/test path) the raw slot — locking the wiring on the
 * validator that both the block path and the mempool use.
 *
 * <p>See lode/research/plutus/phase2-live-differential.md.
 */
final class Regression_phase2_validrange_slottime_wiring {

  private static final byte[] TXID = filled(32, 0xAB);
  private static final long LOWER_SLOT = 125_083_282L; // a Shelley-era Preprod slot
  private static final long UPPER_SLOT = 125_083_882L;

  private static Transaction tx() {
    return new Transaction(
        filled(32, 0x01),
        List.of(new Transaction.Input(TXID, 0)),
        List.of(),
        0,
        0,
        0,
        com.zw3rk.bean.ledger.conway.Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.of(LOWER_SLOT), OptionalLong.of(UPPER_SLOT)),
        MultiAsset.EMPTY,
        List.of(),
        0,
        -1,
        List.of(),
        List.of());
  }

  private static WitnessSet ws() {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, null, new byte[] {0x00}, 1_000_000, 1_000_000)));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    return Map.of(
        new Transaction.Input(TXID, 0),
        new UtxoEntry(1000, Credential.scriptHash(filled(28, 0xEE)), MultiAsset.EMPTY));
  }

  /** The validRange lower-bound integer in the phase-2 context a LedgerValidator builds. */
  private static BigInteger lowerBound(SlotTime slotTime) {
    LedgerValidator lv = new LedgerValidator(utxo(), null, -1, slotTime);
    byte[] ctx =
        lv.phase2ContextForTest(
            WitnessSet.PlutusScript.Language.V3, ws().redeemers().getFirst(), tx(), ws());
    // ScriptContext = Constr 0 [TxInfo, Redeemer, ScriptInfo]; TxInfo field 7 = validRange =
    // Constr 0 [LowerBound, UpperBound]; LowerBound = Constr 0 [Finite, closure]; Finite = Constr 1
    // [I bound].
    Constr sc = (Constr) parse(ctx);
    Constr txInfo = (Constr) sc.fields.get(0);
    Constr validRange = (Constr) txInfo.fields.get(7);
    Constr lower = (Constr) validRange.fields.get(0);
    Constr finite = (Constr) lower.fields.get(0);
    assertEquals(1, finite.tag, "Finite extended bound is Constr 1");
    return ((IntD) finite.fields.get(0)).v;
  }

  @Test
  void slotTimeWiredYieldsPosixValidRange() {
    SlotTime st = SlotTime.forNetwork("preprod");
    assertEquals(
        BigInteger.valueOf(st.posixMillis(LOWER_SLOT)),
        lowerBound(st),
        "with a SlotTime, validRange lower must be POSIX milliseconds");
  }

  @Test
  void noSlotTimeYieldsRawSlot() {
    assertEquals(
        BigInteger.valueOf(LOWER_SLOT),
        lowerBound(null),
        "without a SlotTime, validRange lower is the raw slot (legacy)");
  }

  // ---- minimal Plutus-Data CBOR walker (Constr + Int; others skipped) -------

  private sealed interface D permits Constr, IntD, Other {}

  private record Constr(long tag, List<D> fields) implements D {}

  private record IntD(BigInteger v) implements D {}

  private record Other() implements D {}

  private static D parse(byte[] cbor) {
    return parse(new CborReader(MemorySegment.ofArray(cbor)));
  }

  private static D parse(CborReader r) {
    int m = r.peekMajorType();
    if (m == 6) {
      long tag = r.readTag();
      if (tag == 2 || tag == 3) {
        r.readByteString();
        return new Other();
      }
      long ct = tag >= 1280 ? tag - 1280 + 7 : tag - 121;
      long n = r.readArrayHeader();
      var fields = new java.util.ArrayList<D>();
      if (n < 0) {
        while (!r.tryReadBreak()) {
          fields.add(parse(r));
        }
      } else {
        for (long i = 0; i < n; i++) {
          fields.add(parse(r));
        }
      }
      return new Constr(ct, fields);
    }
    if (m == 0 || m == 1) {
      return new IntD(r.readBigInteger());
    }
    skip(r);
    return new Other();
  }

  private static void skip(CborReader r) {
    switch (r.peekMajorType()) {
      case 0, 1 -> r.readBigInteger();
      case 2 -> r.readByteString();
      case 4 -> {
        long n = r.readArrayHeader();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            skip(r);
          }
        } else {
          for (long i = 0; i < n; i++) {
            skip(r);
          }
        }
      }
      case 5 -> {
        long n = r.readMapHeader();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            skip(r);
            skip(r);
          }
        } else {
          for (long i = 0; i < n; i++) {
            skip(r);
            skip(r);
          }
        }
      }
      case 6 -> parse(r);
      default -> throw new IllegalStateException("unexpected CBOR major type " + r.peekMajorType());
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
