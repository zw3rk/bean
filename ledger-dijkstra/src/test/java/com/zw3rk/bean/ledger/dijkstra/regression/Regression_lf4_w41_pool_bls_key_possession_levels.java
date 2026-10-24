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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.FEE;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHash;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.utxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.validator;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * LF4, rc-2026w41 step 7b: POOL and SUBPOOL refuse a pool registration whose {@code bls_key} proof
 * of possession does not verify, {@code BlsKeyInvalidProofOfPossession} (POOL tag 7).
 *
 * <p>The rule, cardano-ledger {@code 505fa722}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Pool.hs:252-261}: for {@code RegPool}, when
 * {@code sppBlsKey} is {@code SJust (BlsKey vk pop)} and {@code verifyPossessionProofDSIGN vk pop}
 * fails, POOL fails. SUBPOOL is the same rule ({@code poolTransition} is shared), so a sub level's
 * registration is judged as the parent's is. The Leios testnet's {@code d93c6546}, the pin {@code
 * a8202cd7f3} and the relays' {@code cardano-ledger-conway-1.22.1.0} run Shelley's POOL, which has
 * no such check: W36 keeps accepting the registration.
 *
 * <p>The proof is judged by the validator's injected verifier, a stub here; the cryptographic
 * predicate under the w41 tag is pinned in consensus ({@code
 * Regression_lf4_w41_pool_pop_goldenspec_key}).
 */
final class Regression_lf4_w41_pool_bls_key_possession_levels {

  private static final byte[] VRF_KEY_HASH = filled(32, 0x72);
  private static final byte[] BLS_VK = filled(96, 0xBB);
  private static final byte[] GOOD_POP = filled(48, 0xCC);
  private static final byte[] BAD_POP = filled(48, 0xDD);

  /** (−) W41, single level: a registration whose proof does not verify is refused. */
  @Test
  void w41RefusesASingleLevelRegistrationWithABadProof() {
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> judge(LeiosPrototype.W42, singleLevel(BAD_POP)));
    assertTrue(
        refused.getMessage().contains("BlsKeyInvalidProofOfPossession"), refused.getMessage());
  }

  /** (−) W41, sub level: SUBPOOL refuses the same registration made by a sub-transaction. */
  @Test
  void w41RefusesASubLevelRegistrationWithABadProof() {
    ValidationException refused =
        assertThrows(ValidationException.class, () -> judge(LeiosPrototype.W42, subLevel(BAD_POP)));
    assertTrue(
        refused.getMessage().contains("BlsKeyInvalidProofOfPossession"), refused.getMessage());
  }

  /** (+) W41: a verifying proof registers, at either level. */
  @Test
  void w41AcceptsAVerifyingProofAtEitherLevel() {
    assertDoesNotThrow(() -> judge(LeiosPrototype.W42, singleLevel(GOOD_POP)));
    assertDoesNotThrow(() -> judge(LeiosPrototype.W42, subLevel(GOOD_POP)));
  }

  /** (+) Below W42 the POOL rule stores the key unverified, as W36 did. */
  @Test
  void belowW42StillAcceptsABadProofAtEitherLevel() {
    assertDoesNotThrow(() -> judge(LeiosPrototype.NONE, singleLevel(BAD_POP)));
    assertDoesNotThrow(() -> judge(LeiosPrototype.NONE, subLevel(BAD_POP)));
  }

  private static void judge(LeiosPrototype generation, byte[] tx) {
    DijkstraLedgerValidator validator = validator(utxo());
    validator.setLeiosPossessionProofVerifier(
        (vk, pop) -> Arrays.equals(vk, BLS_VK) && Arrays.equals(pop, GOOD_POP));
    validator.validate(DijkstraTx.decodeTransaction(tx, generation));
  }

  /** A parent without sub-transactions that registers the signing key's pool. */
  private static byte[] singleLevel(byte[] pop) {
    return signed(
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE),
            fee(FEE),
            new Field(4, set(poolRegistration(pop)))));
  }

  /** A hierarchy whose one sub-transaction registers the signing key's pool. */
  private static byte[] subLevel(byte[] pop) {
    byte[] sub = signed(subBody(new Field(4, set(poolRegistration(pop)))));
    return signed(
        body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(sub)));
  }

  /**
   * {@code pool_registration} (tag 3) of the pool the signing key operates, carrying {@code bls_key
   * = [vk96, pop48]} in the slot after the VRF key hash ({@code decodeStakePoolParamsFlat}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs}).
   */
  private static byte[] poolRegistration(byte[] pop) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(keyHash(), 0, rewardAccount, 1, 28);
    return new CborWriter()
        .writeArrayHeader(11)
        .writeUInt(3)
        .writeBytes(keyHash()) // operator
        .writeBytes(VRF_KEY_HASH)
        .writeArrayHeader(2)
        .writeBytes(BLS_VK)
        .writeBytes(pop)
        .writeUInt(0) // pledge
        .writeUInt(0) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1) // margin 1/1
        .writeBytes(rewardAccount)
        .writeTag(258)
        .writeArrayHeader(0) // owners
        .writeArrayHeader(0) // relays
        .writeNull() // metadata
        .toByteArray();
  }
}
