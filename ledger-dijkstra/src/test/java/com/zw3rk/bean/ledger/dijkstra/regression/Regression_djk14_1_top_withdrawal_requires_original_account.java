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
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.witnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * DJK14-1 — a non-legacy top-level withdrawal from an account missing before the transaction is
 * rejected, even when a sub-transaction registered that account mid-batch.
 *
 * <p>Upstream ({@code cardano-ledger-505fa722}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:341-375}) intersects the top
 * transaction's withdrawals with the accounts missing from the <em>original</em> (pre-transaction)
 * set and fails with {@code WithdrawalAccountsMissingFromOriginal} in non-legacy mode. Bean skipped
 * every unregistered account in the batch bound instead, so a hierarchy whose sub-transaction
 * registered a stake credential and whose top level withdrew from it validated — and, through the
 * mempool's mirror of the rule, was admitted, packed and forged — although the network refuses it.
 *
 * <p>In legacy (Plutus V1–V3) mode the batch bound covers the sub levels only, so the same top
 * withdrawal stays allowed; the legacy test pins that the fix does not over-tighten.
 */
final class Regression_djk14_1_top_withdrawal_requires_original_account {

  private static final long KEY_DEPOSIT = 2_000_000L;

  /** Deposits priced, every limit off: {@code maxTxSize} 0 is unchecked. */
  private static final ProtocolParams PP = new ProtocolParams(0, 0, KEY_DEPOSIT, 0);

  /**
   * A Plutus V3 script that forces Plutus legacy mode. Only its hash matters to the withdrawal
   * rule, but NDC-2 well-formedness deserialises every witness script, so the bytes are a real
   * always-succeeding program (CBOR-wrapped flat, the script's own bytes) rather than a hash-only
   * stub.
   */
  private static final WitnessSet.PlutusScript V3 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3,
          new CborWriter()
              .writeBytes(
                  UplcFlatEncoder.encode(
                      UplcParser.toDeBruijn(
                          UplcParser.parse("(program 1.1.0 (lam ctx (con unit ())))"))))
              .toByteArray());

  private static final long SCRIPT_BALANCE = 250_000L;

  /** {@code 0xE0 || key hash}: the testnet reward account of the key that signs every level. */
  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(HierarchyWire.keyHash(), 0, account, 1, 28);
    return account;
  }

  private static Credential account() {
    return Credential.keyHash(HierarchyWire.keyHash());
  }

  /** {@code 0xF0 || script hash}: the script account the legacy test drains exactly. */
  private static byte[] scriptRewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xF0;
    System.arraycopy(V3.scriptHash(), 0, account, 1, 28);
    return account;
  }

  private static Credential scriptCredential() {
    return new Credential(true, V3.scriptHash());
  }

  // ---- wire -------------------------------------------------------------------------------------

  /** Key 4 holding {@code certs}. */
  private static HierarchyWire.Field certificates(byte[]... certs) {
    return new HierarchyWire.Field(4, set(certs));
  }

  /** {@code reg_cert} {@code [7, credential, coin]}. */
  private static byte[] registration(byte[] credential, long deposit) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(7)
        .writeEncoded(credential)
        .writeUInt(deposit)
        .toByteArray();
  }

  /** Key 5: {@code {reward_account => coin}} withdrawals. */
  private static HierarchyWire.Field withdrawals(Object... accountAndCoin) {
    CborWriter w = new CborWriter().writeMapHeader(accountAndCoin.length / 2);
    for (int i = 0; i < accountAndCoin.length; i += 2) {
      w.writeBytes((byte[]) accountAndCoin[i]).writeUInt((Long) accountAndCoin[i + 1]);
    }
    return new HierarchyWire.Field(5, w.toByteArray());
  }

  /** A sub-transaction that registers the signing key's account. */
  private static byte[] subRegistering() {
    return signed(
        body(
            inputs(SUB_IN),
            outputs(SUB_COIN - KEY_DEPOSIT),
            certificates(registration(HierarchyWire.keyHashCredential(), KEY_DEPOSIT))));
  }

  /** A parent over {@code sub} that moves its own input and carries {@code extra}. */
  private static byte[] parentOver(byte[] sub, long outputDelta, HierarchyWire.Field... extra) {
    List<HierarchyWire.Field> fields = new ArrayList<>();
    fields.add(inputs(PARENT_IN));
    fields.add(outputs(PARENT_COIN - FEE + outputDelta));
    fields.add(fee(FEE));
    fields.addAll(List.of(extra));
    fields.add(subTransactions(sub));
    return signed(body(fields.toArray(HierarchyWire.Field[]::new)));
  }

  private static DijkstraTx.DecodedTransaction w42(byte[] tx) {
    return DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42);
  }

  // ---- state ------------------------------------------------------------------------------------

  /**
   * The live accounts: exactly {@code balances} are registered. An account a sub level registers
   * mid-batch is absent here — that absence is what the rule under test reads.
   */
  private static RewardAccountView accounts(Map<Credential, Long> balances) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>(credentials);
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : queried) {
          Long balance = balances.get(c);
          if (balance != null) {
            resolved.put(c, balance);
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  private static DijkstraLedgerValidator validator(RewardAccountView view) {
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(
            input -> java.util.Optional.ofNullable(HierarchyWire.utxo().get(input)), PP);
    validator.setCertState(CertState.EMPTY);
    validator.setRewardAccounts(view);
    return validator;
  }

  // ---- the defect -------------------------------------------------------------------------------

  /**
   * (−) The top level withdraws 0 from the account its sub-transaction just registered. The account
   * is missing from the original set, so non-legacy ENTITIES must refuse the hierarchy — before the
   * fix it validated.
   */
  @Test
  void aTopWithdrawalFromAnAccountRegisteredMidBatchIsRejected() {
    byte[] tx = parentOver(subRegistering(), 0, withdrawals(rewardAccount(), 0L));

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(accounts(Map.of())).validate(w42(tx)),
            "the top withdrawal's account is missing from the original set");
    assertTrue(
        rejected.getMessage().contains("WithdrawalAccountsMissingFromOriginal"),
        "the refusal must be the upstream membership error, was: " + rejected.getMessage());
  }

  /**
   * (+) The same 0-withdrawal from an account the chain already holds is accepted — the fix must
   * reject only the missing-original case, not every top-level withdrawal.
   */
  @Test
  void aTopWithdrawalFromAnOriginallyRegisteredAccountIsAccepted() {
    byte[] plainSub = signed(body(inputs(SUB_IN), outputs(SUB_COIN)));
    byte[] tx = parentOver(plainSub, 0, withdrawals(rewardAccount(), 0L));

    assertDoesNotThrow(
        () -> validator(accounts(Map.of(account(), 0L))).validate(w42(tx)),
        "a top-level withdrawal from an originally registered account stays valid");
  }

  /**
   * In Plutus legacy mode the batch bound covers the sub levels only, so a top-level withdrawal
   * from a mid-batch-registered account stays allowed. The V3 script is needed (the script
   * account's withdrawal purpose) and provided (the parent witness set), which is what forces
   * legacy mode; the script account itself drains exactly.
   */
  @Test
  void aTopWithdrawalFromAMidBatchAccountStaysAllowedInLegacyMode() {
    byte[] parentBody =
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE + SCRIPT_BALANCE),
            fee(FEE),
            withdrawals(rewardAccount(), 0L, scriptRewardAccount(), SCRIPT_BALANCE),
            subTransactions(subRegistering()));
    byte[] script = new CborWriter().writeBytes(V3.cbor()).toByteArray();
    byte[] tx =
        HierarchyWire.transaction(
            parentBody, witnessSet(parentBody, new HierarchyWire.Field(7, set(script))), null);

    assertDoesNotThrow(
        () -> validator(accounts(Map.of(scriptCredential(), SCRIPT_BALANCE))).validate(w42(tx)),
        "legacy mode judges the top level by exact drain against current state,"
            + " not by original membership");
  }
}
