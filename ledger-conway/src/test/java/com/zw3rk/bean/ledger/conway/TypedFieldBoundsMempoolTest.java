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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.tx;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.ADDR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.text;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Mempool admission and the forge input. A signed transaction whose only defect is a field outside
 * the size or range its Haskell type admits is rejected as malformed on a Conway tip and on a
 * Dijkstra tip, and the forge has nothing to splice; its in-range twin is admitted. The defects: a
 * legacy-output datum hash of 14 bytes ({@code Babbage/TxOut.hs:559-582}), a relay port of 65536
 * ({@code BaseTypes.hs:700-702}) and a relay DNS name of 129 bytes ({@code BaseTypes.hs:692-698}).
 * Hand-built; mirrors {@code conway:transaction_output/invalid-zap-1/00075-6c8d630f616ef166} and
 * {@code conway:relay/invalid-zap-2/00053-72b69e4f40710051}.
 */
final class TypedFieldBoundsMempoolTest {

  private static final byte[] H32 = filled(32, 0x20);
  private static final byte[] SECRET = filled(32, 0x42);
  private static final long INPUT_COIN = 10_000_000;
  private static final long FEE = 1_000_000;

  /** A spend of one input into one legacy output {@code [addr, coin, datum_hash]}. */
  private static byte[] legacyOutputBody(byte[] datumHash) {
    return cat(
        hex("a30081"),
        hex("82"),
        bstr(H32),
        hex("00"),
        hex("0181"),
        hex("83"),
        bstr(ADDR),
        uint(INPUT_COIN - FEE),
        datumHash,
        hex("02"),
        uint(FEE));
  }

  /** A spend that also carries a pool registration certificate (key 4) with the given relay. */
  private static byte[] poolRegistrationBody(byte[] relay) {
    byte[] cert =
        ConwayCborDatasetWrappers.list1(TailFieldFixtures.poolRegistration(relay, hex("f6")));
    return cat(
        hex("a40081"),
        hex("82"),
        bstr(H32),
        hex("00"),
        hex("0180"),
        hex("02"),
        uint(FEE),
        hex("04"),
        cert);
  }

  private static byte[] signedWitnessSet(byte[] body) {
    byte[] vkey = Ed25519.derivePublicKey(SECRET);
    byte[] signature = Ed25519.sign(SECRET, Blake2b.hash256(body));
    return cat(hex("a1008182"), bstr(vkey), bstr(signature));
  }

  private static byte[] signed(byte[] body, boolean dijkstraTip) {
    return dijkstraTip
        ? cat(hex("83"), body, signedWitnessSet(body), hex("f6"))
        : tx(body, signedWitnessSet(body), hex("f6"));
  }

  private static Mempool mempool(boolean dijkstraTip) {
    Transaction.Input input = new Transaction.Input(H32, 0);
    byte[] keyHash = Blake2b.hash224(Ed25519.derivePublicKey(SECRET));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, new UtxoEntry(INPUT_COIN, Credential.keyHash(keyHash), MultiAsset.EMPTY));
    Mempool mempool = new Mempool(utxo, new ProtocolParams(44, 155_381), 1, 1 << 20);
    if (dijkstraTip) {
      mempool.setDijkstraTip(() -> true);
      assertEquals(12, mempool.protocolMajor());
    }
    assertTrue(mempool.isFullValidationEnabled(), "a ledger-backed, forge-safe mempool");
    return mempool;
  }

  @Test
  void aLegacyOutputWithAShortDatumHashIsRejectedAsMalformed() {
    for (boolean dijkstraTip : new boolean[] {false, true}) {
      assertInstanceOf(
          Mempool.Accepted.class,
          mempool(dijkstraTip).admit(signed(legacyOutputBody(h(32)), dijkstraTip)),
          "control, dijkstra tip " + dijkstraTip);
      Mempool mempool = mempool(dijkstraTip);
      Mempool.Rejected rejected =
          assertInstanceOf(
              Mempool.Rejected.class,
              mempool.admit(signed(legacyOutputBody(h(14)), dijkstraTip)),
              "dijkstra tip " + dijkstraTip);
      assertTrue(rejected.reason().startsWith("malformed transaction"), rejected.reason());
      assertTrue(mempool.bodyTxs().isEmpty(), "nothing for the forge to splice");
    }
  }

  @Test
  void aPoolRegistrationWithAnOutOfRangeRelayIsRejectedAsMalformed() {
    byte[][] bad = {
      cat(hex("8301"), uint(65536), text(9)), // port
      cat(hex("8202"), text(129)), // DnsName
      cat(hex("8400"), uint(3001), h(16), hex("f6")), // IPv4 of 16 bytes
    };
    for (boolean dijkstraTip : new boolean[] {false, true}) {
      for (byte[] relay : bad) {
        Mempool mempool = mempool(dijkstraTip);
        Mempool.Rejected rejected =
            assertInstanceOf(
                Mempool.Rejected.class,
                mempool.admit(signed(poolRegistrationBody(relay), dijkstraTip)),
                "dijkstra tip " + dijkstraTip);
        assertTrue(rejected.reason().startsWith("malformed transaction"), rejected.reason());
        assertTrue(mempool.bodyTxs().isEmpty(), "nothing for the forge to splice");
      }
    }
  }
}
