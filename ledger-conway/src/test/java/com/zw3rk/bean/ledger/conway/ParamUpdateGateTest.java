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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The {@code protocol_param_update} of a parameter-change proposal is typed on every transaction
 * and block path ({@code DecCBOR (PParamsUpdate era)}, {@code Core/PParams.hs:262-298} at {@code
 * a8202cd7f3}), so a malformed update is refused as a transaction (the mempool rejects it) and a
 * block holding one is refused as a block (not adopted with the transaction left undecoded). The
 * well-formed twin of every fixture is admitted and decoded. Hand-built; each malformed update
 * names the dataset sample whose mutation kind it mirrors.
 */
final class ParamUpdateGateTest {

  private static final int MAINNET_MAJOR = 11;
  private static final byte[] SECRET = filled(32, 0x42);
  private static final byte[] KEY_HASH = Blake2b.hash224(Ed25519.derivePublicKey(SECRET));
  private static final byte[] H32 = filled(32, 0x20);
  private static final long DEPOSIT = 100_000_000_000L;
  private static final long FEE = 1_000_000;
  private static final long CHANGE = 5_000_000;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  private static byte[] bstr(byte[] payload) {
    return new CborWriter().writeBytes(payload).toByteArray();
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  /** The updates upstream refuses at decoder version 9, one per mutation kind of the corpus. */
  private static Map<String, byte[]> malformed() {
    Map<String, byte[]> m = new LinkedHashMap<>();
    // conway:protocol_param_update/invalid-zap-2/00069-cdccd99e8cd095ba
    m.put("key 5 is a text string", hex("a1056161"));
    // conway:protocol_param_update/invalid-zap-2/00079-3451817f7fff6d82
    m.put("key 4 = 65536 (Word16)", hex("a1041a00010000"));
    // conway:protocol_param_update/invalid-zap-1/00079-fb53c9134cf5e6ff
    m.put("key 9 without tag 30", hex("a109820102"));
    // conway:protocol_param_update/invalid-zap-2/00032-7c8364ad241936d3
    m.put("key 9 with a zero denominator", hex("a109d81e820100"));
    // dijkstra:cost_models/invalid-zap-1/00001-ad2b9a2724d90180
    m.put("key 18 language 256", hex("a112a119010080"));
    m.put("key 10 = 3/2 (unit interval)", hex("a10ad81e820302"));
    m.put("key 12 (not a Conway parameter)", hex("a10cd81e820102"));
    m.put("key 2 twice", hex("a2021901000219" + "0200"));
    m.put("key 20 = [2^63, 1]", hex("a114821b800000000000000001"));
    m.put("the update is the uint 0", hex("00"));
    return m;
  }

  /** {@code {2: 90112, 10: #6.30([3, 1000])}}. */
  private static final byte[] GOOD_UPDATE = hex("a2021a000160000ad81e82031903e8");

  private static byte[] proposalBody(long deposit, byte[] update) {
    return cat(
        hex("a40081"),
        hex("82"),
        bstr(H32),
        hex("00"),
        hex("0181a200"),
        bstr(cat(hex("61"), KEY_HASH)),
        hex("01"),
        uint(CHANGE),
        hex("02"),
        uint(FEE),
        hex("1481"),
        hex("84"),
        uint(deposit),
        bstr(cat(hex("e1"), KEY_HASH)),
        cat(hex("8400f6"), update, hex("f6")),
        cat(hex("8260"), bstr(filled(32, 0x0a))));
  }

  private static byte[] witnessSet(byte[] body) {
    return cat(
        hex("a1008182"),
        bstr(Ed25519.derivePublicKey(SECRET)),
        bstr(Ed25519.sign(SECRET, Blake2b.hash256(body))));
  }

  private static byte[] tx(byte[] body) {
    return cat(hex("84"), body, witnessSet(body), hex("f5f6"));
  }

  private static Mempool mempool() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(H32, 0),
        new UtxoEntry(DEPOSIT + FEE + CHANGE, Credential.keyHash(KEY_HASH), MultiAsset.EMPTY));
    Mempool mempool =
        new Mempool(
            utxo,
            new ProtocolParams(
                44, 155_381, 2_000_000, 500_000_000, 16_384, 0, Ratio.ZERO, 0, 0, 0, 0, 0, DEPOSIT),
            1,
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
    assertTrue(mempool.isFullValidationEnabled());
    return mempool;
  }

  private static List<byte[]> segments(byte[] body) {
    return List.of(
        cat(hex("81"), body), cat(hex("81"), witnessSet(body)), hex("a0"), hex("80"));
  }

  @Test
  void theWireDecoderRefusesAMalformedUpdateAndKeepsTheWellFormedOne() {
    ConwayTx.DecodedTransaction good =
        ConwayTx.decodeTransaction(tx(proposalBody(DEPOSIT, GOOD_UPDATE)), MAINNET_MAJOR);
    Governance.GovAction.ParameterChange change =
        assertInstanceOf(
            Governance.GovAction.ParameterChange.class,
            good.body().governanceProposals().get(0).action());
    assertArrayEquals(GOOD_UPDATE, change.protocolParamUpdate());
    for (Map.Entry<String, byte[]> bad : malformed().entrySet()) {
      assertThrows(
          CborException.class,
          () -> ConwayTx.decodeTransaction(tx(proposalBody(DEPOSIT, bad.getValue())), MAINNET_MAJOR),
          bad.getKey());
    }
  }

  @Test
  void theMempoolRejectsAMalformedUpdateAndAdmitsTheWellFormedOne() {
    assertInstanceOf(
        Mempool.Accepted.class, mempool().admit(tx(proposalBody(DEPOSIT, GOOD_UPDATE))));
    for (Map.Entry<String, byte[]> bad : malformed().entrySet()) {
      Mempool.Result result = mempool().admit(tx(proposalBody(DEPOSIT, bad.getValue())));
      assertInstanceOf(Mempool.Rejected.class, result, bad.getKey());
    }
  }

  /** A block holding a malformed update is refused as a block, not contained per transaction. */
  @Test
  void aBlockWithAMalformedUpdateIsRefusedAndTheWellFormedTwinDecodes() {
    ConwayBlockBody ok = ConwayBlockBody.decode(segments(proposalBody(DEPOSIT, GOOD_UPDATE)));
    assertTrue(ok.transactions().get(0).decoded());
    assertEquals(1, ok.transactions().get(0).tx().governanceProposals().size());
    for (Map.Entry<String, byte[]> bad : malformed().entrySet()) {
      assertThrows(
          CborException.class,
          () -> ConwayBlockBody.decode(segments(proposalBody(DEPOSIT, bad.getValue()))),
          bad.getKey());
    }
  }
}
