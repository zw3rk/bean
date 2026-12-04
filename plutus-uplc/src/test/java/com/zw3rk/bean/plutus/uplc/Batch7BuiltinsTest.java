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

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * plutus 1.73 batch-7 builtins (default-fun tags 101–105, Dijkstra/PV12): {@code multiIndexArray},
 * {@code policies}, {@code assetCount}, {@code keepPolicies}, {@code dropPolicies}.
 *
 * <p>Denotations: {@code plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2500-2544},
 * {@code PlutusCore/Arrays.hs} (the 1024-index limit, checked during the traversal) and {@code
 * PlutusCore/Value.hs:462-511} (ascending policies, the 256-id filter bound, long ids ignored) at
 * 1.73.0.0. Budgets below are hand-computed from the 1.73 {@code builtinCostModelE.json} parameters
 * over upstream's size measures (list length, {@code ValueOuterSize} = policy count, {@code
 * ValueOuterDepth} = {@code floor(log2(policies)) + 1}, 1 for the empty value).
 */
@DisplayName("Batch-7 builtins (plutus 1.73)")
class Batch7BuiltinsTest {

  private static UplcAst.Const integer(long n) {
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(n));
  }

  private static UplcAst.Const bs(int... bytes) {
    byte[] b = new byte[bytes.length];
    for (int i = 0; i < bytes.length; i++) {
      b[i] = (byte) bytes[i];
    }
    return new UplcAst.Const.ByteStringValue(b);
  }

  /** Parse a (con value ...) literal and extract the ValueValue. */
  private static UplcAst.Const.ValueValue value(String literal) {
    var prog = UplcParser.parse("(program 1.0.0 (con value " + literal + "))");
    return (UplcAst.Const.ValueValue) ((UplcAst.Term.Constant) prog.term()).value();
  }

  private static UplcAst.Const.ProtoList intList(long... ns) {
    List<UplcAst.Const> elems = new ArrayList<>();
    for (long n : ns) {
      elems.add(integer(n));
    }
    return new UplcAst.Const.ProtoList(UplcAst.Type.INTEGER, List.copyOf(elems));
  }

  private static UplcAst.Const.ProtoList idList(byte[]... ids) {
    List<UplcAst.Const> elems = new ArrayList<>();
    for (byte[] id : ids) {
      elems.add(new UplcAst.Const.ByteStringValue(id.clone()));
    }
    return new UplcAst.Const.ProtoList(UplcAst.Type.BYTESTRING, List.copyOf(elems));
  }

  private static ExBudget cost(UplcAst.BuiltinFunction fn, List<UplcAst.Const> args) {
    return BuiltinCostModel.DEFAULT.cost(fn, args);
  }

  // ── multiIndexArray ───────────────────────────────────────────────────────

  @Test
  void multiIndexArray_readsInOrder() {
    var arr = new UplcAst.Const.ProtoArray(List.of(integer(11), integer(22), integer(33)));
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MULTI_INDEX_ARRAY, List.of(arr, intList(2, 0)));
    assertInstanceOf(UplcAst.Const.ProtoList.class, r);
    List<UplcAst.Const> elems = ((UplcAst.Const.ProtoList) r).elements();
    assertEquals(2, elems.size());
    assertEquals(BigInteger.valueOf(33), ((UplcAst.Const.IntegerValue) elems.get(0)).value());
    assertEquals(BigInteger.valueOf(11), ((UplcAst.Const.IntegerValue) elems.get(1)).value());
  }

  @Test
  void multiIndexArray_emptyIndicesIsEmpty() {
    var arr = new UplcAst.Const.ProtoArray(List.of(integer(11)));
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MULTI_INDEX_ARRAY, List.of(arr, intList()));
    assertEquals(0, ((UplcAst.Const.ProtoList) r).elements().size());
  }

  @Test
  void multiIndexArray_outOfBoundsFails() {
    var arr = new UplcAst.Const.ProtoArray(List.of(integer(11)));
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.MULTI_INDEX_ARRAY, List.of(arr, intList(1))));
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.MULTI_INDEX_ARRAY, List.of(arr, intList(-1))));
  }

  @Test
  void multiIndexArray_tooManyIndicesFails() {
    var arr = new UplcAst.Const.ProtoArray(List.of(integer(7)));
    long[] zeros = new long[1025];
    List<UplcAst.Const> elems = new ArrayList<>();
    for (int i = 0; i < 1025; i++) {
      elems.add(integer(0));
    }
    var ids = new UplcAst.Const.ProtoList(UplcAst.Type.INTEGER, List.copyOf(elems));
    assertEquals(1025, zeros.length); // documents the count: 1024 accepted, 1025 refused
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MULTI_INDEX_ARRAY, List.of(arr, ids)));
  }

  @Test
  void multiIndexArray_nonIntegerIndexFails() {
    var arr = new UplcAst.Const.ProtoArray(List.of(integer(11)));
    var bad = new UplcAst.Const.ProtoList(UplcAst.Type.BYTESTRING, List.of(bs(0x00)));
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MULTI_INDEX_ARRAY, List.of(arr, bad)));
  }

  @Test
  void multiIndexArray_nonArrayFails() {
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.MULTI_INDEX_ARRAY, List.of(integer(1), intList(0))));
  }

  @Test
  void multiIndexArray_budgetIsQuadraticInIndexCount() {
    // cpu 326163 + 12304*2 + 2*2^2 = 350779, mem 4 + 3*2 = 10 (builtinCostModelE.json at 1.73).
    var arr = new UplcAst.Const.ProtoArray(List.of(integer(11), integer(22), integer(33)));
    ExBudget b = cost(UplcAst.BuiltinFunction.MULTI_INDEX_ARRAY, List.of(arr, intList(2, 0)));
    assertEquals(350779L, b.cpu());
    assertEquals(10L, b.memory());
  }

  // ── policies ──────────────────────────────────────────────────────────────

  @Test
  void policies_listsAscendingWithLovelaceFirst() {
    // upstream golden shape: lovelace (empty symbol) first, then byte order.
    var v = value("[(#, [(#, 579)]), (#aa, [(#aa, 100)]), (#bb, [(#cc, 5)])]");
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.POLICIES, List.of(v));
    assertInstanceOf(UplcAst.Const.ProtoList.class, r);
    List<UplcAst.Const> elems = ((UplcAst.Const.ProtoList) r).elements();
    assertEquals(3, elems.size());
    assertArrayEquals(new byte[0], ((UplcAst.Const.ByteStringValue) elems.get(0)).bytes());
    assertArrayEquals(
        new byte[] {(byte) 0xaa}, ((UplcAst.Const.ByteStringValue) elems.get(1)).bytes());
    assertArrayEquals(
        new byte[] {(byte) 0xbb}, ((UplcAst.Const.ByteStringValue) elems.get(2)).bytes());
  }

  @Test
  void policies_emptyValueIsEmpty() {
    var v = value("[]");
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.POLICIES, List.of(v));
    assertEquals(0, ((UplcAst.Const.ProtoList) r).elements().size());
  }

  @Test
  void policies_budgetCountsPoliciesNotEntries() {
    // 2 policies: cpu 930912 + 13220*2 = 957352, mem 4 + 3*2 = 10 — the outer size, not the
    // 3-entry total.
    var v = value("[(#aa, [(#aa, 100), (#bb, 1)]), (#bb, [(#cc, 5)])]");
    ExBudget b = cost(UplcAst.BuiltinFunction.POLICIES, List.of(v));
    assertEquals(957352L, b.cpu());
    assertEquals(10L, b.memory());
  }

  // ── assetCount ────────────────────────────────────────────────────────────

  @Test
  void assetCount_countsEntries() {
    var v = value("[(#aa, [(#aa, 100), (#bb, 1)]), (#bb, [(#cc, 5)])]");
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.ASSET_COUNT, List.of(v));
    assertEquals(BigInteger.valueOf(3), ((UplcAst.Const.IntegerValue) r).value());
  }

  @Test
  void assetCount_budgetIsConstant() {
    var v = value("[(#aa, [(#aa, 100)])]");
    ExBudget b = cost(UplcAst.BuiltinFunction.ASSET_COUNT, List.of(v));
    assertEquals(129043L, b.cpu());
    assertEquals(10L, b.memory());
  }

  // ── keepPolicies / dropPolicies ───────────────────────────────────────────

  @Test
  void keepPolicies_keepsListedPolicies() {
    var v = value("[(#aa, [(#aa, 100)]), (#bb, [(#cc, 5)])]");
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.KEEP_POLICIES, List.of(idList(new byte[] {(byte) 0xbb}), v));
    assertInstanceOf(UplcAst.Const.ValueValue.class, r);
    var kept = (UplcAst.Const.ValueValue) r;
    assertEquals(1, kept.assets().size());
    assertEquals(BigInteger.valueOf(5), kept.assets().get("bb").get("cc"));
  }

  @Test
  void keepPolicies_unknownAndLongIdsAreIgnored() {
    var v = value("[(#aa, [(#aa, 100)])]");
    byte[] longId = new byte[33];
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.KEEP_POLICIES,
            List.of(idList(new byte[] {(byte) 0xcc}, longId), v));
    assertEquals(0, ((UplcAst.Const.ValueValue) r).assets().size());
  }

  @Test
  void keepPolicies_tooManyIdsFails() {
    var v = value("[]");
    List<UplcAst.Const> elems = new ArrayList<>();
    for (int i = 0; i < 257; i++) {
      elems.add(bs(i & 0xff));
    }
    var ids = new UplcAst.Const.ProtoList(UplcAst.Type.BYTESTRING, List.copyOf(elems));
    var ex =
        assertThrows(
            CekMachine.CekException.class,
            () -> Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.KEEP_POLICIES, List.of(ids, v)));
    assertTrue(ex.getMessage().contains("maximum number of policy ids (256) exceeded"));
  }

  @Test
  void keepPolicies_256IdsAreAccepted() {
    var v = value("[]");
    List<UplcAst.Const> elems = new ArrayList<>();
    for (int i = 0; i < 256; i++) {
      elems.add(bs(i & 0xff));
    }
    var ids = new UplcAst.Const.ProtoList(UplcAst.Type.BYTESTRING, List.copyOf(elems));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.KEEP_POLICIES, List.of(ids, v));
    assertEquals(0, ((UplcAst.Const.ValueValue) r).assets().size());
  }

  @Test
  void dropPolicies_removesListedPolicies() {
    var v = value("[(#aa, [(#aa, 100)]), (#bb, [(#cc, 5)])]");
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.DROP_POLICIES, List.of(idList(new byte[] {(byte) 0xaa}), v));
    var dropped = (UplcAst.Const.ValueValue) r;
    assertEquals(1, dropped.assets().size());
    assertEquals(BigInteger.valueOf(5), dropped.assets().get("bb").get("cc"));
  }

  @Test
  void dropPolicies_duplicateIdsDoNoHarm() {
    var v = value("[(#aa, [(#aa, 100)])]");
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.DROP_POLICIES,
            List.of(idList(new byte[] {(byte) 0xaa}, new byte[] {(byte) 0xaa}), v));
    assertEquals(0, ((UplcAst.Const.ValueValue) r).assets().size());
  }

  @Test
  void dropPolicies_tooManyIdsFails() {
    var v = value("[]");
    List<UplcAst.Const> elems = new ArrayList<>();
    for (int i = 0; i < 257; i++) {
      elems.add(bs(i & 0xff));
    }
    var ids = new UplcAst.Const.ProtoList(UplcAst.Type.BYTESTRING, List.copyOf(elems));
    assertThrows(
        CekMachine.CekException.class,
        () -> Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.DROP_POLICIES, List.of(ids, v)));
  }

  @Test
  void keepPolicies_budgetMultipliesListLengthByOuterDepth() {
    // 1 id, 2 policies (depth floor(log2(2))+1 = 2): cpu 335279 + 57077*1*2 = 449433,
    // mem 32 + 32*1*2 = 96.
    var v = value("[(#aa, [(#aa, 100)]), (#bb, [(#cc, 5)])]");
    ExBudget b =
        cost(UplcAst.BuiltinFunction.KEEP_POLICIES, List.of(idList(new byte[] {(byte) 0xaa}), v));
    assertEquals(449433L, b.cpu());
    assertEquals(96L, b.memory());
  }

  @Test
  void dropPolicies_budgetMultipliesListLengthByOuterDepth() {
    // 1 id, 2 policies: cpu 345402 + 57932*1*2 = 461266, mem 32 + 36*1*2 = 104.
    var v = value("[(#aa, [(#aa, 100)]), (#bb, [(#cc, 5)])]");
    ExBudget b =
        cost(UplcAst.BuiltinFunction.DROP_POLICIES, List.of(idList(new byte[] {(byte) 0xaa}), v));
    assertEquals(461266L, b.cpu());
    assertEquals(104L, b.memory());
  }

  @Test
  void policyFilter_emptyValueMeasuresDepthOne() {
    // The empty value has outer depth 1, not 0: the multiplied size still charges the list.
    var v = value("[]");
    ExBudget keep = cost(UplcAst.BuiltinFunction.KEEP_POLICIES, List.of(idList(new byte[0]), v));
    assertEquals(335279L + 57077L, keep.cpu());
    assertEquals(32L + 32L, keep.memory());
  }

  // ── decode gating ─────────────────────────────────────────────────────────

  private static byte[] flatBareBuiltin(String name) {
    var prog = UplcParser.toDeBruijn(UplcParser.parse("(program 1.0.0 (builtin " + name + "))"));
    return UplcFlatEncoder.encode(prog);
  }

  @Test
  void batch7TagsAreRejectedUnderOlderRulesAtEveryProtocolVersion() {
    // plutus 1.71 keeps batch 7 at futurePV (Versions.hs: "implemented but not yet approved for
    // release in any protocol version"): a 1.71 node rejects tags 101-105 at deserialisation at
    // every PV, so bean must too — otherwise an isValid=false transaction naming one would be
    // phase-2-valid for bean and phase-1-invalid upstream (a W42 regression).
    byte[] flat = flatBareBuiltin("policies");
    for (int pv : new int[] {10, 11, 12, 13}) {
      int atPv = pv;
      assertThrows(
          IllegalArgumentException.class,
          () ->
              UplcFlatDecoder.decode(
                  flat,
                  CostModelParamOrder.PlutusLanguage.PLUTUS_V3,
                  atPv,
                  PlutusRules.DIJKSTRA_1_71),
          "tag 101 at PV " + atPv + " under the 1.71 rules");
      assertThrows(
          IllegalArgumentException.class,
          () ->
              UplcFlatDecoder.decode(
                  flat,
                  CostModelParamOrder.PlutusLanguage.PLUTUS_V3,
                  atPv,
                  PlutusRules.LEGACY_1_68),
          "tag 101 at PV " + atPv + " under the legacy rules");
    }
  }

  @Test
  void batch7TagsDecodeUnder173RulesFromDijkstraPv() {
    // plutus 1.73 enables batch 7 at dijkstraPV (12) in every language.
    byte[] flat = flatBareBuiltin("policies");
    assertDoesNotThrow(
        () ->
            UplcFlatDecoder.decode(
                flat, CostModelParamOrder.PlutusLanguage.PLUTUS_V3, 12, PlutusRules.DIJKSTRA_1_73));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            UplcFlatDecoder.decode(
                flat, CostModelParamOrder.PlutusLanguage.PLUTUS_V3, 11, PlutusRules.DIJKSTRA_1_73),
        "the PV-12 floor still applies under the 1.73 rules");
  }
}
