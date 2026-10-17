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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step L1 (J4): under rc-2026w41 the items of witness-set key 8 are typed as PlutusV4
 * scripts, so each has the ledger's V4 script hash, {@code Blake2b-224(0x04 ‖ PlutusBinary)}.
 *
 * <p>The rule, cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460}: key 8 is {@code
 * alonzoPlutusScriptDecoder SPlutusV4} ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/
 * TxWits.hs:664, :748-769}), each item a {@code PlutusBinary} the Dijkstra era makes a {@code
 * DijkstraPlutusV4} script of ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
 * Scripts.hs:487-492}), hashed with {@code plutusLanguageTag _ = 0x04} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:586, :201-205}). Before rc-2026w41
 * key 8 is not a field (the pin {@code a8202cd7f3} and {@code d93c6546} {@code TxWits.hs:649-650},
 * the relays' {@code cardano-ledger-conway-1.22.1.0} {@code :652}), so nothing is typed. The V4
 * example script and its {@code ScriptHash} are upstream's ({@code
 * libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Plutus/Examples.hs:88-105}).
 */
final class DijkstraWitnessSetPlutusV4TypedTest {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code alwaysSucceedsNoDatum SPlutusV4}, hash {@code df3c2378…}. */
  private static final String ALWAYS_SUCCEEDS_V4 =
      "58590102003322232993370e90014800c880094a39900191000a4532600c00328009803800a500249285288993"
          + "19801a49035054350049a930dd54c9bac001914800c8a400645001006802400a6eb8c024004244440045742ae7"
          + "01";

  /** A CBOR byte string around {@code hex}. */
  private static String bstr(String hex) {
    int n = hex.length() / 2;
    return (n < 24
            ? String.format("%02x", 0x40 + n)
            : n < 256 ? String.format("58%02x", n) : String.format("59%04x", n))
        + hex;
  }

  /** {@code {8: #6.258([script, h'01'])}}. */
  private static byte[] witnessSet() {
    return HEX.parseHex("a1" + "08" + "d90102" + "82" + bstr(ALWAYS_SUCCEEDS_V4) + "4101");
  }

  /** (−) Under W41 the items of key 8 are V4 scripts with the V4 hash. */
  @Test
  void w41TypesKey8AsPlutusV4Scripts() {
    List<WitnessSet.PlutusScript> scripts =
        DijkstraWitnessSet.plutusV4Scripts(witnessSet(), LeiosPrototype.W42);
    assertEquals(2, scripts.size());
    WitnessSet.PlutusScript first = scripts.get(0);
    assertEquals(WitnessSet.PlutusScript.Language.V4, first.language());
    assertArrayEquals(HEX.parseHex(ALWAYS_SUCCEEDS_V4), first.cbor());
    assertEquals(
        "df3c23786bd8473dcf099b4b34b9d04944701b65d369a53052a2819c",
        HEX.formatHex(first.scriptHash()));
    assertArrayEquals(Blake2b.hash224(HEX.parseHex("04" + "01")), scripts.get(1).scriptHash());
  }

  /** (+) Before W41 key 8 is not a field: nothing is typed; no key 8: nothing either. */
  @Test
  void beforeW41OrWithoutKey8NothingIsTyped() {
    assertTrue(DijkstraWitnessSet.plutusV4Scripts(witnessSet(), LeiosPrototype.W36).isEmpty());
    assertTrue(DijkstraWitnessSet.plutusV4Scripts(witnessSet(), LeiosPrototype.NONE).isEmpty());
    assertTrue(
        DijkstraWitnessSet.plutusV4Scripts(HEX.parseHex("a10480"), LeiosPrototype.W42).isEmpty());
  }

  /** (−) The typing keeps key 8's refusals: an empty list, a script twice. */
  @Test
  void theTypingKeepsKey8sRefusals() {
    assertThrows(
        IllegalStateException.class,
        () -> DijkstraWitnessSet.plutusV4Scripts(HEX.parseHex("a10880"), LeiosPrototype.W42));
    assertThrows(
        IllegalStateException.class,
        () ->
            DijkstraWitnessSet.plutusV4Scripts(
                HEX.parseHex("a108824101" + "4101"), LeiosPrototype.W42));
  }

  /**
   * (+) Upstream's rc-2026w41 golden transaction ({@code dijkstra-tx-w41.cbor}): the top-level
   * witness set's key 8 types to V4 scripts, each hashed with prefix {@code 0x04} (checked by a
   * second route, Blake2b-224 over {@code 0x04 ‖ bytes}).
   */
  @Test
  void theUpstreamW41GoldenKey8IsTyped() throws IOException {
    byte[] tx;
    try (InputStream in =
        DijkstraWitnessSetPlutusV4TypedTest.class.getResourceAsStream(
            "/golden/dijkstra-tx-w41.cbor")) {
      tx = in.readAllBytes();
    }
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    r.skipValue(); // body
    byte[] witnessSet = CborSegments.bytes(r.readRawItem());
    List<WitnessSet.PlutusScript> scripts =
        DijkstraWitnessSet.plutusV4Scripts(witnessSet, LeiosPrototype.W42);
    assertFalse(scripts.isEmpty(), "the golden top-level witness set carries key 8");
    for (WitnessSet.PlutusScript s : scripts) {
      byte[] tagged = new byte[s.cbor().length + 1];
      tagged[0] = 0x04;
      System.arraycopy(s.cbor(), 0, tagged, 1, s.cbor().length);
      assertEquals(WitnessSet.PlutusScript.Language.V4, s.language());
      assertArrayEquals(Blake2b.hash224(tagged), s.scriptHash());
    }
  }
}
