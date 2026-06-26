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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: {@code unConstrData} on a <b>general</b> {@code Constr} (CBOR tag&nbsp;102) whose
 * constructor index does not fit a signed Java {@code long} must preserve the full unsigned index —
 * it must <em>not</em> be truncated through {@code BigInteger.longValue()}.
 *
 * <p>Plutus {@code Data}'s {@code Constr} index is an arbitrary-precision {@code Integer} (the node
 * keeps it unbounded). The general encoding {@code tag 102 [i, fields]} can carry an index up to
 * (and beyond) {@code maxBound Word64 = 2^64-1}. {@code decodeCborConstr} decoded the index into a
 * {@code BigInteger} correctly but then did {@code constructorTag = ct.longValue()}, so an index of
 * {@code 0xFFFF_FFFF_FFFF_FFFF} (= {@code 2^64-1}) overflowed a signed {@code long} to {@code -1}.
 * A validator that round-trips such a {@code Constr} (e.g. {@code unConstrData} then re-{@code
 * constrData}/{@code serialiseData} the output and hashes it) then serialised {@code Constr (-1)}
 * ({@code d8 66 82 20 …}) instead of {@code Constr 2^64-1} ({@code d8 66 82 1b ffff… …}), so its
 * {@code sha2_256}/{@code equalsData} check failed and the script hit {@code error} — even though
 * the {@code ScriptContext} was byte-identical to the node's (the canonical {@code uplc} succeeded
 * on the same context).
 *
 * <p>This was the from-genesis preprod phase-2 V3-SPEND (and V2-SPEND) "Encountered error term"
 * safe-direction reject class that survived the {@code chooseData} bignum fix: e.g. tx {@code
 * 2ed1a74a…} (V3 SPEND), whose datum carried a {@code Constr 18446744073709551615}. See
 * lode/research/plutus/unconstrdata-word64-tag.md.
 */
class Regression_unconstrdata_word64_tag {

  private static final HexFormat HEX = HexFormat.of();

  // 2^64 - 1 = maxBound Word64 — the largest Constr index the node's Word64-bounded decoder
  // accepts, and the exact index that overflowed a signed Java long to -1.
  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  /** {@code unConstrData (Constr 2^64-1 [])} must return index 2^64-1, NOT -1. */
  @Test
  void unConstrDataPreservesWord64MaxIndex() {
    // General Constr: tag 102 (0xD8 0x66), array of 2 = [index, fields], index = 0x1b<u64>,
    // fields = empty array 0x80.  d8 66 82 1b ffffffffffffffff 80
    byte[] cbor = HEX.parseHex("d866821bffffffffffffffff80");
    var pair =
        (UplcAst.Const.ProtoPair)
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.UN_CONSTR_DATA, List.of(new UplcAst.Const.DataValue(cbor)));
    BigInteger index = ((UplcAst.Const.IntegerValue) pair.fst()).value();
    assertEquals(
        WORD64_MAX,
        index,
        "unConstrData of a tag-102 Constr with index 2^64-1 must preserve the full unsigned index"
            + " (signed-long truncation wrongly produced -1)");
  }

  /**
   * Round-trip: {@code serialiseData (constrData 2^64-1 [])} must reproduce the canonical CBOR with
   * the {@code 0x1b}-encoded Word64 index, not a {@code 0x20} ({@code -1}).
   */
  @Test
  void serialiseDataRoundTripsWord64MaxIndex() {
    var nil =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MK_NIL_DATA, List.of(new UplcAst.Const.UnitValue()));
    var constr =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.CONSTR_DATA,
            List.of(new UplcAst.Const.IntegerValue(WORD64_MAX), nil));
    var ser =
        (UplcAst.Const.ByteStringValue)
            Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(constr));
    assertEquals(
        "d866821bffffffffffffffff80",
        HEX.formatHex(ser.bytes()),
        "serialiseData of Constr 2^64-1 [] must encode the index as a CBOR Word64 (0x1b…),"
            + " matching PlutusCore.Data.encodeData");
  }

  /**
   * Re-decoding what unConstrData round-trips must round-trip the index too (decode/encode pin).
   */
  @Test
  void canonicaliseRoundTripsWord64MaxIndex() {
    // unConstrData then constrData (rebuild) must canonicalise back to the same bytes.
    byte[] cbor = HEX.parseHex("d866821bffffffffffffffff80");
    var pair =
        (UplcAst.Const.ProtoPair)
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.UN_CONSTR_DATA, List.of(new UplcAst.Const.DataValue(cbor)));
    var rebuilt =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.CONSTR_DATA, List.of(pair.fst(), pair.snd()));
    var ser =
        (UplcAst.Const.ByteStringValue)
            Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(rebuilt));
    assertEquals(
        "d866821bffffffffffffffff80",
        HEX.formatHex(ser.bytes()),
        "unConstrData → constrData → serialiseData must preserve the 2^64-1 index");
  }

  /**
   * A genuinely-negative index path stays intact (the node would never emit it, but the codec must
   * be self-consistent): the general form with a negative integer round-trips to itself.
   */
  @Test
  void negativeIndexStaysNegative() {
    // d8 66 82 20 80 = Constr (-1) [] — bean's encoder DOES emit this for a negative index
    // (PlutusCore.Data.encodeData's "soft failure" path); the index must round-trip as -1.
    byte[] cbor = HEX.parseHex("d866822080");
    var pair =
        (UplcAst.Const.ProtoPair)
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.UN_CONSTR_DATA, List.of(new UplcAst.Const.DataValue(cbor)));
    assertEquals(
        BigInteger.valueOf(-1),
        ((UplcAst.Const.IntegerValue) pair.fst()).value(),
        "a genuine Constr (-1) must decode as -1");
  }
}
