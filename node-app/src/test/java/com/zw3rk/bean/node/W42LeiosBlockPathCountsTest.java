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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * W42-5-R2 (D2). One followed block with one bad sub-transaction total is one {@code
 * LEIOS_SUBTX_EXUNITS} on the block validator. Folding that judgement again adds nothing.
 */
final class W42LeiosBlockPathCountsTest {

  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x42);
  private static final byte[] ADDRESS = enterprise();
  private static final byte[] COLLATERAL_IN = DijkstraSubTxWire.filled(32, 0xC3);
  private static final long SLOT = 4_242L;
  private static final long TOP_MEM = 1_000_000L;
  private static final long SUB_MEM = 500_000L;
  private static final long SUB_COIN = 400_000L;
  private static final long PARENT_COIN = 2_000_000L;
  private static final long FEE = 1_000_000L;
  private static final WitnessSet.PlutusScript SCRIPT =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  /** Script term only: {@code minFee = mem * 1}. The top's fee covers the top, not the total. */
  private static final ProtocolParams FEE_PARAMS = feeParams();

  @BeforeEach
  void armTheDijkstraProjection() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }

  @AfterEach
  void restore() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  @Test
  void oneFollowedBlockWithOneBadTotalCountsOnce() {
    ConwayBlockBody body = rankingBlock(hierarchyTx());
    BlockValidator validator = new BlockValidator(utxo(), FEE_PARAMS, -1, false);
    validator.setLeiosPrototype(LeiosPrototype.W42);

    List<String> divergences = validator.divergences(SLOT, body);

    assertEquals(List.of(), divergences, "the short total is counted, not refused");
    assertEquals(1L, validator.monitoredDivergenceCount(MonitoredRule.LEIOS_SUBTX_EXUNITS));
    assertEquals(1L, validator.monitoredJudged(MonitoredRule.LEIOS_SUBTX_EXUNITS));
    assertEquals(0L, validator.monitoredDivergenceCount(MonitoredRule.LEIOS_INVALID_ARM));
  }

  @Test
  void foldingTheSameJudgementAgainAddsNothing() {
    byte[] tx = hierarchyTx();
    Map<Transaction.Input, UtxoEntry> utxo = utxo();
    DijkstraLedgerValidator followed =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)), FEE_PARAMS, -1);
    followed.setBlockPath(true);
    followed.validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42));
    LedgerValidator sink = new LedgerValidator(utxo, FEE_PARAMS, -1);

    followed.foldMonitoredInto(sink);
    followed.foldMonitoredInto(sink);

    assertEquals(0L, followed.subtxExUnitsDivergences());
    assertEquals(1L, sink.monitoredDivergenceCount(MonitoredRule.LEIOS_SUBTX_EXUNITS));
    assertEquals(1L, sink.monitoredJudged(MonitoredRule.LEIOS_SUBTX_EXUNITS));
  }

  private static ProtocolParams feeParams() {
    return new ProtocolParams(
        0,
        0,
        0,
        0,
        0,
        0,
        Ratio.ZERO,
        0,
        0,
        0,
        100_000_000L,
        100_000_000L,
        0,
        CostModels.EMPTY,
        Ratio.of(1, 1),
        Ratio.ZERO);
  }

  private static byte[] enterprise() {
    byte[] address = DijkstraSubTxWire.filled(29, 0x11);
    address[0] = 0x60;
    return address;
  }

  private static byte[] hierarchyTx() {
    byte[] parentIn = DijkstraSubTxWire.filled(32, 0xA1);
    byte[] subIn = DijkstraSubTxWire.filled(32, 0xB2);
    byte[] subBody = DijkstraSubTxWire.subTransactionBody(subIn, 0, ADDRESS, SUB_COIN);
    byte[] sub = DijkstraSubTxWire.tx3(subBody, scriptWitness(Blake2b.hash256(subBody), SUB_MEM));
    byte[] body = parentBody(parentIn, PARENT_COIN - FEE, FEE, sub);
    return DijkstraSubTxWire.tx3(body, scriptWitness(Blake2b.hash256(body), TOP_MEM));
  }

  private static byte[] parentBody(byte[] parentIn, long coin, long fee, byte[] sub) {
    return new CborWriter()
        .writeMapHeader(5)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(parentIn)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(ADDRESS)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .writeUInt(13)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL_IN)
        .writeUInt(0)
        .writeUInt(23)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(sub)
        .toByteArray();
  }

  private static byte[] scriptWitness(byte[] bodyHash, long mem) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyHash))
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(mem)
        .writeUInt(0)
        .writeUInt(7)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(SCRIPT.cbor())
        .toByteArray();
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    byte[] parentIn = DijkstraSubTxWire.filled(32, 0xA1);
    byte[] subIn = DijkstraSubTxWire.filled(32, 0xB2);
    Credential script = Credential.scriptHash(SCRIPT.scriptHash());
    Credential pay = Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentIn, 0), new UtxoEntry(PARENT_COIN, script, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subIn, 0), new UtxoEntry(SUB_COIN, script, MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(COLLATERAL_IN, 0), new UtxoEntry(2_000_000L, pay, MultiAsset.EMPTY));
    return utxo;
  }

  private static ConwayBlockBody rankingBlock(byte[] transaction) {
    CborWriter txs = new CborWriter().writeArrayHeader(1).writeEncoded(transaction);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeEncoded(txs.toByteArray())
            .writeNull()
            .writeNull()
            .toByteArray();
    return ConwayBlockBody.decodeNonSegregated(raw, 12, DijkstraTxLevels.INSTANCE);
  }
}
