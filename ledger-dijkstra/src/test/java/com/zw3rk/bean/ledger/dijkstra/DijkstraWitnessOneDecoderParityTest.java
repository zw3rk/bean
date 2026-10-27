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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The one-decoder invariant: {@link DijkstraTx#typeWitnessSet(byte[], LeiosPrototype)} routes
 * through the single authoritative W42 witness-set decoder ({@link DijkstraPhase2.Witnesses#of}),
 * so over every {@code transaction_witness_set} and {@code redeemers} sample (valid and
 * invalid-zap-*) both entry points either succeed with equal {@link WitnessSet}s or both throw.
 *
 * <p>Duplicate {@code (tag, index)} redeemer pointers keep last-wins semantics (cardano-ledger
 * {@code Alonzo/TxWits.hs:570/584} {@code Map.fromList}); only duplicate witness-map field keys
 * ({@code 0..8}) are rejected. {@code ExUnits} stay bounded to {@code 0 .. 2^63 - 1} ({@code
 * Int64}).
 */
final class DijkstraWitnessOneDecoderParityTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String H28 = "581c" + "aa".repeat(28);

  private static byte[] hex(String spaced) {
    return HEX.parseHex(spaced.replace(" ", ""));
  }

  /** Both entry points agree on {@code raw}: equal typed sets, or both refuse. */
  private static void assertParity(byte[] raw, String id) {
    WitnessSet typed;
    RuntimeException typedFailure = null;
    try {
      typed = DijkstraTx.typeWitnessSet(raw, LeiosPrototype.W42).orElseThrow();
    } catch (RuntimeException e) {
      typed = null;
      typedFailure = e;
    }
    WitnessSet split;
    RuntimeException splitFailure = null;
    try {
      split = DijkstraPhase2.Witnesses.of(raw, LeiosPrototype.W42).typed();
    } catch (RuntimeException e) {
      split = null;
      splitFailure = e;
    }
    if (typedFailure != null || splitFailure != null) {
      assertTrue(
          typedFailure != null && splitFailure != null,
          id
              + ": typeWitnessSet "
              + (typedFailure == null ? "succeeded" : "threw " + typedFailure.getMessage())
              + " but Witnesses.of "
              + (splitFailure == null ? "succeeded" : "threw " + splitFailure.getMessage()));
      return;
    }
    assertWitnessSetsEqual(typed, split, id);
  }

  /** Content-aware {@link WitnessSet} equality (records hold byte arrays by reference). */
  private static void assertWitnessSetsEqual(WitnessSet a, WitnessSet b, String id) {
    assertEquals(a.vkeyWitnesses().size(), b.vkeyWitnesses().size(), id + ": vkeys");
    for (int i = 0; i < a.vkeyWitnesses().size(); i++) {
      assertArrayEquals(a.vkeyWitnesses().get(i).vkey(), b.vkeyWitnesses().get(i).vkey(), id);
      assertArrayEquals(
          a.vkeyWitnesses().get(i).signature(), b.vkeyWitnesses().get(i).signature(), id);
    }
    assertEquals(
        a.bootstrapWitnessesPresent(), b.bootstrapWitnessesPresent(), id + ": key-2 presence");
    assertEquals(a.nativeScripts().size(), b.nativeScripts().size(), id + ": natives");
    for (int i = 0; i < a.nativeScripts().size(); i++) {
      assertArrayEquals(
          a.nativeScripts().get(i).scriptHash(), b.nativeScripts().get(i).scriptHash(), id);
      assertArrayEquals(
          a.nativeScripts().get(i).rawScript(), b.nativeScripts().get(i).rawScript(), id);
    }
    assertPlutusScriptsEqual(a.plutusV1Scripts(), b.plutusV1Scripts(), id + ": V1");
    assertPlutusScriptsEqual(a.plutusV2Scripts(), b.plutusV2Scripts(), id + ": V2");
    assertPlutusScriptsEqual(a.plutusV3Scripts(), b.plutusV3Scripts(), id + ": V3");
    assertEquals(a.plutusDatums().size(), b.plutusDatums().size(), id + ": datums");
    for (int i = 0; i < a.plutusDatums().size(); i++) {
      assertArrayEquals(a.plutusDatums().get(i), b.plutusDatums().get(i), id);
    }
    assertEquals(a.redeemers().size(), b.redeemers().size(), id + ": redeemers");
    for (int i = 0; i < a.redeemers().size(); i++) {
      WitnessSet.Redeemer x = a.redeemers().get(i);
      WitnessSet.Redeemer y = b.redeemers().get(i);
      assertEquals(x.tag(), y.tag(), id);
      assertEquals(x.index(), y.index(), id);
      assertEquals(x.exUnitsMem(), y.exUnitsMem(), id);
      assertEquals(x.exUnitsSteps(), y.exUnitsSteps(), id);
      assertArrayEquals(x.datum(), y.datum(), id);
      assertArrayEquals(x.redeemerCbor(), y.redeemerCbor(), id);
    }
  }

  private static void assertPlutusScriptsEqual(
      List<WitnessSet.PlutusScript> a, List<WitnessSet.PlutusScript> b, String id) {
    assertEquals(a.size(), b.size(), id);
    for (int i = 0; i < a.size(); i++) {
      assertEquals(a.get(i).language(), b.get(i).language(), id);
      assertArrayEquals(a.get(i).cbor(), b.get(i).cbor(), id);
    }
  }

  /** Every {@code .input.cbor} of a corpus rule, in walk order. */
  private static List<Path> corpusInputs(String rule) {
    Path ruleDir =
        Path.of(System.getProperty("cbor.dataset.root", ".cache/cbor-dataset"))
            .resolve("dataset")
            .resolve("dijkstra")
            .resolve(rule);
    if (!Files.isDirectory(ruleDir)) {
      throw new AssertionError(
          "CBOR dataset corpus not found at " + ruleDir + "; run `make cbor-dataset-fetch`");
    }
    try (var walk = Files.walk(ruleDir)) {
      return walk.filter(p -> p.getFileName().toString().endsWith(".input.cbor")).sorted().toList();
    } catch (java.io.IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] readAll(Path p) {
    try {
      return Files.readAllBytes(p);
    } catch (java.io.IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] wrapRedeemers(byte[] redeemers) {
    byte[] out = new byte[2 + redeemers.length];
    out[0] = (byte) 0xa1;
    out[1] = (byte) 0x05;
    System.arraycopy(redeemers, 0, out, 2, redeemers.length);
    return out;
  }

  /** (+) Every witness-set sample: one decoder, one verdict, equal sets. */
  @Tag("cbor-dataset")
  @Test
  void everyWitnessSetSampleAgrees() {
    List<Path> samples = corpusInputs("transaction_witness_set");
    assertTrue(!samples.isEmpty(), "the corpus holds transaction_witness_set samples");
    for (Path sample : samples) {
      assertParity(readAll(sample), "transaction_witness_set/" + sample.getFileName());
    }
  }

  /** (+) Every redeemers sample, wrapped as {@code {5: redeemers}}: one decoder, one verdict. */
  @Tag("cbor-dataset")
  @Test
  void everyRedeemerSampleAgrees() {
    List<Path> samples = corpusInputs("redeemers");
    assertTrue(!samples.isEmpty(), "the corpus holds redeemers samples");
    for (Path sample : samples) {
      assertParity(wrapRedeemers(readAll(sample)), "redeemers/" + sample.getFileName());
    }
  }

  /** (+) A tag-6 RequireGuard native script is typed by both entries. */
  @Test
  void validRequireGuardNativeScript() {
    byte[] raw = hex("a1 01 81 82 06 82 00 " + H28);
    assertParity(raw, "require-guard");
    WitnessSet typed = DijkstraTx.typeWitnessSet(raw, LeiosPrototype.W42).orElseThrow();
    assertEquals(1, typed.nativeScripts().size());
  }

  /** (+) A tag-6 GUARD redeemer is typed by both entries. */
  @Test
  void validGuardingRedeemer() {
    byte[] raw = hex("a1 05 a1 82 06 00 82 00 82 19 03e8 1a 000f4240");
    assertParity(raw, "guarding-redeemer");
    WitnessSet.Redeemer r =
        DijkstraTx.typeWitnessSet(raw, LeiosPrototype.W42).orElseThrow().redeemers().getFirst();
    assertEquals(WitnessSet.Redeemer.Tag.GUARD, r.tag());
    assertEquals(0, r.index());
    assertEquals(1_000, r.exUnitsMem());
    assertEquals(1_000_000, r.exUnitsSteps());
  }

  /** (+) A key-8 plutus_v4_script is typed by both entries (V4 beside the typed set). */
  @Test
  void validKey8PlutusV4Script() {
    byte[] raw = hex("a1 08 d90102 81 4101");
    assertParity(raw, "key-8");
    assertEquals(1, DijkstraPhase2.Witnesses.of(raw, LeiosPrototype.W42).plutusV4Scripts().size());
  }

  /** (+) A duplicate (tag, index) pointer keeps last-wins beside a GUARD redeemer. */
  @Test
  void duplicateRedeemerPointerKeepsLastWins() {
    byte[] raw =
        hex(
            "a1 05 a2 82 06 00 82 00 82 19 03e8 1a 000f4240"
                + " 82 06 00 82 01 82 19 07d0 1a 001e8480");
    assertParity(raw, "duplicate-pointer");
    List<WitnessSet.Redeemer> rs =
        DijkstraTx.typeWitnessSet(raw, LeiosPrototype.W42).orElseThrow().redeemers();
    assertEquals(1, rs.size());
    assertEquals(WitnessSet.Redeemer.Tag.GUARD, rs.get(0).tag());
    assertArrayEquals(hex("01"), rs.get(0).redeemerCbor());
    assertEquals(2_000, rs.get(0).exUnitsMem());
    assertEquals(2_000_000, rs.get(0).exUnitsSteps());
  }

  /** (+) A duplicate pointer keeps last-wins beside a key-8 witness. */
  @Test
  void duplicateRedeemerPointerKeepsLastWinsBesideKey8() {
    byte[] raw =
        hex("a2 05 a2 82 00 00 82 00 82 01 02 82 00 00 82 01 82 03 04" + " 08 d90102 81 4101");
    assertParity(raw, "duplicate-pointer-key-8");
    List<WitnessSet.Redeemer> rs =
        DijkstraTx.typeWitnessSet(raw, LeiosPrototype.W42).orElseThrow().redeemers();
    assertEquals(1, rs.size());
    assertEquals(WitnessSet.Redeemer.Tag.SPEND, rs.get(0).tag());
    assertEquals(3, rs.get(0).exUnitsMem());
    assertEquals(4, rs.get(0).exUnitsSteps());
  }

  /** (+) ExUnits of 2^63 - 1 are typed; 2^63 is refused by both entries. */
  @Test
  void exUnitsStayInt64() {
    byte[] max = hex("a1 05 a1 82 00 00 82 00 82 1b 7fffffffffffffff 00");
    assertParity(max, "exunits-max");
    assertEquals(
        Long.MAX_VALUE,
        DijkstraTx.typeWitnessSet(max, LeiosPrototype.W42)
            .orElseThrow()
            .redeemers()
            .getFirst()
            .exUnitsMem());
    byte[] over = hex("a1 05 a1 82 00 00 82 00 82 1b 8000000000000000 00");
    assertParity(over, "exunits-over");
    assertThrows(RuntimeException.class, () -> DijkstraTx.typeWitnessSet(over, LeiosPrototype.W42));
    assertThrows(
        RuntimeException.class, () -> DijkstraPhase2.Witnesses.of(over, LeiosPrototype.W42));
  }

  /** (-) A malformed bootstrap witness is refused by both entries. */
  @Test
  void malformedBootstrapWitnessIsRefused() {
    byte[] raw = hex("a1 02 81 83 5820" + "01".repeat(32) + " 5840" + "02".repeat(64) + " 00");
    assertParity(raw, "bootstrap-malformed");
    assertThrows(RuntimeException.class, () -> DijkstraTx.typeWitnessSet(raw, LeiosPrototype.W42));
    assertThrows(
        RuntimeException.class, () -> DijkstraPhase2.Witnesses.of(raw, LeiosPrototype.W42));
  }

  /** (-) A malformed Plutus V1 script is refused by both entries. */
  @Test
  void malformedPlutusV1ScriptIsRefused() {
    byte[] raw = hex("a1 03 81 00");
    assertParity(raw, "v1-malformed");
    assertThrows(RuntimeException.class, () -> DijkstraTx.typeWitnessSet(raw, LeiosPrototype.W42));
    assertThrows(
        RuntimeException.class, () -> DijkstraPhase2.Witnesses.of(raw, LeiosPrototype.W42));
  }

  /** (-) An unknown witness-map key 9 is refused by both entries. */
  @Test
  void unknownWitnessMapKeyIsRefused() {
    byte[] raw = hex("a1 09 00");
    assertParity(raw, "key-9");
    assertThrows(RuntimeException.class, () -> DijkstraTx.typeWitnessSet(raw, LeiosPrototype.W42));
    assertThrows(
        RuntimeException.class, () -> DijkstraPhase2.Witnesses.of(raw, LeiosPrototype.W42));
  }

  /** (-) A duplicate witness-map key is refused beside a tag-6 script and beside key 8. */
  @Test
  void duplicateWitnessMapKeyIsRefused() {
    byte[] dupNative = hex("a2 01 81 82 06 82 00 " + H28 + " 01 81 82 06 82 00 " + H28);
    assertParity(dupNative, "dup-key-1");
    assertThrows(
        RuntimeException.class, () -> DijkstraTx.typeWitnessSet(dupNative, LeiosPrototype.W42));
    byte[] dupKey8 = hex("a2 08 d90102 81 4101 08 d90102 81 4102");
    assertParity(dupKey8, "dup-key-8");
    assertThrows(
        RuntimeException.class, () -> DijkstraTx.typeWitnessSet(dupKey8, LeiosPrototype.W42));
  }
}
