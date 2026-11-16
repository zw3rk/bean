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

import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.subTransactionBody;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.tx3;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkey;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkeyWitnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.HashMap;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * F7 / T12 — the <b>wiring pin</b> for the {@code AdmissionRules} seam on the Dijkstra hierarchy
 * path: {@code requireLevelAdmissionRules} must reach {@code requireOutputRules} at <em>every</em>
 * level and {@code requireTransactionCaps} at the top level.
 *
 * <p>This is all that is left to check on this side. The five rules the hierarchy path used to
 * <em>mirror</em> — min-UTxO, value size, network, body network id, collateral-input count — are
 * now Conway's own methods, reached through the seam, so there is no second implementation to
 * disagree with and no per-rule agreement left to assert. Their membership in the seam is pinned
 * one module down by {@code AdmissionRulesSeamTest}; what remains here is whether this path calls
 * the seam at all, for which level. Together those two pins replace the 494-line {@code
 * Phase1RuleMirrorAgreementTest}, whose only job was policing the copies.
 *
 * <p>Sibling coverage this file deliberately does not repeat: {@code
 * Regression_dijkstra_subtx_path_runs_utxo_rules} pins the output rules reaching the parent and the
 * sub levels via min-UTxO / wrong-network, and {@code Regression_dry6_wrong_network_withdrawal}
 * pins the withdrawal half at the parent.
 */
final class AdmissionSeamWiringTest {

  /**
   * min-fee and max-size off; {@code coinsPerUtxoByte = 5000} (min-UTxO 995_000 for the 39-byte
   * fixture output), {@code maxValSize = 5}, {@code maxCollateralInputs = 2}.
   */
  private static final ProtocolParams PP =
      new ProtocolParams(0, 0, 0, 0, 0, 5_000, Ratio.ZERO, 0, 5, 2, 0, 0);

  private static final int NETWORK = 0; // testnet

  /** A 5-byte-canonical coin, comfortably above min-UTxO. */
  private static final long COIN = 2_000_000;

  private static final byte[] PARENT_IN = filled(32, 0xA1);
  private static final byte[] SUB_IN = filled(32, 0xB2);
  private static final byte[] ADDRESS = address(NETWORK);

  // ---- requireTransactionCaps reaches the parent of a hierarchy ------------------------------

  @Test
  void topLevelCapsReachTheParentOfAHierarchy() {
    // 3 collateral inputs against maxCollateralInputs = 2. Before the seam this was the mirrored
    // requireCollateralInputs; it is now Conway's own, and the only thing that can break is the
    // call. The sub level has no subject to check — a sub_transaction_body grammar-refuses
    // collateral (Regression_sub_tx_forbidden_keys_by_presence).
    byte[] sub = wrap(subTransactionBody(SUB_IN, 0, ADDRESS, COIN));
    byte[] tx = wrap(parentBody(ADDRESS, COIN, 3, List.of(sub)));

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator().validate(DijkstraTx.decodeTransaction(tx)),
            "the top-level caps must not switch off when body key 23 is attached");
    assertTrue(
        rejected.getMessage().contains("too many collateral inputs"),
        "expected TooManyCollateralInputs through the seam, was: " + rejected.getMessage());
  }

  @Test
  void aParentAtTheCollateralCapStillPasses() {
    byte[] sub = wrap(subTransactionBody(SUB_IN, 0, ADDRESS, COIN));
    byte[] tx = wrap(parentBody(ADDRESS, COIN, 2, List.of(sub)));

    assertDoesNotThrow(
        () -> validator().validate(DijkstraTx.decodeTransaction(tx)),
        "exactly maxCollateralInputs is legal — the cap must not over-reject");
  }

  // ---- requireOutputRules reaches a SUB level, with the members the mirror never had ----------

  @Test
  void aMalformedSubLevelAddressIsRefusedExactlyAsASingleLevelOne() {
    // A pointer address whose slot is wider than 32 bits: the network nibble is right, the shape is
    // not (decodePtr, Address.hs at a8202cd7f3, bounds it from decoder version 9). It was the
    // structural address rule's vector (Conway's admission set has rejected it since DEF-03 / W-2;
    // the mirror never carried it, so it was admissible at a hierarchy level while the identical
    // single-level transaction was rejected). F4 (owner decision 2026-11-16) moves that verdict
    // into the output decoder: a Dijkstra output's address is decoded as upstream decodes it at
    // version 12, so no Shelley address the rule refuses gets past the decode any more, at either
    // level. What stays pinned here is the equality the old test was for: the sub level refuses
    // it exactly as the single level does. The seam's other output rules reaching a sub level are
    // pinned by Regression_dijkstra_subtx_path_runs_utxo_rules (min-UTxO / wrong network).
    byte[] malformed = Arrays.copyOf(ADDRESS, 29 + 7);
    malformed[0] = (byte) (0x40 | (ADDRESS[0] & 0x0f));
    System.arraycopy(
        new byte[] {(byte) 0x90, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0, 0, 0}, 0, malformed, 29, 7);
    byte[] sub = wrap(subTransactionBody(SUB_IN, 0, malformed, COIN));
    byte[] hierarchy = wrap(parentBody(ADDRESS, COIN, 0, List.of(sub)));
    byte[] singleLevel = wrap(parentBody(malformed, COIN, 0, List.of()));

    for (byte[] tx : List.of(hierarchy, singleLevel)) {
      RuntimeException rejected =
          assertThrows(
              RuntimeException.class,
              () -> validator().validate(DijkstraTx.decodeTransaction(tx)),
              "a malformed output address must be rejected at the sub level as at the top level");
      assertTrue(
          String.valueOf(rejected.getMessage()).contains("does not decode"),
          "expected the output decoder's address refusal, was: " + rejected);
    }
  }

  // ---- (+) the well-formed hierarchy is untouched --------------------------------------------

  @Test
  void aConformingHierarchyStillPasses() {
    byte[] sub = wrap(subTransactionBody(SUB_IN, 0, ADDRESS, COIN));
    byte[] tx = wrap(parentBody(ADDRESS, COIN, 0, List.of(sub)));

    assertDoesNotThrow(
        () -> validator().validate(DijkstraTx.decodeTransaction(tx)),
        "collapsing the mirror into the seam must cost no well-formed hierarchy");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** A view holding the parent input, the sub input and three possible collateral inputs. */
  private static DijkstraLedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(PARENT_IN, 0), entry());
    utxo.put(new Transaction.Input(SUB_IN, 0), entry());
    for (int i = 0; i < 3; i++) {
      utxo.put(new Transaction.Input(collateralIn(i), 0), entry());
    }
    return new DijkstraLedgerValidator(DijkstraTestWire.viewOf(utxo), PP, NETWORK);
  }

  private static UtxoEntry entry() {
    return new UtxoEntry(COIN, payCred(), MultiAsset.EMPTY);
  }

  private static byte[] collateralIn(int i) {
    return filled(32, 0xC0 + i);
  }

  /** Wrap a raw body into a self-witnessed 3-element transaction / sub-transaction. */
  private static byte[] wrap(byte[] rawBody) {
    return tx3(rawBody, vkeyWitnessSet(vkey(), Blake2b.hash256(rawBody)));
  }

  /**
   * A parent body {0: inputs, 1: outputs, 2: fee 0[, 13: collateral][, 23: sub_transactions]} —
   * fee 0 keeps aggregate conservation trivial (each level's input coin == its output coin).
   */
  private static byte[] parentBody(
      byte[] outAddr, long coin, int collateralCount, List<byte[]> subs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader((collateralCount > 0 ? 5 : 4) - (subs.isEmpty() ? 1 : 0))
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(PARENT_IN)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(outAddr)
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0);
    if (collateralCount > 0) {
      w.writeUInt(13).writeTag(258).writeArrayHeader(collateralCount);
      for (int i = 0; i < collateralCount; i++) {
        w.writeArrayHeader(2).writeBytes(collateralIn(i)).writeUInt(0);
      }
    }
    if (!subs.isEmpty()) { // no subs: a single-level body, key 23 absent
      w.writeUInt(23).writeTag(258).writeArrayHeader(subs.size());
      for (byte[] sub : subs) {
        w.writeEncoded(sub);
      }
    }
    return w.toByteArray();
  }

  /** A 29-byte CIP-19 enterprise payment address on the given network. */
  private static byte[] address(int networkId) {
    byte[] a = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    a[0] = (byte) (0x60 | (networkId & 0x0F));
    return a;
  }
}
