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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.byron.ByronTxRules;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.node.sync.SyntheticTxChain;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * HC12 (c): the Byron size and fee checks ({@link ByronTxRules}) judge only with the parameters in
 * force established; without them they abstain (count, accept), never guess. The owner rule: a
 * tightening whose context is not established accepts.
 *
 * <p>Three folds apply the same block, whose one transaction pays a fee of 1000 lovelace, below the
 * genesis policy's {@code 155381 + 43.946 * size}: a fold with the genesis parameters refuses it, a
 * fold that started from a checkpoint (it has not seen the update proposals before it, nor the
 * addresses of its outputs) and a fold that was given no parameters abstain.
 */
final class Regression_hc12_byron_rules_abstain_without_their_context {

  private static final long MAGIC = 2;
  private static final long COIN = 10_000_000_000L;
  private static final ByronTxRules.Genesis GENESIS =
      new ByronTxRules.Genesis(
          MAGIC, 4096, new ByronTxRules.FeePolicy(155_381L, BigInteger.valueOf(43_946_000_000L)));

  /** A Byron address of this network: attribute 2 = the protocol magic. */
  private static byte[] address() {
    byte[] attributes =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(2)
            .writeBytes(new CborWriter().writeUInt(MAGIC).toByteArray())
            .toByteArray();
    return ByronAddress.encode(SyntheticConwayChain.filled(28, 0x31), attributes, 0);
  }

  private static byte[] genesisTxId() {
    return Blake2b.hash256(address());
  }

  private static byte[] block(long fee) {
    byte[] tx = SyntheticTxChain.byronTx(genesisTxId(), 0, address(), COIN - fee);
    return SyntheticTxChain.byronMain(0, 1, SyntheticConwayChain.filled(32, 0x44), tx);
  }

  @Test
  void theGenesisParametersRefuseAFeeBelowTheMinimum() {
    MultiEraReplay fold = new MultiEraReplay(2_000_000L);
    fold.seedOutput(genesisTxId(), 0, COIN, address());
    fold.installByronTxRules(GENESIS, ByronTxRules.NetworkMagicSetting.REQUIRES_MAGIC);
    fold.applyBlock(block(1_000));
    assertEquals(1, fold.byronRuleViolations());
    assertTrue(
        fold.firstByronRuleViolation().contains("TxValidationFeeTooSmall"),
        fold.firstByronRuleViolation());
  }

  @Test
  void theGenesisParametersJudgeAndAcceptAFeeAboveTheMinimum() {
    MultiEraReplay fold = new MultiEraReplay(2_000_000L);
    fold.seedOutput(genesisTxId(), 0, COIN, address());
    fold.installByronTxRules(GENESIS, ByronTxRules.NetworkMagicSetting.REQUIRES_MAGIC);
    fold.applyBlock(block(1_000_000));
    assertEquals(1, fold.byronRuleJudged(), fold.byronRuleParameters());
    assertEquals(0, fold.byronRuleAbstained());
    assertEquals(0, fold.byronRuleViolations());
    assertNull(fold.firstByronRuleViolation());
  }

  @Test
  void aFoldStartedFromACheckpointAbstains() {
    MultiEraReplay fold = new MultiEraReplay(2_000_000L);
    fold.seedOutputWithCredential(genesisTxId(), 0, COIN, null); // as FoldCheckpoint.load does
    fold.installByronTxRules(GENESIS, ByronTxRules.NetworkMagicSetting.REQUIRES_MAGIC);
    fold.applyBlock(block(1_000));
    assertEquals(0, fold.byronRuleViolations());
    assertEquals(1, fold.byronRuleAbstained());
    assertTrue(fold.byronRuleParameters().contains("checkpoint"), fold.byronRuleParameters());
  }

  @Test
  void aFoldWithoutGenesisParametersAbstains() {
    MultiEraReplay fold = new MultiEraReplay(2_000_000L);
    fold.seedOutput(genesisTxId(), 0, COIN);
    fold.applyBlock(block(1_000));
    assertEquals(0, fold.byronRuleViolations());
    assertEquals(1, fold.byronRuleAbstained());
    assertEquals("none", fold.byronRuleParameters());
  }

  @Test
  void anOutputWhoseAddressDoesNotDecodeIsNotAKnownNonRedeemInput() {
    // HC12-L2: the first transaction pays an output whose address bean cannot decode (a CRC
    // mismatch); the second, in the same block, spends it paying 1000 lovelace. The fold does not
    // know whether that input is a redeem address (the node cannot decode such a block at all), so
    // the fee check abstains. Before, the outpoint counted as a known non-redeem input and the
    // spend was refused.
    byte[] good = address();
    byte[] bad = good.clone();
    bad[bad.length - 1] ^= 0x01; // the CRC no longer matches the payload
    byte[] pay = SyntheticTxChain.byronTx(genesisTxId(), 0, bad, COIN - 1_000_000);
    byte[] spend =
        SyntheticTxChain.byronTx(
            SyntheticTxChain.byronTxId(pay), 0, address(), COIN - 1_000_000 - 1_000);
    byte[] block =
        SyntheticTxChain.byronMain(0, 1, SyntheticConwayChain.filled(32, 0x44), pay, spend);
    // By default the decode refuses the block for that address (cardano.bean.byron.address.enforce,
    // on since 2026-11-15), as the node does; L2 is the fold under the count-only escape hatch.
    MultiEraReplay strict = new MultiEraReplay(2_000_000L);
    strict.seedOutput(genesisTxId(), 0, COIN, address());
    strict.installByronTxRules(GENESIS, ByronTxRules.NetworkMagicSetting.REQUIRES_MAGIC);
    assertThrows(CborException.class, () -> strict.applyBlock(block));
    System.setProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY, "false");
    try {
      MultiEraReplay fold = new MultiEraReplay(2_000_000L);
      fold.seedOutput(genesisTxId(), 0, COIN, address());
      fold.installByronTxRules(GENESIS, ByronTxRules.NetworkMagicSetting.REQUIRES_MAGIC);
      fold.applyBlock(block);
      assertEquals(0, fold.byronRuleViolations(), fold.firstByronRuleViolation());
      assertEquals(2, fold.byronRuleAbstained());
    } finally {
      System.clearProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY);
    }
  }

  @Test
  void anInputWhoseAddressTheFoldDoesNotHoldMayBeARedemption() {
    // Seeded without its address: the input may be a redeem address, which pays no minimum fee.
    MultiEraReplay fold = new MultiEraReplay(2_000_000L);
    fold.seedOutput(genesisTxId(), 0, COIN);
    fold.installByronTxRules(GENESIS, ByronTxRules.NetworkMagicSetting.REQUIRES_MAGIC);
    fold.applyBlock(block(1_000));
    assertEquals(0, fold.byronRuleViolations());
    assertEquals(1, fold.byronRuleAbstained());
  }
}
