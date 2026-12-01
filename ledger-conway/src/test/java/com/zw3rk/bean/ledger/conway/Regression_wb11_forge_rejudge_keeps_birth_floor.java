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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WB-11 / Astra-B1: the forge re-judge scratch lost the birth-era floor. {@link
 * Mempool#forgeSnapshotUnder} rebuilds a scratch mempool from the published forge sources and
 * posture, but {@code rejudgeAt} never copied {@code decodeFloorMajor}, so the scratch re-decoded
 * at the enacted major. On a Conway-born major-8 chain that re-decodes held Conway-shaped txs as
 * Babbage: a set-tagged field (CBOR tag 258, which below decoder version 9 takes no set tag —
 * {@code ConwayCbor.forEachSetItem}, pin {@code a8202cd7f3} {@code Decoding/Decoder.hs:929-952})
 * fails to decode, so the scratch drops txs the live mempool admitted. No invalid-accept path
 * exists ({@code ForgeRetention} re-checks with the floor), but the forge drops valid held txs. The
 * fixture is a script-free DRep-registration tx, so no cost model, script-integrity hash, or
 * phase-2 evaluation is involved: the only difference between the two arms is the decoder era.
 */
final class Regression_wb11_forge_rejudge_keeps_birth_floor {

  private static final ProtocolParams PARAMS = new ProtocolParams(0, 0);

  /**
   * (+) A wire-form Conway tx (inputs set tagged 258, as a Conway peer sends it), admitted under
   * the floor, survives the forge re-judge. {@code forgeSnapshotUnder} re-judges unconditionally
   * (production calls it when the ticked params or major differ), so the keep/drop verdict is the
   * scratch floor's doing. Pre-fix the scratch decoded at 8, the set tag was refused, and the tx
   * was dropped.
   */
  @Test
  void rejudgeKeepsSetFormTxUnderTheFloor() {
    Fixture f = new Fixture();
    Mempool mempool = new Mempool(f.tip(), PARAMS, 0, 1 << 20);
    mempool.setProtocolMajor(8);
    mempool.setDecodeFloorMajor(9);
    Mempool.Result admitted = mempool.admit(f.setFormStandalone());
    assertTrue(
        admitted instanceof Mempool.Accepted,
        "fixture: the floored mempool admits the set-form Conway tx, got: " + admitted);
    byte[] txId = ((Mempool.Accepted) admitted).txId();

    List<Mempool.Tx> forgeable = mempool.forgeSnapshotUnder(500L, new ProtocolParams(0, 0), 8);

    assertTrue(
        forgeable.stream().anyMatch(t -> Arrays.equals(t.transaction().txId(), txId)),
        "the re-judge keeps a tx the live rules admit: " + forgeable);
    assertTrue(mempool.hasTx(txId), "the mempool still holds it");
  }

  /**
   * (−) The same wire bytes are era-dependent: with no floor armed the major-8 mempool rejects them
   * at raw admission (fail-closed), so the re-judge keep above is the floor's doing, not leniency.
   */
  @Test
  void unflooredMempoolRejectsSetFormAtAdmission() {
    Fixture f = new Fixture();
    Mempool mempool = new Mempool(f.tip(), PARAMS, 0, 1 << 20);
    mempool.setProtocolMajor(8);

    Mempool.Result result = mempool.admit(f.setFormStandalone());

    assertTrue(
        result instanceof Mempool.Rejected,
        "no floor: set-form bytes are rejected at major 8, got: " + result);
    Mempool.Rejected rejected = (Mempool.Rejected) result;
    assertTrue(
        rejected.reason().contains("set tag"),
        "the refusal names the set-tag gate: " + rejected.reason());
  }

  /** One funded input, one output, one Conway DRep-registration certificate (deposit 0). */
  private static final class Fixture {
    private final Transaction.Input spent = new Transaction.Input(filled(32, 0x0A), 0);
    // The test-ring spender key: the registration's required witness is made over the tagged
    // body via MempoolTxs.spenderWitnessSet.
    private final Credential drep = Credential.keyHash(MempoolTxs.keyHash(0x80));

    Map<Transaction.Input, UtxoEntry> tip() {
      Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
      tip.put(spent, UtxoEntry.ofCoin(2_000_000));
      return tip;
    }

    Transaction tx() {
      Certificates certs = new Certificates(0, 0, false, 0, 0, List.of(new Cert.RegDRep(drep, 0)));
      return new Transaction(
          filled(32, 0x07),
          List.of(spent),
          List.of(
              new Transaction.Output(
                  com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10),
                  Transaction.Value.ada(2_000_000))),
          0,
          0,
          0,
          certs,
          Transaction.Collateral.NONE,
          List.of(),
          Transaction.ValidityInterval.ALWAYS,
          MultiAsset.EMPTY,
          List.of(),
          -1,
          -1,
          List.of(),
          List.of(),
          List.of(),
          false,
          Governance.TxGovernance.EMPTY);
    }

    /**
     * The wire form a Conway peer sends: the list-form body re-wrapped with the inputs set (key 0)
     * carrying the CBOR set tag 258, witnessed by the spender ring key over the tagged body.
     * Decodes at 9+, refused below 9.
     */
    byte[] setFormStandalone() {
      byte[] taggedBody = withSetTag(MempoolTxs.body(tx()), 0);
      return TxEnvelope.conway(taggedBody, MempoolTxs.spenderWitnessSet(taggedBody), true, null);
    }

    /** Rebuild {@code body} with the value at {@code targetKey} wrapped in tag 258. */
    private static byte[] withSetTag(byte[] body, int targetKey) {
      CborReader r = new CborReader(MemorySegment.ofArray(body));
      long entries = r.readMapHeader();
      List<long[]> keys = new ArrayList<>();
      List<long[]> values = new ArrayList<>();
      for (long i = 0; i < entries; i++) {
        long keyStart = r.position();
        long key = r.readUInt();
        long keyEnd = r.position();
        long valueStart = r.position();
        r.skipValue();
        long valueEnd = r.position();
        keys.add(new long[] {key, keyStart, keyEnd});
        values.add(new long[] {valueStart, valueEnd});
      }
      CborWriter w = new CborWriter().writeMapHeader(entries);
      for (int i = 0; i < keys.size(); i++) {
        long[] key = keys.get(i);
        long[] value = values.get(i);
        w.writeEncoded(Arrays.copyOfRange(body, (int) key[1], (int) key[2]));
        if (key[0] == targetKey) {
          w.writeEncoded(new byte[] {(byte) 0xD9, (byte) 0x01, (byte) 0x02});
        }
        w.writeEncoded(Arrays.copyOfRange(body, (int) value[0], (int) value[1]));
      }
      return w.toByteArray();
    }

    private static byte[] filled(int n, int b) {
      byte[] a = new byte[n];
      Arrays.fill(a, (byte) b);
      return a;
    }
  }
}
