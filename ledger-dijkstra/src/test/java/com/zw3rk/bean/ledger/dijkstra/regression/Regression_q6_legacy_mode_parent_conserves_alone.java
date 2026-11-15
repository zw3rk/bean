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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Q6: under {@code prototype-2026w36} a top transaction in Plutus legacy mode conserves value on
 * its own, with its sub-transactions cleared, as well as in the aggregate.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:411-423}: {@code when (stAnnTx ^.
 * plutusLegacyModeStAnnTxG)} the UTXO rule runs {@code validateValueNotConservedUTxO} a second
 * time, on {@code txBody & subTransactionsTxBodyL .~ mempty}, and fails {@code
 * ValueNotConservedInLegacyMode}. Legacy mode is "a script the transaction needs resolves to a
 * Plutus script of language V1, V2 or V3" ({@code eras/dijkstra/impl/src/Cardano/Ledger/
 * Dijkstra.hs}, {@code dsattPlutusLegacyMode}). The revision the Leios testnet runs, {@code
 * d93c6546}, has the rule at {@code Rules/Utxo.hs:374}. The relays' {@code
 * cardano-ledger-conway-1.22.1.0} predates legacy mode and partial withdrawals: its Dijkstra UTXO
 * rule conserves in the aggregate only; no network runs that era from it.
 *
 * <p>bean conserved in the aggregate only. A parent that needs a V3 script could pay out more than
 * its own inputs hold while a sub-transaction paid out as much less.
 *
 * <p>The second balance prices the parent's pool registrations against the pool set the
 * sub-transactions leave ({@code postSubsPState}, {@code Rules/Utxo.hs:412-415}), where the first
 * prices the whole batch against the set before the transaction ({@code originalPState}, {@code
 * :402-409}).
 */
final class Regression_q6_legacy_mode_parent_conserves_alone {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] PARENT_KEY_IN = filled(32, 0xA1);
  private static final byte[] PARENT_SCRIPT_IN = filled(32, 0xA2);
  private static final byte[] REFERENCE_IN = filled(32, 0xA3);
  private static final byte[] SUB_IN = filled(32, 0xB1);

  private static final long KEY_COIN = 5_000_000L;
  private static final long SCRIPT_COIN = 4_000_000L;
  private static final long SUB_COIN = 3_000_000L;
  private static final long SHIFTED = 1_000_000L;

  /** Small enough for the fixture's inputs to pay; only its being charged or not matters. */
  private static final long POOL_DEPOSIT = 2_000_000L;

  private static final ProtocolParams PP = new ProtocolParams(0, 0, 2_000_000L, POOL_DEPOSIT);

  /** Only its hash and language matter: nothing here runs it. */
  private static final WitnessSet.PlutusScript V3 =
      new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V3, filled(16, 0x7C));

  // ---- the defect ---------------------------------------------------------------------------

  /**
   * (−) The parent spends an output locked by a V3 script it reads by reference, and pays out
   * {@link #SHIFTED} more than its inputs hold; the sub-transaction pays out as much less.
   */
  @Test
  void aLegacyParentThatOverProducesAgainstItsOwnInputsIsRefused() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(true)
                    .validate(
                        DijkstraTx.decodeTransaction(hierarchy(SHIFTED), LeiosPrototype.W42)));
    assertTrue(
        refused.getMessage().contains("ValueNotConservedInLegacyMode"), refused.getMessage());
  }

  /** (−) The other direction: the parent under-produces and the sub-transaction over-produces. */
  @Test
  void aLegacyParentThatUnderProducesIsRefusedToo() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(true)
                    .validate(
                        DijkstraTx.decodeTransaction(hierarchy(-SHIFTED), LeiosPrototype.W42)));
    assertTrue(
        refused.getMessage().contains("ValueNotConservedInLegacyMode"), refused.getMessage());
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A legacy parent that balances on its own, in a hierarchy that balances too. */
  @Test
  void aLegacyParentThatBalancesAloneIsAccepted() {
    assertDoesNotThrow(
        () ->
            validator(true)
                .validate(DijkstraTx.decodeTransaction(hierarchy(0), LeiosPrototype.W42)));
  }

  /**
   * (+) The same shifted hierarchy with no script needed: outside legacy mode only the aggregate
   * must balance, which is what a sub-transaction is for.
   */
  @Test
  void outsideLegacyModeOnlyTheAggregateMustBalance() {
    assertDoesNotThrow(
        () ->
            validator(false)
                .validate(DijkstraTx.decodeTransaction(hierarchy(SHIFTED), LeiosPrototype.W42)));
  }

  /** (+) {@code prototype-2026w35} has no legacy mode: the shifted hierarchy is accepted. */
  @Test
  void theW35GenerationHasNoLegacyMode() {
    assertDoesNotThrow(
        () ->
            validator(true)
                .validate(DijkstraTx.decodeTransaction(hierarchy(SHIFTED), LeiosPrototype.NONE)));
  }

  // ---- pool deposits: priced against the pool set the sub-transactions leave ----------------

  /**
   * (−) A legacy parent that registers a new pool pays that pool's deposit itself. Here the
   * sub-transaction pays it, so the aggregate balances and the parent alone does not.
   */
  @Test
  void aLegacyParentRegisteringANewPoolMustPayTheDepositItself() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validatePools(poolHierarchy(true, false, 0, POOL_DEPOSIT)));
    assertTrue(
        refused.getMessage().contains("ValueNotConservedInLegacyMode"), refused.getMessage());
  }

  /** (+) The same registration with the deposit paid by the parent. */
  @Test
  void aLegacyParentRegisteringANewPoolAndPayingItsDepositIsAccepted() {
    assertDoesNotThrow(() -> validatePools(poolHierarchy(true, false, POOL_DEPOSIT, 0)));
  }

  /**
   * (+) The pool is registered by the sub-transaction, which pays the deposit; the parent names the
   * same pool. For the parent alone that is a re-registration ({@code postSubsPState}, {@code
   * Rules/Utxo.hs:412-415}), so it owes nothing and balances with nothing left over.
   */
  @Test
  void aLegacyParentReRegisteringAPoolASubTransactionRegistersOwesNoDeposit() {
    assertDoesNotThrow(() -> validatePools(poolHierarchy(true, true, 0, POOL_DEPOSIT)));
  }

  /** (−) And a parent that pays a deposit for that re-registration does not conserve alone. */
  @Test
  void aLegacyParentPayingADepositForAPoolASubTransactionRegistersIsRefused() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validatePools(poolHierarchy(true, true, POOL_DEPOSIT, 0)));
    assertTrue(
        refused.getMessage().contains("ValueNotConservedInLegacyMode"), refused.getMessage());
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static byte[] keyHash() {
    return Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  }

  /**
   * The UTxO of the hierarchy. With {@code scriptLocked} the parent's second input is locked by
   * {@link #V3}'s hash, which makes the parent need that script; otherwise it is key-locked and the
   * reference script is needed by nobody.
   */
  private static DijkstraLedgerValidator validator(boolean scriptLocked) {
    Map<Transaction.Input, UtxoEntry> utxo = utxo(scriptLocked);
    return new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)));
  }

  /**
   * Validates under {@code prototype-2026w36} with the script-locked UTxO, the pool deposit and an
   * empty registered-pool set wired, as the Leios closure gate wires them: only then is a pool
   * registration priced at all.
   */
  private static void validatePools(byte[] hierarchy) {
    Map<Transaction.Input, UtxoEntry> utxo = utxo(true);
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)), PP);
    validator.setCertState(CertState.EMPTY);
    validator.validate(DijkstraTx.decodeTransaction(hierarchy, LeiosPrototype.W42));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo(boolean scriptLocked) {
    Credential key = Credential.keyHash(keyHash());
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(PARENT_KEY_IN, 0), new UtxoEntry(KEY_COIN, key, MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(PARENT_SCRIPT_IN, 0),
        new UtxoEntry(
            SCRIPT_COIN,
            scriptLocked ? Credential.scriptHash(V3.scriptHash()) : key,
            MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(REFERENCE_IN, 0),
        new UtxoEntry(1_000_000L, key, MultiAsset.EMPTY, V3));
    utxo.put(new Transaction.Input(SUB_IN, 0), new UtxoEntry(SUB_COIN, key, MultiAsset.EMPTY));
    return utxo;
  }

  /**
   * A parent that spends both of its inputs and pays their coin plus {@code shift}, reading the
   * reference input; one sub-transaction that spends {@link #SUB_COIN} and pays it minus {@code
   * shift}. No fee, so the aggregate balances for every {@code shift}.
   */
  private static byte[] hierarchy(long shift) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] subBody =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(SUB_IN)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(SUB_COIN - shift)
            .toByteArray();
    byte[] parentBody =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(PARENT_KEY_IN)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeBytes(PARENT_SCRIPT_IN)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(KEY_COIN + SCRIPT_COIN + shift)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(18)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(REFERENCE_IN)
            .writeUInt(0)
            .writeUInt(23)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeEncoded(signed(subBody))
            .toByteArray();
    return signed(parentBody);
  }

  /**
   * The same two levels, each optionally carrying a {@code pool_registration} for the one pool (its
   * operator is the key every level signs with). The parent keeps {@code parentPays} of its inputs'
   * coin back from its output and the sub-transaction {@code subPays} of its own: what each level
   * leaves to pay a pool deposit with.
   */
  private static byte[] poolHierarchy(
      boolean parentRegisters, boolean subRegisters, long parentPays, long subPays) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    CborWriter sub =
        new CborWriter()
            .writeMapHeader(subRegisters ? 3 : 2)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(SUB_IN)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(SUB_COIN - subPays);
    if (subRegisters) {
      sub.writeUInt(4).writeTag(258).writeArrayHeader(1).writeEncoded(poolRegistration());
    }
    CborWriter parent =
        new CborWriter()
            .writeMapHeader(parentRegisters ? 6 : 5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(PARENT_KEY_IN)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeBytes(PARENT_SCRIPT_IN)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(KEY_COIN + SCRIPT_COIN - parentPays)
            .writeUInt(2)
            .writeUInt(0);
    if (parentRegisters) {
      parent.writeUInt(4).writeTag(258).writeArrayHeader(1).writeEncoded(poolRegistration());
    }
    return signed(
        parent
            .writeUInt(18)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(REFERENCE_IN)
            .writeUInt(0)
            .writeUInt(23)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeEncoded(signed(sub.toByteArray()))
            .toByteArray());
  }

  /** A minimal {@code pool_registration} (tag 3) whose operator is {@link #keyHash()}. */
  private static byte[] poolRegistration() {
    byte[] rewardAccount = filled(29, 0x73);
    rewardAccount[0] = (byte) 0xE0;
    return new CborWriter()
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(keyHash()) // operator
        .writeBytes(filled(32, 0x72)) // vrf key hash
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

  /** {@code [body, {0: [[vkey, signature]]}, nil]}, the signature over the body's hash. */
  private static byte[] signed(byte[] rawBody) {
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(Ed25519.derivePublicKey(SEED))
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(rawBody)))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(witnesses)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
