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

import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.NIL;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.arr;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.concat;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.fill;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.parameterChange;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.proposalProcedure;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.txWithBody;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The {@code protocol_param_update} of a parameter-change proposal is typed at decoder version 12
 * ({@code Core/PParams.hs:264-300} at {@code d93c6546}): the Dijkstra key set {@code 0-11, 16-48},
 * ratio terms a {@code Word64}. A malformed update is refused on the Dijkstra wire decoder, by a
 * mempool on a Dijkstra tip and in a non-segregated block body (a block refusal, not containment).
 * Hand-built; each malformed update names the dataset sample whose mutation kind it mirrors.
 */
final class DijkstraParamUpdateGateTest {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static Map<String, byte[]> malformed() {
    Map<String, byte[]> m = new LinkedHashMap<>();
    // dijkstra:gov_action/invalid-zap-1/00027-d9df41e34c7716db
    m.put("key 5 = -1", hex("a10520"));
    m.put("key 4 = 65536 (Word16)", hex("a1041a00010000"));
    // dijkstra:gov_action/invalid-zap-1/00003-da93e5de44026a52
    m.put("key 9 without tag 30", hex("a109820102"));
    // dijkstra:protocol_param_update/invalid-zap-1/00012-46151084e7d2498a
    m.put("key 9 = -1/2 (terms are Word64 from 12)", hex("a109d81e822002"));
    // dijkstra:gov_action/invalid-zap-1/00013-c72bcc08ebc7484c
    m.put("key 9 with a bignum term (legal below 12)", hex("a109d81e82c2410102"));
    // dijkstra:cost_models/invalid-zap-1/00001-ad2b9a2724d90180
    m.put("key 18 language 256", hex("a112a119010080"));
    // dijkstra:cost_models/invalid-zap-1/00003-65f62dc9ca1ba98a
    m.put("key 18 language -1", hex("a112a12080"));
    m.put("key 36 = 0 (NonZero)", hex("a1182400"));
    m.put("key 37 = 0/1 (positive interval)", hex("a11825d81e820001"));
    m.put("key 49", hex("a1183101"));
    m.put("key 12", hex("a10cd81e820102"));
    return m;
  }

  /** {@code {2: 90112, 10: 3/1000, 36: 1, 38: null}}: a key of the Dijkstra set included. */
  private static final byte[] GOOD_UPDATE =
      hex("a4 02 1a00016000 0a d81e82031903e8 1824 01 1826 f6");

  private static byte[] txWithUpdate(byte[] update) {
    return txWithBody(bodyWith(20, arr(proposalProcedure(parameterChange(update)))));
  }

  @Test
  void theDijkstraWireDecoderRefusesAMalformedUpdateBelowW42() {
    for (LeiosPrototype prototype : List.of(LeiosPrototype.NONE)) {
      Governance.GovAction.ParameterChange held =
          assertInstanceOf(
              Governance.GovAction.ParameterChange.class,
              DijkstraTx.decodeTransaction(txWithUpdate(GOOD_UPDATE), prototype)
                  .body()
                  .conway()
                  .governanceProposals()
                  .get(0)
                  .action());
      assertArrayEquals(GOOD_UPDATE, held.protocolParamUpdate());
      for (Map.Entry<String, byte[]> bad : malformed().entrySet()) {
        assertThrows(
            CborException.class,
            () -> DijkstraTx.decodeTransaction(txWithUpdate(bad.getValue()), prototype),
            prototype + " " + bad.getKey());
      }
    }
  }

  @Test
  void aNonSegregatedBlockBodyWithAMalformedUpdateIsRefused() {
    for (Map.Entry<String, byte[]> bad : malformed().entrySet()) {
      assertThrows(
          CborException.class,
          () -> ConwayBlockBody.decodeNonSegregated(blockBody(bad.getValue()), 12),
          bad.getKey());
    }
    ConwayBlockBody ok = ConwayBlockBody.decodeNonSegregated(blockBody(GOOD_UPDATE), 12);
    assertTrue(ok.transactions().get(0).decoded());
    assertEquals(1, ok.transactions().get(0).tx().governanceProposals().size());
  }

  private static byte[] blockBody(byte[] update) {
    byte[] body = bodyWith(20, arr(proposalProcedure(parameterChange(update))));
    return arr(arr(arr(body, hex("a0"), NIL, hex("f5"))), NIL, NIL);
  }

  // ---- a mempool on a Dijkstra tip --------------------------------------------------------------

  private static final byte[] SECRET = fill(32, 0x42);
  private static final byte[] KEY_HASH = Blake2b.hash224(Ed25519.derivePublicKey(SECRET));
  private static final byte[] IN = fill(32, 0x20);
  private static final long DEPOSIT = 100_000_000_000L;
  private static final long FEE = 1_000_000;
  private static final long CHANGE = 5_000_000;

  private static byte[] signedTx(byte[] update) {
    byte[] proposal =
        arr(
            new com.zw3rk.bean.cbor.CborWriter().writeUInt(DEPOSIT).toByteArray(),
            bstr(concat(hex("e0"), KEY_HASH)),
            parameterChange(update),
            arr(hex("60"), bstr(fill(32, 0x0a))));
    byte[] body =
        concat(
            hex("a40081"),
            arr(bstr(IN), uint(0)),
            hex("0181a200"),
            bstr(concat(hex("60"), KEY_HASH)),
            hex("01"),
            uint(CHANGE),
            hex("02"),
            uint(FEE),
            hex("1481"),
            proposal);
    byte[] wits =
        concat(
            hex("a1008182"),
            bstr(Ed25519.derivePublicKey(SECRET)),
            bstr(Ed25519.sign(SECRET, Blake2b.hash256(body))));
    return concat(hex("84"), body, wits, hex("f5f6"));
  }

  private static Mempool dijkstraTipMempool() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(IN, 0),
        new UtxoEntry(DEPOSIT + FEE + CHANGE, Credential.keyHash(KEY_HASH), MultiAsset.EMPTY));
    Mempool mempool =
        new Mempool(
            utxo,
            new ProtocolParams(
                44, 155_381, 2_000_000, 500_000_000, 16_384, 0, Ratio.ZERO, 0, 0, 0, 0, 0, DEPOSIT),
            0,
            1 << 20);
    CertState registered =
        CertState.EMPTY.registerStakeKey(Credential.keyHash(KEY_HASH), 2_000_000);
    mempool.setCertStateSource((credentials, pools) -> registered);
    mempool.requireCertState();
    mempool.setGovStateSource(() -> GovState.EMPTY);
    mempool.requireGovState();
    // The enacted roots, as production wires them (GovernanceBoot.wireEnactedGovView): an
    // admission validator refuses a proposal whose parent it cannot place without them.
    mempool.setEnactedGovViewSource(
        () ->
            new com.zw3rk.bean.ledger.conway.LedgerValidator.EnactedGovView(
                com.zw3rk.bean.ledger.conway.GovStateChecks.PrevRoots.GENESIS, null));
    mempool.setDijkstraTip(() -> true);
    assertEquals(12, mempool.protocolMajor(), "a Dijkstra tip decodes at major 12");
    return mempool;
  }

  @Test
  void aMempoolOnADijkstraTipRejectsAMalformedUpdateAndAdmitsTheWellFormedOne() {
    assertInstanceOf(Mempool.Accepted.class, dijkstraTipMempool().admit(signedTx(GOOD_UPDATE)));
    for (Map.Entry<String, byte[]> bad : malformed().entrySet()) {
      assertInstanceOf(
          Mempool.Rejected.class,
          dijkstraTipMempool().admit(signedTx(bad.getValue())),
          bad.getKey());
    }
  }
}
