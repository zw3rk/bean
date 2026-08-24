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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The <b>DRY-6 agreement pin</b> over the five phase-1 rules that {@code DijkstraLedgerValidator}
 * <em>mirrors</em> from Conway rather than calling: {@code requireMinUtxo}, {@code
 * requireValueSize}, {@code requireNetwork} (both halves — the withdrawal half only after the
 * drift fix below), {@code requireBodyNetworkId} and {@code requireCollateralInputs}.
 *
 * <p><b>The mirror was deliberately NOT merged.</b> The Conway originals are private in {@link
 * LedgerValidator} and bound into {@code applyTransaction}'s internal rule sequence between value
 * conservation and apply; the Dijkstra sub-transaction path must not call {@code applyTransaction}
 * (that would impose per-level conservation, which Dijkstra's aggregate conservation replaces).
 * Collapsing the pairs needs a public admission-rules seam in ledger-conway covering exactly the
 * set {@code applyTransaction} runs — consensus-adjacent churn this task declines. Until that seam
 * exists, THIS test is what keeps the five pairs from drifting: every subject is judged by three
 * arms — (i) the Conway <em>original</em> through the public {@link
 * LedgerValidator#applyTransaction} seam, (ii) the Dijkstra single-level delegation ({@link
 * DijkstraLedgerValidator#validate} without body key 23), and (iii) the Dijkstra <em>mirror</em>
 * ({@code requireLevelAdmissionRules}, reached by attaching a neutral conserving sub-transaction,
 * or by placing the subject in the sub level itself, where ONLY the mirror ever runs) — and all
 * three must return one verdict. Reject reasons are compared by KIND (the structured {@link
 * ConwayApplyTxErr} class when present, else the message's rule prefix before the per-arm tx id),
 * never by full message text.
 *
 * <p><b>Ordering (the review's "sub-tx path applies them in different order" note) — confirmed,
 * and harmless for outcomes.</b> Three call sites run the five in three different orders: the
 * admission path ({@code applyTransaction}: minUtxo, valueSize, collateral, exUnits, network,
 * bodyNetworkId), the block path ({@code applyBlockTransaction}: valueSize, collateral, ...,
 * network, bodyNetworkId, minUtxo) and the mirror ({@code requireLevelAdmissionRules}: minUtxo,
 * valueSize, network, bodyNetworkId, then top-level exUnits + collateral). Each of the five is a
 * pure per-transaction predicate over immutable decode state plus fixed pparams/networkId — no
 * validator state mutates until every rule has passed — so the rules commute for accept/reject and
 * for post-state. Order decides only WHICH reason surfaces first on a multi-violation transaction
 * (upstream's STS accumulates every failure, so the relative order of two rejections is free
 * there). This corpus is single-violation throughout, making the compared kinds order-independent.
 *
 * <p><b>The withdrawal half of {@code requireNetwork} — a real drift, found by this
 * investigation and since FIXED.</b> Conway's original also rejects a withdrawal whose reward
 * account is on the wrong network; the mirror used to check output addresses only, justified by
 * "a withdrawal at any level of a hierarchy is refused outright by requireNoUncheckedWithdrawals"
 * — stale since BEAN-AR-20260818-28 (43fa6139d) started ADMITTING a parent-level withdrawal on
 * the hierarchy path via the drain rule, which resolves credentials network-blind ({@code
 * Addresses.rewardAccountCredential} reads only the type nibble). A parent withdrawal from a
 * wrong-network reward account (registered credential, exact drain) was rejected single-level but
 * accepted the moment body key 23 was attached — an over-acceptance divergence between the two
 * arms (2026-08-24 DRY-6 investigation report). The mirror now carries Conway's withdrawal half;
 * the red/green flip is pinned by {@code Regression_dry6_wrong_network_withdrawal}, and the
 * three-arm agreement over that axis is pinned below (parent level; a sub level can never carry
 * an admitted withdrawal).
 *
 * <p>Scope notes: {@code requireCollateralInputs} has no sub-level subject (a {@code
 * sub_transaction_body} grammar-refuses collateral by presence — pinned by {@code
 * Regression_sub_tx_forbidden_keys_by_presence}), so its agreement is parent-level only. {@code
 * requireExUnits} is public and SHARED (the hierarchy path calls the Conway method), so it is not
 * one of the five and not pinned here. {@code requireValueSize}'s canonical re-encode boundary (a
 * value padded over the limit on the wire but canonically within it) is not drivable through
 * these strict decoders with canonical fixtures and is not covered.
 */
final class Phase1RuleMirrorAgreementTest {

  private static final int NETWORK = 0; // testnet

  /**
   * One parameter set with ALL five rules live at once (as in production): min-fee and max-size
   * off, {@code coinsPerUtxoByte = 5000} (min-UTxO about 1 ADA for the 39-byte fixture output),
   * {@code maxValSize = 5} (a 5-byte canonical coin sits exactly at the limit), {@code
   * maxCollateralInputs = 2}.
   */
  private static final ProtocolParams PP =
      new ProtocolParams(0, 0, 0, 0, 0, 5_000, Ratio.ZERO, 0, 5, 2, 0, 0);

  /** A coin whose canonical CBOR is exactly 5 bytes — at the {@code maxValSize} limit. */
  private static final long NEUTRAL_COIN = 2_000_000;

  /** A coin whose canonical CBOR is 9 bytes — over the {@code maxValSize} limit. */
  private static final long OVERSIZE_COIN = 5_000_000_000L;

  private static final byte[] ADDRESS = address(NETWORK);
  private static final byte[] PARENT_IN = DijkstraTestWire.filled(32, 0xA1);
  private static final byte[] NEUTRAL_SUB_IN = DijkstraTestWire.filled(32, 0xB2);
  private static final byte[] SUBJECT_IN = DijkstraTestWire.filled(32, 0xD4);

  /** The withdrawal-axis amount — the registered account's exact balance (the drain rule's ask). */
  private static final long WITHDRAWAL_COIN = 250_000;

  /**
   * One fixed reward-account view for every arm: the signing key's stake credential is registered
   * at exactly {@link #WITHDRAWAL_COIN}; anything else is unregistered. Non-withdrawal subjects
   * never consult it. Registration is by CREDENTIAL — deliberately network-blind, like production
   * ({@code Addresses.rewardAccountCredential} strips the network nibble) — which is exactly why
   * the drain rule cannot stand in for the withdrawal-network rule.
   */
  private static final RewardAccountView REWARD_ACCOUNTS =
      new RewardAccountView() {
        @Override
        public Accounts lookup(java.util.Collection<Credential> credentials) {
          Set<Credential> queried = new LinkedHashSet<>();
          Map<Credential, Long> resolved = new HashMap<>();
          for (Credential c : credentials) {
            if (c == null) {
              continue;
            }
            queried.add(c);
            if (c.equals(DijkstraTestWire.payCred())) {
              resolved.put(c, WITHDRAWAL_COIN);
            }
          }
          return new Accounts(queried, resolved, 1L);
        }

        @Override
        public long accountsVersion() {
          return 1L; // constant: these fixtures never advance the ledger under the validator
        }
      };

  // ---- requireMinUtxo <-> mirror (Babbage.validateOutputTooSmallUTxO) ----------------------

  @Test
  void minUtxoRuleAgreesUnderAndAtTheBoundary() {
    long minCoin = minUtxoBoundary();
    String reject = ConwayApplyTxErr.BabbageOutputTooSmall.class.getSimpleName();
    agreeOnParentSubject("min-UTxO one under (parent)", reject, ADDRESS, minCoin - 1, 0, -1);
    agreeOnParentSubject("min-UTxO exactly at (parent)", "ACCEPT", ADDRESS, minCoin, 0, -1);
    agreeOnSubSubject("min-UTxO one under (sub level)", reject, ADDRESS, minCoin - 1, -1);
  }

  /**
   * The exact rule threshold, self-consistently: the boundary coin (and the coin one under it)
   * encodes in the same 5-byte uint band as the seed, so the output's serialized size — what the
   * rule charges — is the same for all three.
   */
  private static long minUtxoBoundary() {
    long size = txOut(ADDRESS, 1_000_000).length;
    long minCoin = PP.minUtxo(size);
    assertEquals(
        size, txOut(ADDRESS, minCoin).length, "fixture: the boundary coin left the 5-byte band");
    assertTrue(minCoin - 1 > 0xFFFF, "fixture: minCoin-1 must stay a 5-byte uint");
    return minCoin;
  }

  // ---- requireValueSize <-> mirror (Alonzo.validateOutputTooBigUTxO) -----------------------

  @Test
  void valueSizeRuleAgreesAtAndOverTheLimit() {
    // Fixture sanity: the canonical coin encodings sit exactly at / over maxValSize = 5.
    assertEquals(5, new CborWriter().writeUInt(NEUTRAL_COIN).toByteArray().length);
    assertEquals(9, new CborWriter().writeUInt(OVERSIZE_COIN).toByteArray().length);
    String reject = ConwayApplyTxErr.OutputTooBig.class.getSimpleName();
    agreeOnParentSubject("value size over (parent)", reject, ADDRESS, OVERSIZE_COIN, 0, -1);
    agreeOnParentSubject("value size at limit (parent)", "ACCEPT", ADDRESS, NEUTRAL_COIN, 0, -1);
    agreeOnSubSubject("value size over (sub level)", reject, ADDRESS, OVERSIZE_COIN, -1);
  }

  // ---- requireNetwork <-> mirror, output half (Shelley.validateWrongNetwork) ---------------

  @Test
  void outputNetworkRuleAgreesOnWrongAndRightNetwork() {
    String reject = ConwayApplyTxErr.WrongNetwork.class.getSimpleName();
    agreeOnParentSubject("output wrong network (parent)", reject, address(1), NEUTRAL_COIN, 0, -1);
    agreeOnParentSubject("output right network (parent)", "ACCEPT", ADDRESS, NEUTRAL_COIN, 0, -1);
    agreeOnSubSubject("output wrong network (sub level)", reject, address(1), NEUTRAL_COIN, -1);
  }

  // ---- requireNetwork <-> mirror, withdrawal half (validateWrongNetworkWithdrawal) ---------
  // The drift this investigation found, now fixed — see the class javadoc. Parent level only:
  // a sub level's withdrawal is refused outright by requireNoUncheckedWithdrawals (#204).

  @Test
  void withdrawalNetworkRuleAgreesOnWrongAndRightNetwork() {
    // No structured payload on either side (like requireBodyNetworkId), so the kind is the
    // message's rule prefix. The withdrawal drains a registered account exactly, so the
    // network-blind drain rule passes on every arm and only the network rule decides.
    String reject = "withdrawal reward account on wrong network (1 != 0)";
    agreeOnParentWithdrawalSubject("withdrawal wrong network (parent)", reject, rewardAccount(1));
    agreeOnParentWithdrawalSubject(
        "withdrawal right network (parent)", "ACCEPT", rewardAccount(NETWORK));
  }

  // ---- requireBodyNetworkId <-> mirror (Alonzo.validateWrongNetworkInTxBody) ---------------

  @Test
  void bodyNetworkIdRuleAgreesOnWrongAndRightDeclaration() {
    // No structured payload on either side, so the kind is the message's rule prefix — identical
    // text in both implementations, with the differing per-arm tx ids stripped by reasonKind.
    String reject = "tx body on wrong network (1 != 0)";
    agreeOnParentSubject("body network_id wrong (parent)", reject, ADDRESS, NEUTRAL_COIN, 0, 1);
    agreeOnParentSubject("body network_id right (parent)", "ACCEPT", ADDRESS, NEUTRAL_COIN, 0, 0);
    agreeOnSubSubject("body network_id wrong (sub level)", reject, ADDRESS, NEUTRAL_COIN, 1);
  }

  // ---- requireCollateralInputs <-> mirror (Alonzo.validateTooManyCollateralInputs) ---------
  // Parent level only: a sub_transaction_body cannot carry collateral at all (grammar-refused).

  @Test
  void collateralCountRuleAgreesAtAndOverTheCap() {
    String reject = ConwayApplyTxErr.TooManyCollateralInputs.class.getSimpleName();
    agreeOnParentSubject("collateral over cap (parent)", reject, ADDRESS, NEUTRAL_COIN, 3, -1);
    agreeOnParentSubject("collateral at cap (parent)", "ACCEPT", ADDRESS, NEUTRAL_COIN, 2, -1);
  }

  // ---- the three-arm agreement runner -------------------------------------------------------

  /**
   * A parent-level subject: the same body content is judged standalone (arms i + ii — the Conway
   * originals) and with a neutral conserving sub-transaction attached (arm iii — the mirror, via
   * {@code requireLevelAdmissionRules(topLevel=true)}).
   */
  private static void agreeOnParentSubject(
      String label, String expected, byte[] outAddr, long coin, int collateralCount, int netKey) {
    byte[] standalone = tx(topBody(PARENT_IN, outAddr, coin, collateralCount, netKey, List.of()));
    byte[] neutralSub = tx(subBody(NEUTRAL_SUB_IN, ADDRESS, NEUTRAL_COIN, -1));
    byte[] hierarchy =
        tx(topBody(PARENT_IN, outAddr, coin, collateralCount, netKey, List.of(neutralSub)));
    assertAllThreeArmsAgree(label, expected, standalone, hierarchy, utxo(coin, NEUTRAL_COIN));
  }

  /**
   * A parent-level WITHDRAWAL subject: the parent withdraws {@link #WITHDRAWAL_COIN} into its
   * output (input {@code NEUTRAL_COIN} + withdrawal == output, fee 0) from {@code account}, whose
   * credential is registered at exactly that balance on every arm — so the drain rule passes
   * everywhere and only the network rule decides the verdict.
   */
  private static void agreeOnParentWithdrawalSubject(
      String label, String expected, byte[] account) {
    long outCoin = NEUTRAL_COIN + WITHDRAWAL_COIN;
    byte[] standalone =
        tx(topBody(PARENT_IN, ADDRESS, outCoin, 0, -1, account, WITHDRAWAL_COIN, List.of()));
    byte[] neutralSub = tx(subBody(NEUTRAL_SUB_IN, ADDRESS, NEUTRAL_COIN, -1));
    byte[] hierarchy =
        tx(
            topBody(
                PARENT_IN,
                ADDRESS,
                outCoin,
                0,
                -1,
                account,
                WITHDRAWAL_COIN,
                List.of(neutralSub)));
    assertAllThreeArmsAgree(
        label, expected, standalone, hierarchy, utxo(NEUTRAL_COIN, NEUTRAL_COIN));
  }

  /**
   * A sub-level subject: the content is judged standalone (arms i + ii) and as a sub-transaction
   * under a neutral parent (arm iii — the mirror via {@code
   * requireLevelAdmissionRules(topLevel=false)}, the only code that ever judges a sub level).
   */
  private static void agreeOnSubSubject(
      String label, String expected, byte[] outAddr, long coin, int netKey) {
    byte[] standalone = tx(topBody(SUBJECT_IN, outAddr, coin, 0, netKey, List.of()));
    byte[] subjectSub = tx(subBody(SUBJECT_IN, outAddr, coin, netKey));
    byte[] hierarchy =
        tx(topBody(PARENT_IN, ADDRESS, NEUTRAL_COIN, 0, -1, List.of(subjectSub)));
    assertAllThreeArmsAgree(label, expected, standalone, hierarchy, utxo(NEUTRAL_COIN, coin));
  }

  private static void assertAllThreeArmsAgree(
      String label,
      String expected,
      byte[] standaloneTx,
      byte[] hierarchyTx,
      Map<Transaction.Input, UtxoEntry> utxo) {
    String conway = conwayOriginalVerdict(standaloneTx, utxo);
    assertEquals(
        expected,
        conway,
        label + ": the Conway ORIGINAL's verdict moved — re-derive the corpus before this pin");
    assertEquals(
        conway,
        dijkstraVerdict(standaloneTx, utxo),
        label + ": the Dijkstra single-level delegation disagrees with the Conway original");
    assertEquals(
        conway,
        dijkstraVerdict(hierarchyTx, utxo),
        label + ": the Dijkstra hierarchy MIRROR disagrees with the Conway original (DRY-6 drift)");
  }

  /** Arm (i): the Conway original, driven through the public applyTransaction seam. */
  private static String conwayOriginalVerdict(byte[] tx, Map<Transaction.Input, UtxoEntry> utxo) {
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(tx);
    // applyTransaction mutates its map on accept, so every arm gets a fresh copy.
    LedgerValidator validator = new LedgerValidator(new HashMap<>(utxo), PP, NETWORK);
    validator.setRewardAccounts(REWARD_ACCOUNTS);
    return verdict(() -> validator.applyTransaction(decoded.body(), decoded.witnessSet()));
  }

  /** Arms (ii)/(iii): the Dijkstra validator — the tx bytes decide which path runs. */
  private static String dijkstraVerdict(byte[] tx, Map<Transaction.Input, UtxoEntry> utxo) {
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(DijkstraTestWire.viewOf(utxo), PP, NETWORK);
    validator.setRewardAccounts(REWARD_ACCOUNTS);
    return verdict(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  private static String verdict(Runnable validation) {
    try {
      validation.run();
      return "ACCEPT";
    } catch (ValidationException reject) {
      return reject
          .structuredError()
          .map(err -> err.getClass().getSimpleName())
          .orElseGet(() -> reasonKind(reject.getMessage()));
    }
  }

  /** The reject reason's KIND for unstructured rejects: the message up to the per-arm tx id. */
  private static String reasonKind(String message) {
    int cut = message.indexOf(" in tx ");
    return cut < 0 ? message : message.substring(0, cut);
  }

  // ---- fixtures ------------------------------------------------------------------------------

  /**
   * Every input any arm can resolve: the parent's, the neutral sub's, the sub subject's, and the
   * three possible collateral inputs (collateral is resolved but never spent on these paths).
   */
  private static Map<Transaction.Input, UtxoEntry> utxo(long parentCoin, long subjectCoin) {
    Map<Transaction.Input, UtxoEntry> utxo = DijkstraTestWire.mutableUtxo();
    utxo.put(new Transaction.Input(PARENT_IN, 0), entry(parentCoin));
    utxo.put(new Transaction.Input(NEUTRAL_SUB_IN, 0), entry(NEUTRAL_COIN));
    utxo.put(new Transaction.Input(SUBJECT_IN, 0), entry(subjectCoin));
    for (int i = 0; i < 3; i++) {
      utxo.put(new Transaction.Input(collateralIn(i), 0), entry(NEUTRAL_COIN));
    }
    return utxo;
  }

  private static UtxoEntry entry(long coin) {
    return new UtxoEntry(coin, DijkstraTestWire.payCred(), MultiAsset.EMPTY);
  }

  private static byte[] collateralIn(int i) {
    return DijkstraTestWire.filled(32, 0xC0 + i);
  }

  /** Wrap a raw body into a self-witnessed 3-element transaction / sub-transaction. */
  private static byte[] tx(byte[] rawBody) {
    return DijkstraTestWire.tx3(
        rawBody,
        DijkstraTestWire.vkeyWitnessSet(
            DijkstraTestWire.vkey(), DijkstraTestWire.bodyId(rawBody)));
  }

  /** The withdrawal-free form — every axis except the withdrawal one uses this. */
  private static byte[] topBody(
      byte[] inputTxId,
      byte[] outAddr,
      long coin,
      int collateralCount,
      int netKey,
      List<byte[]> subs) {
    return topBody(inputTxId, outAddr, coin, collateralCount, netKey, null, 0, subs);
  }

  /**
   * A top-level body {0: inputs, 1: outputs, 2: fee 0[, 5: withdrawals][, 13: collateral][, 15:
   * network_id][, 23: sub_transactions]} — fee 0 keeps single-violation conservation trivial
   * (input coin [+ withdrawal] == output coin per level). {@code withdrawalAccount == null} omits
   * key 5; {@code netKey < 0} omits key 15; {@code collateralCount == 0} omits key 13.
   */
  private static byte[] topBody(
      byte[] inputTxId,
      byte[] outAddr,
      long coin,
      int collateralCount,
      int netKey,
      byte[] withdrawalAccount,
      long withdrawal,
      List<byte[]> subs) {
    int keys =
        3
            + (withdrawalAccount != null ? 1 : 0)
            + (collateralCount > 0 ? 1 : 0)
            + (netKey >= 0 ? 1 : 0)
            + (subs.isEmpty() ? 0 : 1);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(keys)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(outAddr, coin))
            .writeUInt(2)
            .writeUInt(0);
    if (withdrawalAccount != null) {
      w.writeUInt(5).writeMapHeader(1).writeBytes(withdrawalAccount).writeUInt(withdrawal);
    }
    if (collateralCount > 0) {
      w.writeUInt(13).writeTag(258).writeArrayHeader(collateralCount);
      for (int i = 0; i < collateralCount; i++) {
        w.writeArrayHeader(2).writeBytes(collateralIn(i)).writeUInt(0);
      }
    }
    if (netKey >= 0) {
      w.writeUInt(15).writeUInt(netKey);
    }
    if (!subs.isEmpty()) {
      w.writeUInt(23).writeTag(258).writeArrayHeader(subs.size());
      for (byte[] sub : subs) {
        w.writeEncoded(sub);
      }
    }
    return w.toByteArray();
  }

  /** A sub_transaction_body {0: inputs, 1: outputs[, 15: network_id]} — no fee, no collateral. */
  private static byte[] subBody(byte[] inputTxId, byte[] outAddr, long coin, int netKey) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(netKey >= 0 ? 3 : 2)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(outAddr, coin));
    if (netKey >= 0) {
      w.writeUInt(15).writeUInt(netKey);
    }
    return w.toByteArray();
  }

  /** A transaction output {0: address, 1: coin} — 39 bytes for a 5-byte coin. */
  private static byte[] txOut(byte[] outAddr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(outAddr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A 29-byte CIP-19 payment address (type 0 key/key) on the given network. */
  private static byte[] address(int networkId) {
    byte[] a = DijkstraTestWire.filled(29, 0x11);
    a[0] = (byte) (networkId & 0x0F);
    return a;
  }

  /**
   * A type-14 (key) reward account {@code 0xE<net> || stake key hash} over the SIGNING key, so the
   * withdrawal is witnessed and its credential matches {@link #REWARD_ACCOUNTS}' registration for
   * either network nibble.
   */
  private static byte[] rewardAccount(int networkNibble) {
    byte[] account = new byte[29];
    account[0] = (byte) (0xE0 | (networkNibble & 0x0F));
    System.arraycopy(Blake2b.hash224(DijkstraTestWire.vkey()), 0, account, 1, 28);
    return account;
  }
}
