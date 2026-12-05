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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * From rc-2026w49 the owners of a pool registration sign only when the pool is new or the
 * certificate changes something but its BLS key (cardano-ledger {@code 7e72138b}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:187-202}). That reads the pool's
 * parameters, which the fold does not hold, so {@link FoldWitnessRule} must not demand the owners
 * of a pool registration there: on the live Musashi chain it would refuse block {@code ca2c2b0e...}
 * (slot 201226), which the Haskell nodes accept. Every earlier generation keeps demanding them.
 */
final class Regression_w49_fold_witness_rule_leaves_pool_owners_to_the_ledger_rule {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] VKEY = filled(32, 0x07);
  private static final byte[] OPERATOR = Blake2b.hash224(VKEY);
  private static final byte[] OWNER = filled(28, 0x11);

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  @BeforeEach
  @AfterEach
  void unarm() {
    LeiosPrototype.resetForTesting();
  }

  /** {@code {0: [], 1: [], 2: 0, 4: [pool_registration(operator, owners = [OWNER])]}}. */
  private static Transaction registrationOfAPoolOwnedBy() {
    byte[] cert =
        new CborWriter()
            .writeArrayHeader(10)
            .writeUInt(3)
            .writeBytes(OPERATOR)
            .writeBytes(filled(32, 0xBB))
            .writeUInt(0)
            .writeUInt(0)
            .writeEncoded(HEX.parseHex("d81e820102"))
            .writeBytes(concat(new byte[] {(byte) 0xe1}, filled(28, 0x22)))
            .writeArrayHeader(1)
            .writeBytes(OWNER)
            .writeArrayHeader(0)
            .writeNull()
            .toByteArray();
    byte[] body =
        concat(HEX.parseHex("a4008001800200" + "0481"), cert); // inputs, outputs, fee, certs
    byte[] tx =
        concat(
            HEX.parseHex("84"), body, HEX.parseHex("a0"), HEX.parseHex("f5"), HEX.parseHex("f6"));
    return ConwayTx.decodeTransaction(tx).body();
  }

  private static byte[] concat(byte[]... parts) {
    int n = 0;
    for (byte[] p : parts) {
      n += p.length;
    }
    byte[] out = new byte[n];
    int at = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, at, p.length);
      at += p.length;
    }
    return out;
  }

  /** Only the operator signs. */
  private static WitnessSet operatorOnly() {
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(VKEY, filled(64, 0x00))));
  }

  /** (+) W49: the owner is not demanded by the fold. */
  @Test
  void w49DoesNotDemandThePoolOwners() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    assertNull(
        FoldWitnessRule.firstMissing(registrationOfAPoolOwnedBy(), operatorOnly(), new byte[0]));
  }

  /** (-) Conway and the W42 line: the owner must sign, the fold reports it. */
  @Test
  void everyEarlierGenerationDemandsThePoolOwners() {
    String owner = HEX.formatHex(OWNER);
    assertEquals(
        owner,
        FoldWitnessRule.firstMissing(registrationOfAPoolOwnedBy(), operatorOnly(), new byte[0]),
        "not armed (Conway)");
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertEquals(
        owner,
        FoldWitnessRule.firstMissing(registrationOfAPoolOwnedBy(), operatorOnly(), new byte[0]),
        "W42");
  }

  /** (-) W49 still demands the operator. */
  @Test
  void w49StillDemandsTheOperator() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    assertEquals(
        HEX.formatHex(OPERATOR),
        FoldWitnessRule.firstMissing(
            registrationOfAPoolOwnedBy(), new WitnessSet(List.of()), new byte[0]));
  }
}
