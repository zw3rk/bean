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
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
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
 * Regression (all-era from-genesis soak straggler): the phase-2 {@code txInfoValidRange}
 * <b>upper</b> bound closure is protocol-version dependent for an <em>upper-bound-only</em>
 * interval ({@code invalidHereafter} with no {@code invalidBefore}). The ledger's {@code
 * transVITime} (cardano-ledger {@code Cardano.Ledger.Alonzo.TxInfo}) is:
 *
 * <pre>{@code
 * ValidityInterval SNothing (SJust i) ->
 *   if translateUpperBoundForPlutusScripts pv   -- pvMajor pv > 8  (Conway, PV>=9)
 *     then Interval (LowerBound NegInf True) (strictUpperBound t)   -- EXCLUSIVE (closure False)
 *     else PV1.to t                                                 -- INCLUSIVE (closure True)
 * }</pre>
 *
 * So an Alonzo/Babbage (PV<=8) script sees a <b>closed</b> upper bound, while a Conway (PV>=9)
 * script sees an <b>open</b> one. bean unconditionally emitted the open (exclusive, closure False)
 * Conway form, so a pre-Conway {@code ttl}-checking validator whose deadline equals the interval's
 * upper endpoint took the failure branch (the endpoint was wrongly excluded) and bean hit an {@code
 * error} term where the chain's tx was {@code is_valid=true} — a single safe-direction divergence
 * on a real Preprod Babbage V2 SPEND tx ({@code
 * 97c841af58e7d00afbbb88f3604eed776dc639b1fd12fdb687f07d3524d6cc02}).
 *
 * <p>This test pins the closure per protocol major on the upper-bound-only path. (The
 * <em>both-bounds</em> path stays unconditionally exclusive in every era — the ledger's
 * intentionally-preserved legacy quirk, asserted separately below.) See
 * lode/research/plutus/phase2-live-differential.md and cardano-ledger's {@code
 * transVITimeUpperBoundIsClosed}/{@code transVITimeUpperBoundIsOpen} tests.
 */
final class Regression_phase2_validrange_upperbound_preconway_inclusive {

  private static final long UPPER_SLOT = 28_191_799L; // the straggler's invalidHereafter slot
  private static final long LOWER_SLOT = 28_000_000L;

  private static Transaction txUpperOnly() {
    return tx(new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.of(UPPER_SLOT)));
  }

  private static Transaction txBothBounds() {
    return tx(
        new Transaction.ValidityInterval(OptionalLong.of(LOWER_SLOT), OptionalLong.of(UPPER_SLOT)));
  }

  private static Transaction tx(Transaction.ValidityInterval vi) {
    byte[] txid = filled(32, 0x01);
    return new Transaction(
        txid,
        List.of(new Transaction.Input(filled(32, 0xAB), 0)),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        vi,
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
        new Transaction.Input(filled(32, 0xAB), 0),
        new UtxoEntry(1000, Credential.scriptHash(filled(28, 0xEE)), MultiAsset.EMPTY));
  }

  /** The {@code closure} (Bool: False=Constr 0, True=Constr 1) of the validRange upper bound. */
  private static long upperBoundClosureTag(Transaction tx, int protocolMajor) {
    byte[] ctx =
        ScriptContextBuilder.buildContext(
            WitnessSet.PlutusScript.Language.V2,
            ws().redeemers().getFirst(),
            tx,
            ws(),
            utxo(),
            null,
            protocolMajor);
    // ScriptContext = Constr 0 [TxInfo, Purpose]; V2 TxInfo field 7 (0-based) = validRange =
    // Constr 0 [LowerBound, UpperBound]; UpperBound = Constr 0 [Extended, Closure(Bool)].
    // (V2 TxInfo: 0=inputs 1=refInputs 2=outputs 3=fee 4=mint 5=dcert 6=wdrl 7=validRange.)
    Constr sc = (Constr) parse(ctx);
    Constr txInfo = (Constr) sc.fields.get(0);
    Constr validRange = (Constr) txInfo.fields.get(7);
    Constr upper = (Constr) validRange.fields.get(1);
    return ((Constr) upper.fields.get(1)).tag; // closure Bool tag
  }

  /** The Extended-bound value (Finite t) of the validRange upper bound, for a sanity check. */
  private static BigInteger upperBoundFinite(Transaction tx, int protocolMajor) {
    byte[] ctx =
        ScriptContextBuilder.buildContext(
            WitnessSet.PlutusScript.Language.V2,
            ws().redeemers().getFirst(),
            tx,
            ws(),
            utxo(),
            null,
            protocolMajor);
    Constr sc = (Constr) parse(ctx);
    Constr txInfo = (Constr) sc.fields.get(0);
    Constr validRange = (Constr) txInfo.fields.get(7);
    Constr upper = (Constr) validRange.fields.get(1);
    Constr finite = (Constr) upper.fields.get(0);
    assertEquals(1, finite.tag, "Finite extended bound is Constr 1");
    return ((IntD) finite.fields.get(0)).v;
  }

  @Test
  void preConwayUpperOnlyIsInclusive() {
    // PV8 (Babbage): translateUpperBoundForPlutusScripts(8) == false ⇒ closed/inclusive (True=1).
    assertEquals(
        1L,
        upperBoundClosureTag(txUpperOnly(), 8),
        "PV<=8 upper-bound-only validRange must have an INCLUSIVE (closed) upper bound");
    assertEquals(BigInteger.valueOf(UPPER_SLOT), upperBoundFinite(txUpperOnly(), 8));
  }

  @Test
  void conwayUpperOnlyIsExclusive() {
    // PV9+ (Conway): translateUpperBoundForPlutusScripts(9) == true ⇒ open/exclusive (False=0).
    assertEquals(
        0L,
        upperBoundClosureTag(txUpperOnly(), 9),
        "PV>=9 upper-bound-only validRange must have an EXCLUSIVE (open) upper bound");
    assertEquals(
        0L,
        upperBoundClosureTag(txUpperOnly(), 11),
        "the deployed-Conway default keeps the EXCLUSIVE (open) upper bound");
  }

  @Test
  void bothBoundsAlwaysExclusive() {
    // The both-bounds path uses strictUpperBound unconditionally in EVERY era (the ledger's
    // intentionally-preserved legacy quirk) — closure must be exclusive (False=0) at PV8 and PV9.
    assertEquals(
        0L,
        upperBoundClosureTag(txBothBounds(), 8),
        "both-bounds validRange upper bound is exclusive even pre-Conway (legacy quirk)");
    assertEquals(
        0L,
        upperBoundClosureTag(txBothBounds(), 11),
        "both-bounds validRange upper bound stays exclusive in Conway");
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
