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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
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
 * rc-2026w49 step: the Dijkstra CDDL of rc-2026w49 (leios-main) is a third vendored file with its
 * own pin; the w36 and w41 files keep theirs.
 *
 * <p>The rc-2026w49 ledger is cardano-ledger {@code cf400247eedcc2d442e89bbdd48ac3e79c977f66}
 * (cardano-node leios-main {@code cabal.project}: ledger leios-main). Its {@code
 * eras/dijkstra/impl/cddl/data/dijkstra.cddl} is vendored verbatim as {@code
 * golden/dijkstra-w49.cddl} and its {@code eras/dijkstra/impl/golden/tx.cbor} as {@code
 * golden/dijkstra-tx-w49.cbor}. The CDDL keeps witness-set key 8 ({@code ? 8 :
 * nonempty_set<plutus_v4_script>}, {@code dijkstra.cddl:876} at {@code cf400247}); the golden
 * transaction carries key 8 in its witness set and a key-23 sub-transaction in its body.
 */
final class PinnedCddlW49GoldenShapeTest {

  /** {@code sha256sum eras/dijkstra/impl/cddl/data/dijkstra.cddl} at {@code cf400247}. */
  private static final String UPSTREAM_W49_CDDL_SHA256 =
      "2d143bcb6763aa6d7512e9102df769ab3fc1f11549e553f568bab31741867c78";

  /** {@code sha256sum eras/dijkstra/impl/golden/tx.cbor} at {@code cf400247}. */
  private static final String UPSTREAM_W49_GOLDEN_TX_SHA256 =
      "1c3b62fdcaa22f0d19f49773d26b9861a44a51b80bbd6c6b646323b79767d98f";

  private static byte[] resource(String path) {
    try (var in = PinnedCddlW49GoldenShapeTest.class.getResourceAsStream(path)) {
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

  /** (+) The vendored rc-2026w49 CDDL is the one pinned for W49, and it is upstream's file. */
  @Test
  void theVendoredW49CddlIsTheW49Pin() {
    byte[] cddl = resource("/golden/dijkstra-w49.cddl");
    assertEquals(UPSTREAM_W49_CDDL_SHA256, sha256(cddl), "the vendored file is upstream's");
    assertEquals(29_721, cddl.length);
    assertEquals(
        954, new String(cddl, StandardCharsets.UTF_8).split("\n", -1).length - 1, "954 lines");
    assertEquals(UPSTREAM_W49_CDDL_SHA256, PinnedCddl.W49_CDDL_SHA256);
    assertEquals(PinnedCddl.W49_CDDL_SHA256, PinnedCddl.cddlSha256(LeiosPrototype.W49));
    assertEquals("7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f", PinnedCddl.commit(LeiosPrototype.W49));
    assertTrue(PinnedCddl.matchesCddl(cddl, LeiosPrototype.W49));
  }

  /** (−) Each generation's pin refuses the other generations' CDDL, and a drifted W49 file. */
  @Test
  void eachPinRefusesTheOtherGenerationsCddl() {
    byte[] w36 = resource("/golden/dijkstra.cddl");
    byte[] w41 = resource("/golden/dijkstra-w41.cddl");
    byte[] w49 = resource("/golden/dijkstra-w49.cddl");
    assertFalse(PinnedCddl.matchesCddl(w49, LeiosPrototype.W42), "W49 CDDL under the W41 pin");
    assertFalse(PinnedCddl.matchesCddl(w49, LeiosPrototype.NONE), "W49 CDDL under the w36 pin");
    assertFalse(PinnedCddl.matchesCddl(w41, LeiosPrototype.W49), "W41 CDDL under the W49 pin");
    assertFalse(PinnedCddl.matchesCddl(w36, LeiosPrototype.W49), "w36 CDDL under the W49 pin");
    byte[] mutated = w49.clone();
    mutated[mutated.length / 2] ^= 0x01;
    assertFalse(PinnedCddl.matchesCddl(mutated, LeiosPrototype.W49), "drift is detected");
  }

  /** (+) W42 keeps the W41 pin while W49 moves to its own. */
  @Test
  void w42KeepsItsPinWhileW49Moves() {
    byte[] w41 = resource("/golden/dijkstra-w41.cddl");
    assertEquals(PinnedCddl.W41_CDDL_SHA256, PinnedCddl.cddlSha256(LeiosPrototype.W42));
    assertTrue(PinnedCddl.matchesCddl(w41, LeiosPrototype.W42));
    assertFalse(PinnedCddl.matchesCddl(w41, LeiosPrototype.W49));
  }

  /** (+) The vendored rc-2026w49 golden transaction is pinned for W49. */
  @Test
  void theVendoredW49GoldenTxIsTheW49Pin() {
    byte[] tx = resource("/golden/dijkstra-tx-w49.cbor");
    assertEquals(UPSTREAM_W49_GOLDEN_TX_SHA256, sha256(tx), "the vendored file is upstream's");
    assertEquals(PinnedCddl.W49_GOLDEN_TX_SHA256, PinnedCddl.goldenTxSha256(LeiosPrototype.W49));
    assertEquals(sha256(tx), PinnedCddl.goldenTxSha256(LeiosPrototype.W49));
  }

  /** The CDDL route: the rc-2026w49 witness set keeps key 8, a non-empty set of byte strings. */
  @Test
  void theW49CddlHasWitnessKey8() {
    String w49 = new String(resource("/golden/dijkstra-w49.cddl"), StandardCharsets.UTF_8);
    String w49Rule = rule(w49, "transaction_witness_set =");
    assertTrue(w49Rule.contains("? 8 : nonempty_set<plutus_v4_script>"), w49Rule);
    assertTrue(w49Rule.contains("? 7 : nonempty_set<plutus_v3_script>"), w49Rule);
    assertTrue(w49.contains("\nplutus_v4_script = bytes\n"));
  }

  /** The encoder route: upstream's rc-2026w49 golden carries witness key 8 and a key-23 body. */
  @Test
  void theW49GoldenTxCarriesWitnessKey8AndSubTransactions() {
    CborReader tx = reader(resource("/golden/dijkstra-tx-w49.cbor"));
    assertEquals(3, tx.readArrayHeader());
    // The body is a direct map (not a byte-wrapped one): collect its keys, expecting the
    // leios sub-transaction key 23.
    long bodyFields = tx.readMapHeader();
    boolean hasSubTransactions = false;
    for (long i = 0; i < bodyFields; i++) {
      if (tx.readUInt() == 23) {
        hasSubTransactions = true;
      }
      tx.skipValue();
    }
    assertTrue(hasSubTransactions, "the body carries key 23 (sub-transactions)");
    assertEquals(
        List.of(0L, 2L, 1L, 3L, 6L, 7L, 8L, 4L, 5L), keysOfMap(tx), "witness keys incl. key 8");
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** The keys of the map the reader sits at, in order. */
  private static List<Long> keysOfMap(CborReader r) {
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
