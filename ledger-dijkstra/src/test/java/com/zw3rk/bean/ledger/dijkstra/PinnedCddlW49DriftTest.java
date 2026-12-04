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

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The rc-2026w49 Dijkstra CDDL is a third vendored file with its own pin: the Musashi respin
 * (cardano-ledger {@code cf400247eedcc2d442e89bbdd48ac3e79c977f66}, cardano-node {@code 2570ee81}
 * {@code cabal.project}) renamed {@code refInputsCostPerMultiAssetPolicy} to {@code
 * refInputsCostPerMultiAssetByte} (cardano-ledger #6290), froze {@code leios_certificate} to the
 * 2-element form, and carries the uncompressed 192-byte BLS keys (cardano-ledger #6304).
 *
 * <p>{@code eras/dijkstra/impl/cddl/data/dijkstra.cddl} at that commit is vendored verbatim as
 * {@code golden/dijkstra-w49.cddl}, {@code eras/dijkstra/impl/golden/tx.cbor} as {@code
 * golden/dijkstra-tx-w49.cbor}, and {@code config/dijkstra-genesis.json} at the pin as {@code
 * golden/dijkstra-genesis-w49.json}. The content assertions below pin what the W49 wire depends on:
 * the frozen certificate shape in the CDDL, and the renamed multi-asset cost key in the genesis
 * JSON.
 */
final class PinnedCddlW49DriftTest {

  /** {@code sha256sum eras/dijkstra/impl/cddl/data/dijkstra.cddl} at {@code cf400247}. */
  private static final String UPSTREAM_W49_CDDL_SHA256 =
      "2d143bcb6763aa6d7512e9102df769ab3fc1f11549e553f568bab31741867c78";

  /** {@code sha256sum eras/dijkstra/impl/golden/tx.cbor} at {@code cf400247}. */
  private static final String UPSTREAM_W49_GOLDEN_TX_SHA256 =
      "1c3b62fdcaa22f0d19f49773d26b9861a44a51b80bbd6c6b646323b79767d98f";

  /**
   * {@code sha256sum testnet/config/dijkstra-genesis.json} at ouroboros-leios {@code f29ddfb0e}
   * (the re-tagged rc-2026w49; blake2b-256 {@code cd9ee531...}, its {@code DijkstraGenesisHash}).
   * The earlier {@code b7e5a9447} document, sha256 {@code a7298d37...}, carried 251 PlutusV4 cost
   * model values; this one carries 369.
   */
  private static final String UPSTREAM_W49_GENESIS_SHA256 =
      "2418ce76a7262d60029cecf5bc7613b854dd1f52dec3968b88cf6c22797f2a89";

  private static byte[] resource(String path) {
    try (var in = PinnedCddlW49DriftTest.class.getResourceAsStream(path)) {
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

  /** (−) The W42 pins refuse the W49 CDDL, and the W49 pin refuses the W41 file and drift. */
  @Test
  void eachPinRefusesTheOtherGenerationsCddl() {
    byte[] w41 = resource("/golden/dijkstra-w41.cddl");
    byte[] w49 = resource("/golden/dijkstra-w49.cddl");
    assertFalse(PinnedCddl.matchesCddl(w49, LeiosPrototype.W42), "W49 CDDL under the W41 pin");
    assertFalse(PinnedCddl.matchesCddl(w41, LeiosPrototype.W49), "W41 CDDL under the W49 pin");
    assertFalse(PinnedCddl.matchesCddl(w49), "the one-argument form is the below-W42 pin");
    byte[] mutated = w49.clone();
    mutated[mutated.length / 2] ^= 0x01;
    assertFalse(PinnedCddl.matchesCddl(mutated, LeiosPrototype.W49), "drift is detected");
  }

  /** (+) The vendored rc-2026w49 golden transaction is pinned for W49. */
  @Test
  void theVendoredW49GoldenTxIsTheW49Pin() {
    byte[] tx = resource("/golden/dijkstra-tx-w49.cbor");
    assertEquals(UPSTREAM_W49_GOLDEN_TX_SHA256, sha256(tx), "the vendored file is upstream's");
    assertEquals(PinnedCddl.W49_GOLDEN_TX_SHA256, PinnedCddl.goldenTxSha256(LeiosPrototype.W49));
    assertEquals(sha256(tx), PinnedCddl.goldenTxSha256(LeiosPrototype.W49));
  }

  /**
   * The genesis route: the multi-asset reference-input cost key is renamed in the rc-2026w49
   * genesis document itself ({@code config/dijkstra-genesis.json} at the pin, vendored verbatim).
   * The transaction CDDL never named that key — the rename lives in the genesis JSON, which is what
   * {@code DijkstraGenesis} detection keys on.
   */
  @Test
  void onlyTheW49GenesisHasTheRenamedMultiAssetKey() {
    byte[] genesis = resource("/golden/dijkstra-genesis-w49.json");
    assertEquals(UPSTREAM_W49_GENESIS_SHA256, sha256(genesis), "the vendored file is upstream's");
    String json = new String(genesis, StandardCharsets.UTF_8);
    assertTrue(json.contains("\"refInputsCostPerMultiAssetByte\""), "renamed key present");
    assertFalse(json.contains("refInputsCostPerMultiAssetPolicy"), "old key gone");
  }

  /** The CDDL route: the certificate is the 2-element form with a 48-byte aggregate signature. */
  @Test
  void theW49CddlFreezesTheTwoElementCertificate() {
    String w49 = new String(resource("/golden/dijkstra-w49.cddl"), StandardCharsets.UTF_8);
    assertTrue(
        w49.contains("leios_certificate =\n  [ signers   : bytes .size (0 .. 8192)"),
        "2-element certificate with the bitfield cap");
    assertTrue(w49.contains("leios_signature = bytes .size 48"), "48-byte aggregate signature");
  }

  /** The CDDL route: pool keys are the uncompressed 192-byte BLS form (cardano-ledger #6304). */
  @Test
  void theW49CddlCarriesUncompressedBlsKeys() {
    String w49 = new String(resource("/golden/dijkstra-w49.cddl"), StandardCharsets.UTF_8);
    assertTrue(
        w49.contains("bls_pubkey : bytes .size 192"),
        "uncompressed BLS public key, got: "
            + w49.lines().filter(l -> l.contains("bls_pubkey")).toList());
  }

  /** (+) W49 pins resolve through every form; W42 keeps its own. */
  @Test
  void w49PinsResolveThroughEveryForm() {
    for (LeiosPrototype p : List.of(LeiosPrototype.W49)) {
      assertEquals(PinnedCddl.W49_CDDL_SHA256, PinnedCddl.cddlSha256(p));
      assertEquals(PinnedCddl.W49_GOLDEN_TX_SHA256, PinnedCddl.goldenTxSha256(p));
      assertEquals(PinnedCddl.W49_COMMIT, PinnedCddl.commit(p));
    }
    assertEquals(PinnedCddl.W41_CDDL_SHA256, PinnedCddl.cddlSha256(LeiosPrototype.W42));
  }
}
