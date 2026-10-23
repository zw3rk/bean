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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LF4, rc-2026w41 step 7c: the Dijkstra CDDL of rc-2026w41 is a second vendored file with its own
 * pin, and the w36 file keeps its pin ({@code reports/leios-w41-delta.md} §4.5, §7 row 7c).
 *
 * <p>The rc-2026w41 ledger is cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460}
 * (cardano-node {@code 715b8d2a} {@code cabal.project}). Its {@code
 * eras/dijkstra/impl/cddl/data/dijkstra.cddl} is vendored verbatim as {@code
 * golden/dijkstra-w41.cddl} and its {@code eras/dijkstra/impl/golden/tx.cbor} as {@code
 * golden/dijkstra-tx-w41.cbor}. The CDDL is the route for witness-set key 8 the bytes are checked
 * against: {@code ? 8 : nonempty_set<plutus_v4_script>} ({@code dijkstra.cddl:871} at {@code
 * 505fa722}), absent from the w36 file and from cardano-ledger {@code d93c6546} ({@code :847-856}).
 * The golden transaction is the encoder route: upstream's {@code Omit null (Key 8 $ encodePlutus
 * SPlutusV4)} ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:547} at {@code
 * 505fa722}) wrote key 8 in it, at the top level and in its sub-transaction.
 */
final class PinnedCddlW41DriftTest {

  /** {@code sha256sum eras/dijkstra/impl/cddl/data/dijkstra.cddl} at {@code 505fa722}. */
  private static final String UPSTREAM_W41_CDDL_SHA256 =
      "a34ac77a567eb41054e8ca756a66449e95919e4dbf339b5750b0d8a87807b3d1";

  /** {@code sha256sum eras/dijkstra/impl/golden/tx.cbor} at {@code 505fa722}. */
  private static final String UPSTREAM_W41_GOLDEN_TX_SHA256 =
      "0d0161f67a79e7270ef41bd3f0f7c28f33ba604238d083dc8e67e322f58df595";

  private static byte[] resource(String path) {
    try (var in = PinnedCddlW41DriftTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + path);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** (+) The vendored rc-2026w41 CDDL is the one pinned for W41, and it is upstream's file. */
  @Test
  void theVendoredW41CddlIsTheW41Pin() {
    byte[] cddl = resource("/golden/dijkstra-w41.cddl");
    assertEquals(UPSTREAM_W41_CDDL_SHA256, sha256(cddl), "the vendored file is upstream's");
    assertEquals(29_284, cddl.length);
    assertEquals(
        945, new String(cddl, StandardCharsets.UTF_8).split("\n", -1).length - 1, "945 lines");
    assertEquals(UPSTREAM_W41_CDDL_SHA256, PinnedCddl.W41_CDDL_SHA256);
    assertEquals(PinnedCddl.W41_CDDL_SHA256, PinnedCddl.cddlSha256(LeiosPrototype.W42));
    assertEquals("505fa72260632fca6df33e18e18719730bf9a460", PinnedCddl.commit(LeiosPrototype.W42));
    assertTrue(PinnedCddl.matchesCddl(cddl, LeiosPrototype.W42));
  }

  /** (−) Each generation's pin refuses the other generation's CDDL, and a drifted W41 file. */
  @Test
  void eachPinRefusesTheOtherGenerationsCddl() {
    byte[] w36 = resource("/golden/dijkstra.cddl");
    byte[] w41 = resource("/golden/dijkstra-w41.cddl");
    assertFalse(PinnedCddl.matchesCddl(w36, LeiosPrototype.W42), "w36 CDDL under the W41 pin");
    assertFalse(PinnedCddl.matchesCddl(w41, LeiosPrototype.W36), "W41 CDDL under the w36 pin");
    assertFalse(PinnedCddl.matchesCddl(w41, LeiosPrototype.NONE), "W41 CDDL under the w35 pin");
    assertFalse(PinnedCddl.matchesCddl(w41), "the one-argument form is the w36 pin");
    byte[] mutated = w41.clone();
    mutated[mutated.length / 2] ^= 0x01;
    assertFalse(PinnedCddl.matchesCddl(mutated, LeiosPrototype.W42), "drift is detected");
  }

  /** (+) W35 and W36 keep the pin they had, through both forms. */
  @Test
  void w35AndW36KeepTheirPin() {
    byte[] w36 = resource("/golden/dijkstra.cddl");
    for (LeiosPrototype p : List.of(LeiosPrototype.NONE, LeiosPrototype.W36)) {
      assertEquals(PinnedCddl.CDDL_SHA256, PinnedCddl.cddlSha256(p));
      assertEquals(PinnedCddl.GOLDEN_TX_SHA256, PinnedCddl.goldenTxSha256(p));
      assertEquals(PinnedCddl.COMMIT, PinnedCddl.commit(p));
      assertTrue(PinnedCddl.matchesCddl(w36, p));
    }
    assertTrue(PinnedCddl.matchesCddl(w36));
  }

  /** (+) The vendored rc-2026w41 golden transaction is pinned for W41. */
  @Test
  void theVendoredW41GoldenTxIsTheW41Pin() {
    byte[] tx = resource("/golden/dijkstra-tx-w41.cbor");
    assertEquals(UPSTREAM_W41_GOLDEN_TX_SHA256, sha256(tx), "the vendored file is upstream's");
    assertEquals(PinnedCddl.W41_GOLDEN_TX_SHA256, PinnedCddl.goldenTxSha256(LeiosPrototype.W42));
    assertEquals(sha256(tx), PinnedCddl.goldenTxSha256(LeiosPrototype.W42));
    assertNotEquals(PinnedCddl.GOLDEN_TX_SHA256, PinnedCddl.W41_GOLDEN_TX_SHA256);
  }

  /** The CDDL route: only the rc-2026w41 witness set has key 8, a non-empty set of byte strings. */
  @Test
  void onlyTheW41CddlHasWitnessKey8() {
    String w41 = new String(resource("/golden/dijkstra-w41.cddl"), StandardCharsets.UTF_8);
    String w36 = new String(resource("/golden/dijkstra.cddl"), StandardCharsets.UTF_8);
    String w41Rule = rule(w41, "transaction_witness_set =");
    String w36Rule = rule(w36, "transaction_witness_set =");
    assertTrue(w41Rule.contains("? 8 : nonempty_set<plutus_v4_script>"), w41Rule);
    assertTrue(w41Rule.contains("? 7 : nonempty_set<plutus_v3_script>"), w41Rule);
    assertFalse(w36Rule.contains("? 8"), w36Rule);
    assertTrue(w41.contains("\nplutus_v4_script = bytes\n"));
    assertTrue(w41.contains("\nnonempty_set<a0> = #6.258([+ a0])/ [+ a0]\n"));
  }

  /** The encoder route: upstream's rc-2026w41 golden carries key 8 at both levels. */
  @Test
  void theW41GoldenTxCarriesWitnessKey8AtBothLevels() {
    CborReader tx = reader(resource("/golden/dijkstra-tx-w41.cbor"));
    assertEquals(3, tx.readArrayHeader());
    byte[] body = CborSegments.bytes(tx.readRawItem());
    byte[] witnesses = CborSegments.bytes(tx.readRawItem());
    assertEquals(List.of(0L, 2L, 1L, 3L, 6L, 7L, 8L, 4L, 5L), keys(witnesses));
    CborReader b = reader(body);
    long n = b.readMapHeader();
    byte[] subWitnesses = null;
    for (long i = 0; i < n; i++) {
      long key = b.readUInt();
      if (key != 23) {
        b.skipValue();
        continue;
      }
      if (b.peekMajorType() == 6) {
        b.readTag();
      }
      assertEquals(1, b.readArrayHeader(), "one sub-transaction");
      assertEquals(3, b.readArrayHeader());
      b.skipValue(); // sub_transaction_body
      subWitnesses = CborSegments.bytes(b.readRawItem());
      b.skipValue(); // auxiliary_data / nil
    }
    assertEquals(List.of(0L, 2L, 1L, 3L, 6L, 7L, 8L, 4L, 5L), keys(subWitnesses));
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  private static List<Long> keys(byte[] map) {
    CborReader r = reader(map);
    long n = r.readMapHeader();
    List<Long> keys = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      keys.add(r.readUInt());
      r.skipValue();
    }
    return keys;
  }

  /** The text of a CDDL rule, from its name to the next blank line. */
  private static String rule(String cddl, String head) {
    int from = cddl.indexOf("\n" + head);
    assertTrue(from >= 0, head);
    int to = cddl.indexOf("\n\n", from + 1);
    return cddl.substring(from + 1, to < 0 ? cddl.length() : to);
  }
}
