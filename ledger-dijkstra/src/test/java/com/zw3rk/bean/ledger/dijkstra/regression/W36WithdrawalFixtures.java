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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Shared fixtures for the {@code prototype-2026w36} partial-withdrawal regressions (finding 2).
 *
 * <p>Every transaction built here is a <b>standalone</b> Dijkstra transaction (3-element array, no
 * sub-transactions) carrying one spending input, one output, a fee and one withdrawal, balanced so
 * that {@code in + withdrawal == out + fee} for any declared withdrawal. That isolates the
 * withdrawal rule: nothing else in the body can decide the verdict.
 *
 * <p>Bodies are decoded under an <b>explicit</b> {@link LeiosPrototype}, never by arming the
 * process-global switch — arming is one-shot per process and a conflicting re-arm throws, so the
 * dual-generation tests follow the {@code Regression_w36_top_level_body_keys_and_account_intervals}
 * parameter-threading pattern instead.
 */
final class W36WithdrawalFixtures {

  private W36WithdrawalFixtures() {}

  /** The signing seed every fixture uses; its key owns both the input and the reward account. */
  static final byte[] SEED = filled(32, 0x42);

  /**
   * A SECOND signing seed. Every fixture witness set carries both signatures, so a test can name a
   * reward account the fixture still authorises but the account view does not hold — otherwise
   * UTXOW's missing-vkey check (which runs before the withdrawal rule) decides the verdict and the
   * test measures the wrong rule.
   */
  static final byte[] ALT_SEED = filled(32, 0x24);

  /** A plain 29-byte output address (payment-only), enough for conservation to be computed. */
  static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  /** The reward-account balance every fixture funds. */
  static final long BALANCE = 250_000L;

  static final long INPUT_COIN = 1_000_000L;
  static final long FEE = 300_000L;

  static byte[] vkey() {
    return Ed25519.derivePublicKey(SEED);
  }

  static byte[] altVkey() {
    return Ed25519.derivePublicKey(ALT_SEED);
  }

  /** The key-hash reward credential the SECOND key controls — never registered by the fixtures. */
  static Credential altRewardCredential() {
    return Credential.keyHash(Blake2b.hash224(altVkey()));
  }

  /** {@code 0xE0 || Blake2b-224(altVkey)} — a witnessed but unregistered testnet reward account. */
  static byte[] altRewardAccount() {
    return rewardAccount(0xE0, Blake2b.hash224(altVkey()));
  }

  /** The same account with a MAINNET header nibble — a foreign-network reward account. */
  static byte[] altRewardAccountOnMainnet() {
    return rewardAccount(0xE1, Blake2b.hash224(altVkey()));
  }

  /** The fixture's OWN (registered) account, addressed on the wrong network. */
  static byte[] keyRewardAccountOnMainnet() {
    return rewardAccount(0xE1, Blake2b.hash224(vkey()));
  }

  /** The key-hash reward credential the vkey controls. */
  static Credential keyRewardCredential() {
    return Credential.keyHash(Blake2b.hash224(vkey()));
  }

  /** {@code 0xE0 || Blake2b-224(vkey)} — a testnet key-credential reward account. */
  static byte[] keyRewardAccount() {
    return rewardAccount(0xE0, Blake2b.hash224(vkey()));
  }

  /** {@code 0xF0 || scriptHash} — a testnet SCRIPT-credential reward account. */
  static byte[] scriptRewardAccount(byte[] scriptHash) {
    return rewardAccount(0xF0, scriptHash);
  }

  static Credential scriptRewardCredential(byte[] scriptHash) {
    return new Credential(true, scriptHash);
  }

  private static byte[] rewardAccount(int header, byte[] hash) {
    byte[] account = new byte[29];
    account[0] = (byte) header;
    System.arraycopy(hash, 0, account, 1, 28);
    return account;
  }

  /** A well-formed Plutus V3 script, distinct per {@code marker}; its hash is what matters here. */
  static WitnessSet.PlutusScript plutusV3(int marker) {
    // NDC-2: well-formed (UTXOW script well-formedness deserialises every witness script) and
    // distinct per marker: (program 1.0.0 (con integer marker)).
    UplcAst.Program program =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Constant(
                new UplcAst.Const.IntegerValue(java.math.BigInteger.valueOf(marker))));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(program)).toByteArray());
  }

  /**
   * A standalone Dijkstra transaction withdrawing {@code withdrawal} from {@code rewardAccount}.
   *
   * <p>consumed = {@link #INPUT_COIN} + withdrawal; produced = (INPUT_COIN − FEE + withdrawal) +
   * FEE — balanced for any declared amount, so conservation never decides the verdict.
   */
  static byte[] withdrawalTx(byte[] input, byte[] rewardAccount, long withdrawal) {
    return withdrawalTx(input, rewardAccount, withdrawal, List.of(), List.of());
  }

  /** As above, with witness-set Plutus scripts and/or reference inputs. */
  static byte[] withdrawalTx(
      byte[] input,
      byte[] rewardAccount,
      long withdrawal,
      List<WitnessSet.PlutusScript> witnessScripts,
      List<Transaction.Input> referenceInputs) {
    byte[] rawBody =
        body(input, INPUT_COIN - FEE + withdrawal, FEE, rewardAccount, withdrawal, referenceInputs);
    return tx3(rawBody, witnessSet(bodyId(rawBody), witnessScripts));
  }

  /** {@code transaction_body} {0: inputs, 1: outputs, 2: fee, 5: withdrawals, 18: ref inputs}. */
  private static byte[] body(
      byte[] input,
      long outCoin,
      long fee,
      byte[] rewardAccount,
      long withdrawal,
      List<Transaction.Input> referenceInputs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(referenceInputs.isEmpty() ? 4 : 5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(ADDRESS, outCoin))
            .writeUInt(2)
            .writeUInt(fee)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeBytes(rewardAccount)
            .writeUInt(withdrawal);
    if (!referenceInputs.isEmpty()) {
      w.writeUInt(18).writeTag(258).writeArrayHeader(referenceInputs.size());
      for (Transaction.Input in : referenceInputs) {
        w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
      }
    }
    return w.toByteArray();
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** The Dijkstra 3-element standalone shape {@code [body, witness_set, auxiliary_data]}. */
  private static byte[] tx3(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  /** Both vkey witnesses over the body id, with no Plutus scripts. */
  static byte[] witnessSet(byte[] bodyId) {
    return witnessSet(bodyId, List.of());
  }

  /** Both vkey witnesses over the body id, plus the (optional) Plutus V3 scripts at key 7. */
  private static byte[] witnessSet(byte[] bodyId, List<WitnessSet.PlutusScript> scripts) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(scripts.isEmpty() ? 1 : 2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(vkey())
            .writeBytes(Ed25519.sign(SEED, bodyId))
            .writeArrayHeader(2)
            .writeBytes(altVkey())
            .writeBytes(Ed25519.sign(ALT_SEED, bodyId));
    if (!scripts.isEmpty()) {
      w.writeUInt(7).writeTag(258).writeArrayHeader(scripts.size());
      for (WitnessSet.PlutusScript script : scripts) {
        w.writeBytes(script.cbor());
      }
    }
    return w.toByteArray();
  }

  /**
   * A Dijkstra <b>hierarchy</b>: one parent carrying a single inert sub-transaction and a
   * parent-level withdrawal of {@code withdrawal}.
   *
   * <p>consumed = parent {@link #INPUT_COIN} + sub {@code SUB_COIN} + withdrawal; produced =
   * (INPUT_COIN − FEE + withdrawal) parent out + SUB_COIN sub out + FEE — balanced for any declared
   * withdrawal, exactly as {@code Regression_ar19_hierarchy_withdrawal_sequences_into_pass} does.
   */
  static byte[] hierarchyWithParentWithdrawal(
      byte[] parentIn, byte[] subIn, byte[] rewardAccount, long withdrawal) {
    return hierarchyWithParentWithdrawal(parentIn, subIn, rewardAccount, withdrawal, List.of());
  }

  /**
   * As above, with {@code parentReferenceInputs} on the PARENT body (key 18). Reference inputs are
   * read, never spent, so they leave the aggregate conservation identity untouched.
   */
  static byte[] hierarchyWithParentWithdrawal(
      byte[] parentIn,
      byte[] subIn,
      byte[] rewardAccount,
      long withdrawal,
      List<Transaction.Input> parentReferenceInputs) {
    byte[] subBody = subBody(subIn, SUB_COIN);
    byte[] sub = tx3(subBody, witnessSet(bodyId(subBody), List.of()));
    byte[] rawBody =
        parentBody(
            parentIn,
            INPUT_COIN - FEE + withdrawal,
            FEE,
            rewardAccount,
            withdrawal,
            parentReferenceInputs,
            List.of(sub));
    return tx3(rawBody, witnessSet(bodyId(rawBody), List.of()));
  }

  /** The coin a hierarchy fixture's sub-transaction moves (in and straight back out). */
  static final long SUB_COIN = 400_000L;

  /** {@code sub_transaction_body} {0: inputs, 1: outputs} — no fee key at this level. */
  private static byte[] subBody(byte[] input, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(ADDRESS, coin))
        .toByteArray();
  }

  /** A parent body with key 5 (withdrawals), optional key 18 (refs) and key 23 (sub-txs). */
  private static byte[] parentBody(
      byte[] input,
      long outCoin,
      long fee,
      byte[] rewardAccount,
      long withdrawal,
      List<Transaction.Input> referenceInputs,
      List<byte[]> subTxs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(referenceInputs.isEmpty() ? 5 : 6)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(ADDRESS, outCoin))
            .writeUInt(2)
            .writeUInt(fee)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeBytes(rewardAccount)
            .writeUInt(withdrawal);
    if (!referenceInputs.isEmpty()) {
      w.writeUInt(18).writeTag(258).writeArrayHeader(referenceInputs.size());
      for (Transaction.Input in : referenceInputs) {
        w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
      }
    }
    w.writeUInt(23).writeTag(258).writeArrayHeader(subTxs.size());
    for (byte[] subTx : subTxs) {
      w.writeEncoded(subTx);
    }
    return w.toByteArray();
  }

  /** A UTxO funding a hierarchy: {@link #INPUT_COIN} at the parent input, SUB_COIN at the sub's. */
  static Map<Transaction.Input, UtxoEntry> hierarchyUtxo(byte[] parentIn, byte[] subIn) {
    Map<Transaction.Input, UtxoEntry> utxo = fundedUtxo(parentIn);
    utxo.put(
        new Transaction.Input(subIn, 0),
        new UtxoEntry(SUB_COIN, keyRewardCredential(), MultiAsset.EMPTY));
    return utxo;
  }

  /** A SUB-level entry ({@link #SUB_COIN}) carrying {@code script} as its reference script. */
  static UtxoEntry subEntryWithReferenceScript(WitnessSet.PlutusScript script) {
    return new UtxoEntry(SUB_COIN, keyRewardCredential(), MultiAsset.EMPTY, script);
  }

  static byte[] bodyId(byte[] rawBody) {
    return Blake2b.hash256(rawBody);
  }

  static DijkstraTx.DecodedTransaction decode(byte[] tx, LeiosPrototype prototype) {
    return DijkstraTx.decodeTransaction(tx, prototype);
  }

  /** A validator over {@code utxo} with {@code view} wired as the live reward-account state. */
  static DijkstraLedgerValidator validator(
      Map<Transaction.Input, UtxoEntry> utxo, RewardAccountView view) {
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)));
    validator.setRewardAccounts(view);
    return validator;
  }

  /**
   * As {@link #validator}, but discriminating reward/output addresses against {@code networkId}.
   */
  static DijkstraLedgerValidator validatorOnNetwork(
      Map<Transaction.Input, UtxoEntry> utxo, RewardAccountView view, int networkId) {
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)), null, networkId);
    validator.setRewardAccounts(view);
    return validator;
  }

  /** A UTxO holding {@link #INPUT_COIN} at each of {@code inputs}, paid to the fixture key. */
  static Map<Transaction.Input, UtxoEntry> fundedUtxo(byte[]... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (byte[] input : inputs) {
      utxo.put(
          new Transaction.Input(input, 0),
          new UtxoEntry(INPUT_COIN, keyRewardCredential(), MultiAsset.EMPTY));
    }
    return utxo;
  }

  /** An entry that carries {@code script} as its reference script (so refScriptSize > 0). */
  static UtxoEntry withReferenceScript(WitnessSet.PlutusScript script) {
    return new UtxoEntry(INPUT_COIN, keyRewardCredential(), MultiAsset.EMPTY, script);
  }

  /** A fixed {@link RewardAccountView}: listed credentials are registered, anything else is not. */
  static RewardAccountView registeredAccounts(Map<Credential, Long> balances) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        LinkedHashSet<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          if (c == null) {
            continue;
          }
          queried.add(c);
          Long balance = balances.get(c);
          if (balance != null) {
            resolved.put(c, balance);
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L; // constant: the fixture never advances the ledger under the validator
      }
    };
  }

  static List<Transaction.Input> refs(byte[]... inputs) {
    List<Transaction.Input> list = new ArrayList<>(inputs.length);
    for (byte[] input : inputs) {
      list.add(new Transaction.Input(input, 0));
    }
    return List.copyOf(list);
  }

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
