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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.node.leios.LeiosCertRbParkedException;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>A boot replay must not judge an old CertRB against tip-time accounts.</b>
 *
 * <h2>The defect</h2>
 *
 * On the fold path Gate B reads the reward-account and certificate views LIVE. In the live follow
 * that is the CertRB parent's state: the σ tracker is the last sink of the fan-out. A from-genesis
 * boot is different. {@code FromGenesisCertStateReplay} re-folds the tracker to the chain-store
 * tip, then {@code SettledSinkReplay} replays the settled range through Gate B, so older CertRBs
 * are judged against TIP accounts.
 *
 * <p>Magic 164, 2026-11-02, real transactions (below, verbatim): {@code f1f4e2f6} (entry 687 of EB
 * {@code 1dfa57b46b8d}, announced at slot 1337343, certified at 1337377) pays a direct deposit
 * (body key 25) into stake account {@code e0844a34…}. {@code b7cdf8d2} (1337124) deregistered it,
 * {@code 5a1f3555} (1337211) re-registered it, and {@code a69378bc} (1338362, AFTER the CertRB)
 * deregistered it again. The live fold judged the closure clean; after a restart the boot replay
 * judged it against the tip and recorded {@code GATE-B DISAGREEMENT DirectDepositAccountsMissing} —
 * a false alarm. The rule itself is correct.
 *
 * <h2>The pin</h2>
 *
 * When the account state is at or past the certifying slot, a failure that depended on it is {@code
 * UNJUDGED_ACCOUNT_STATE_AHEAD}: counted on its own, never a DISAGREEMENT, and the closure still
 * folds. A tracker behind the CertRB keeps the gate's teeth, and so does a UTxO failure.
 *
 * <p>Harness: the account states are bean's own {@link RewardAccountView.Overlay} folding the real
 * certificate transactions in chain order. The UTxO holds {@code b7cdf8d2#0} verbatim and {@code
 * af164f47#0}, whose coin is reconstructed from f1f4e2f6's balance (inputs = output + fee +
 * deposit). The closure is a plain synthetic spend (entry 0, reads no account state) and then
 * f1f4e2f6; none of the other 803 entries is needed. The plain spend is what makes the σ-shaped
 * sibling sink's consultation discriminating: re-validated after the UTxO fold, it fails {@code
 * BadInputsUTxO} first — a DISAGREEMENT unless the sibling is served the first verdict.
 */
final class Regression_gateb_account_state_ahead_is_unjudged {

  // ---- the real magic-164 transactions (block_transaction form, as the closure carries them) ----

  private static final String DEREG_B7CDF8D2 =
      "84aa00d90102818258200422da720f9902c5d5278d201a4c2948f0044de149b34dd08ad070092d74"
          + "906c030181a200583900feaaa6e10829610542e1b187420f83596838c3eacedc646334030b04844a"
          + "3464993ab60bec111511a3ae5cae644d144725387fcde7d4cf18011a2b43c8b3021a0002cbba04d9"
          + "01028283088200581c844a3464993ab60bec111511a3ae5cae644d144725387fcde7d4cf181a001e"
          + "848083088201581c1fd0190f1816f66a28208ce5836f64f54d99bdc2a088fee8e14547ed1a001e84"
          + "8005a1581de0844a3464993ab60bec111511a3ae5cae644d144725387fcde7d4cf181a004c4b400b"
          + "582082610a219f22d2f944a7c90d75216b2aa4d25a26bedbb3f3d9506c9c26c52f0a0dd901028182"
          + "58204cef041f258f35c13653a353b91bdaf9dc54218b074121e5e2ba33081d0cba1f000f0010a200"
          + "583900feaaa6e10829610542e1b187420f83596838c3eacedc646334030b04844a3464993ab60bec"
          + "111511a3ae5cae644d144725387fcde7d4cf18011b000000012514f086111a00043197a300d90102"
          + "828258201215ba34ff75661c5ea49cb6b963b4d6478b5afcdae1e5d0b56de6a7ddcf57bb58403d11"
          + "2d702e920524084fd0b75d1d692f9cdb7dda3ca7ba17600fec54267c29cc623bb6bf18a19683bc71"
          + "3d2308f2b3aaed64df2af42ead41c930e363e4b1b10582582073a0e5f6eea376fc37c5c8514103ba"
          + "06d4fc262c3dbc4a8541252ab5f7eb6496584089db17680944cd7bc6d86a93381c55a04a2bfef59a"
          + "bfcd4bcf3c7fbd62dce625f4eebacd6e76e4bdd84474d18dedddb86b72a4b8d1e62c91c207b8cb72"
          + "f2ac0305a18202018203821902261a0001136e08d901028146450100002499f6f5";

  private static final String REREG_5A1F3555 =
      "84a500d90102818258200422da720f9902c5d5278d201a4c2948f0044de149b34dd08ad070092d74"
          + "906c020181a200583900feaaa6e10829610542e1b187420f83596838c3eacedc646334030b04844a"
          + "3464993ab60bec111511a3ae5cae644d144725387fcde7d4cf18011a2a9c1c9d021a00029f1104d9"
          + "01028183078200581c844a3464993ab60bec111511a3ae5cae644d144725387fcde7d4cf181a001e"
          + "84800f00a100d90102828258201215ba34ff75661c5ea49cb6b963b4d6478b5afcdae1e5d0b56de6"
          + "a7ddcf57bb58402498ffb1210483b1525d35c2a6a870a94af67cd02137695fc72ee1f9cd284d4a19"
          + "0e60035c0f17d332fee6e7f79d5b81a66e3239c16d39ae54564c3356221a0882582073a0e5f6eea3"
          + "76fc37c5c8514103ba06d4fc262c3dbc4a8541252ab5f7eb64965840440d8d0fefc6d1a6f0bedcfb"
          + "5e59eeb34f911add932dabdcb1ab13a90392c15da774023bd3c0f7c10888afc36dce048dbd66e8de"
          + "11a1e9959ddb0f79e1c1e505f6f5";

  private static final String DEPOSIT_F1F4E2F6 =
      "84a500d9010282825820af164f47e9b152baa1145201c24687ba9e4966f7b5ef272c6a6491fcf2cf"
          + "029c00825820b7cdf8d2a463a3e085c92e67985f512461697f4128827e3768b04b1494916f040001"
          + "81a200583900feaaa6e10829610542e1b187420f83596838c3eacedc646334030b04844a3464993a"
          + "b60bec111511a3ae5cae644d144725387fcde7d4cf18011a2b3e9018021a000293090f001819a158"
          + "1de0844a3464993ab60bec111511a3ae5cae644d144725387fcde7d4cf181a004c4b40a100d90102"
          + "818258201215ba34ff75661c5ea49cb6b963b4d6478b5afcdae1e5d0b56de6a7ddcf57bb5840086e"
          + "d3ddf3e080b0949ad10ddf24f5c27dce1d74171d304eaffbef9fa3d77dbdc01dbc2ad11308c7d97d"
          + "8c6cc3faa51b74a2ee25618a69410f5e62c27cd42c03f6f5";

  private static final String DEREG_A69378BC =
      "84aa00d9010281825820bfb7864c96e9c622053b6c8095319488f0db968b2abc4d677282543843f7"
          + "8db4010181a200583900feaaa6e10829610542e1b187420f83596838c3eacedc646334030b04844a"
          + "3464993ab60bec111511a3ae5cae644d144725387fcde7d4cf18011a00f1451e021a0002dee204d9"
          + "01028383088200581c844a3464993ab60bec111511a3ae5cae644d144725387fcde7d4cf181a001e"
          + "848083088201581c1fd0190f1816f66a28208ce5836f64f54d99bdc2a088fee8e14547ed1a001e84"
          + "8083088201581c764b47e4d1f4ac03ff818588db686cc0e7f1b7fbf702bdccaeb0feb01a001e8480"
          + "05a1581de0844a3464993ab60bec111511a3ae5cae644d144725387fcde7d4cf181a004c4b400b58"
          + "205748feba6fbb87b0c2433c95dbca2f0f2153455031c481bb3f58dba225be208e0dd90102818258"
          + "20dac250a5629c8b6f5d76349588ae5b7fd1762ca6523057748d5aa14762682b94000f0010a20058"
          + "3900feaaa6e10829610542e1b187420f83596838c3eacedc646334030b04844a3464993ab60bec11"
          + "1511a3ae5cae644d144725387fcde7d4cf18011b0000000124a43680111a00044e53a400d9010282"
          + "8258201215ba34ff75661c5ea49cb6b963b4d6478b5afcdae1e5d0b56de6a7ddcf57bb584087e8a6"
          + "8a9c6f38293a81a1459d06e691b1503ec8177c8f2124b41e93e3c79c96b7d6f7e21ea03bbdd18811"
          + "bcb35844f399248694decfa087bb3b6a6ad31fce0182582073a0e5f6eea376fc37c5c8514103ba06"
          + "d4fc262c3dbc4a8541252ab5f7eb64965840e7418024896414956dc28ca06e04e9b862d4cc36276a"
          + "d6fe44b781afda7398c3bfeec4e2538a9248f433be6433509a9f2e31a400a38eef0bcbf18779b227"
          + "5c0805a38200008200821902261a0001136e8202018203821902261a0001136e820202820082190e"
          + "731a0010646907d9010281581e581c01010025333573466e1d2000375a6ae84d5d11aab9e3754002"
          + "2930b108d901028146450100002499f6f5";

  /** The base address every one of these transactions pays (payment feaaa6e1…, stake 844a34…). */
  private static final byte[] ADDRESS =
      hex(
          "00feaaa6e10829610542e1b187420f83596838c3eacedc646334030b04844a3464993ab60bec111511"
              + "a3ae5cae644d144725387fcde7d4cf18");

  private static final byte[] TX_B7CDF8D2 =
      hex("b7cdf8d2a463a3e085c92e67985f512461697f4128827e3768b04b1494916f04");
  private static final byte[] TX_AF164F47 =
      hex("af164f47e9b152baa1145201c24687ba9e4966f7b5ef272c6a6491fcf2cf029c");

  /** b7cdf8d2#0, verbatim from that transaction's outputs. */
  private static final long B7CDF8D2_0_COIN = 725_862_579;

  /** af164f47#0: f1f4e2f6's output 725,520,408 + fee 168,713 + deposit 5,000,000 − b7cdf8d2#0. */
  private static final long AF164F47_0_COIN =
      725_520_408L + 168_713L + 5_000_000L - B7CDF8D2_0_COIN;

  private static final Credential STAKE_844A =
      Credential.keyHash(hex("844a3464993ab60bec111511a3ae5cae644d144725387fcde7d4cf18"));
  private static final Credential SCRIPT_1FD0 =
      Credential.scriptHash(hex("1fd0190f1816f66a28208ce5836f64f54d99bdc2a088fee8e14547ed"));
  private static final Credential SCRIPT_764B =
      Credential.scriptHash(hex("764b47e4d1f4ac03ff818588db686cc0e7f1b7fbf702bdccaeb0feb0"));

  private static final long ANNOUNCE_SLOT = 1_337_343;
  private static final long CERT_SLOT = 1_337_377;
  private static final byte[] EB_HASH =
      hex("1dfa57b46b8d14e862b03519218c7277dc0d8babca53659acc06d8bb69a7f38c");

  /** The synthetic plain spend's key and the output it spends. */
  private static final byte[] SEED = filled(32, 0x42);

  private static final byte[] PLAIN_INPUT = filled(32, 0x11);
  private static final long PLAIN_COIN = 1_170_000;
  private static final long PLAIN_FEE = 170_000;

  /** The synthetic withdrawal's input, and what it withdraws from the synthetic key's account. */
  private static final byte[] WITHDRAW_INPUT = filled(32, 0x12);

  private static final long WITHDRAWN = 1_000_000;

  @BeforeEach
  void armW42() {
    // Magic 164's generation: a closure entry is a W42 block_transaction and key 25 is applied.
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W42);
  }

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  /** (1) The live fold's view: accounts after b7cdf8d2 + 5a1f3555, tracker at the parent. */
  @Test
  void aDepositIntoTheReRegisteredAccountFolds(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir, true)) {
      Harness h =
          new Harness(
              LedgerHandle.base(store),
              accountsAfter(DEREG_B7CDF8D2, REREG_5A1F3555),
              point(1_337_376));
      h.replayCertBlock();

      assertEquals(0, h.divergence.count(LeiosClosureDivergence.Kind.DISAGREEMENT));
      assertEquals(0, h.divergence.count(LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD));
      assertEquals(1, h.utxo.folds.size(), "the closure folds");
      assertTrue(
          h.divergence.statusLine().contains("folded-on-cert=0 unobtainable=0"),
          h.divergence.statusLine());
    }
  }

  /**
   * (2) The gate keeps its teeth: the parent's accounts lack the payee (only b7cdf8d2 applied) and
   * the tracker is behind the CertRB, so the verdict is judged and it is a DISAGREEMENT.
   */
  @Test
  void aDepositIntoAnAccountTheParentLacksIsStillADisagreement(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir, true)) {
      Harness h =
          new Harness(LedgerHandle.base(store), accountsAfter(DEREG_B7CDF8D2), point(1_337_124));
      h.replayCertBlock();

      assertEquals(
          1,
          h.divergence.count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          h.divergence.statusLine());
      String reason =
          h.divergence.first(LeiosClosureDivergence.Kind.DISAGREEMENT).orElseThrow().reason();
      assertTrue(reason.contains("DirectDepositAccountsMissing"), reason);
      assertEquals(0, h.divergence.count(LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD));
      assertEquals(1, h.utxo.folds.size(), "still folded on the certificate's authority");
    }
  }

  /**
   * (3) The boot replay: the tracker was re-folded to a tip past a69378bc, which deregistered the
   * payee again. Judging the 1337377 CertRB there is unjudged — no DISAGREEMENT, no "since", and
   * the closure folds through every sink of the fan-out (the σ-shaped sibling is served the same
   * verdict rather than re-validating against the UTxO its sibling already spent).
   */
  @Test
  void aBootReplayBelowAnAheadTrackerIsUnjudgedAndFolds(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir, true)) {
      Harness h =
          new Harness(
              LedgerHandle.base(store),
              accountsAfter(DEREG_B7CDF8D2, REREG_5A1F3555, DEPOSIT_F1F4E2F6, DEREG_A69378BC),
              point(1_338_362));
      h.replayCertBlock();

      assertEquals(
          0,
          h.divergence.count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "tip-time accounts must not produce a DISAGREEMENT: " + h.divergence.statusLine());
      assertEquals(1, h.divergence.count(LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD));
      String reason =
          h.divergence
              .first(LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD)
              .orElseThrow()
              .reason();
      assertTrue(reason.contains("DirectDepositAccountsMissing"), reason);
      assertTrue(reason.contains("accounts-at=1338362/"), reason);
      assertTrue(reason.contains("certified-at=" + CERT_SLOT), reason);
      String status = h.divergence.statusLine();
      assertTrue(status.contains("folded-on-cert=0 unobtainable=0 unjudged-state-ahead=1"), status);
      assertFalse(status.contains("DISAGREEMENT since"), status);
      assertEquals(1, h.utxo.folds.size(), "the UTxO sink folds the closure");
      assertEquals(1, h.sigma.folds.size(), "…and so does its σ-shaped sibling");
    }
  }

  /**
   * (4) Narrow scope: an ahead tracker does not excuse a UTxO failure. The tracker is past the
   * CertRB but before a69378bc (the payee is still registered), and without af164f47#0 the same
   * transaction fails {@code BadInputsUTxO}, which no account state can explain.
   *
   * <p>Gate B reports the FIRST rule a transaction fails, and bean judges the direct-deposit rule
   * before inputs-exist; so under the tip accounts of (3) this same UTxO hole would be reported as
   * the account failure, hence unjudged. That is the classification's stated limit.
   */
  @Test
  void anAheadTrackerDoesNotHideAUtxoFailure(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir, false)) {
      Harness h =
          new Harness(
              LedgerHandle.base(store),
              accountsAfter(DEREG_B7CDF8D2, REREG_5A1F3555, DEPOSIT_F1F4E2F6),
              point(1_338_000));
      h.replayCertBlock();

      assertEquals(
          1,
          h.divergence.count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          h.divergence.statusLine());
      assertTrue(
          h.divergence
              .first(LeiosClosureDivergence.Kind.DISAGREEMENT)
              .orElseThrow()
              .reason()
              .contains("input not found in UTxO"));
      assertEquals(0, h.divergence.count(LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD));
    }
  }

  /**
   * (5) Keyed on the failing RULE, not on what the transaction carries. A withdrawal-bearing
   * transaction whose validity interval has expired fails a rule the account state cannot change,
   * so even under an ahead tracker it stays a DISAGREEMENT.
   */
  @Test
  void aWithdrawalTxFailingItsValidityIntervalStaysADisagreement(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore store = seeded(dir, true)) {
      Harness h =
          new Harness(
              LedgerHandle.base(store),
              accountsAfter(DEREG_B7CDF8D2, REREG_5A1F3555, DEPOSIT_F1F4E2F6, DEREG_A69378BC),
              point(1_338_362),
              LeiosEbValidatingGate.Mode.MONITOR,
              List.of(expiredWithdrawal()));
      h.announce();
      h.certify(CERT_SLOT, 2);

      assertEquals(
          1,
          h.divergence.count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          h.divergence.statusLine());
      String reason =
          h.divergence.first(LeiosClosureDivergence.Kind.DISAGREEMENT).orElseThrow().reason();
      assertTrue(reason.contains("tx expired"), reason);
      assertEquals(0, h.divergence.count(LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD));
    }
  }

  /**
   * (6) A tracker AT the certifying slot has applied the CertRB itself, so its state is the
   * post-block state, not the parent's: already ahead.
   */
  @Test
  void aTrackerAtTheCertifyingSlotIsAlreadyAhead(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir, true)) {
      Harness h =
          new Harness(LedgerHandle.base(store), accountsAfter(DEREG_B7CDF8D2), point(CERT_SLOT));
      h.replayCertBlock();

      assertEquals(0, h.divergence.count(LeiosClosureDivergence.Kind.DISAGREEMENT));
      assertEquals(1, h.divergence.count(LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD));
    }
  }

  /**
   * (7) A rollback drops the unjudged verdict. The CertRB is rolled back, the tracker is back at
   * the parent, and a DIFFERENT CertRB certifies the same EB at the same slot: it must be judged (a
   * DISAGREEMENT here), not served the memoised unjudged answer.
   */
  @Test
  void aRollbackDropsTheUnjudgedVerdict(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir, true)) {
      Harness h =
          new Harness(
              LedgerHandle.base(store),
              accountsAfter(DEREG_B7CDF8D2, REREG_5A1F3555, DEPOSIT_F1F4E2F6, DEREG_A69378BC),
              point(1_338_362));
      h.announce();
      h.certify(CERT_SLOT, 2);
      assertEquals(1, h.divergence.count(LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD));

      h.rollbackToAnnouncer();
      h.accounts.set(accountsAfter(DEREG_B7CDF8D2));
      h.tracker.set(point(1_337_124));
      h.certify(CERT_SLOT, 3);

      assertEquals(
          1,
          h.divergence.count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          h.divergence.statusLine());
      assertEquals(1, h.divergence.count(LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD));
    }
  }

  /**
   * (8) The memo answers only for the certify slot it was computed at. The same EB judged for a
   * certifying slot it was not computed for is recomputed against the state of that call.
   */
  @Test
  void theUnjudgedVerdictIsServedOnlyForItsOwnCertifySlot(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir, true)) {
      Harness h =
          new Harness(
              LedgerHandle.base(store),
              accountsAfter(DEREG_B7CDF8D2, REREG_5A1F3555, DEPOSIT_F1F4E2F6, DEREG_A69378BC),
              point(1_338_362));
      List<byte[]> closure = h.closure;
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.UNJUDGED_ACCOUNT_STATE_AHEAD,
          h.gate.validate(ANNOUNCE_SLOT, CERT_SLOT, EB_HASH, closure).decision());

      h.accounts.set(accountsAfter(DEREG_B7CDF8D2));
      h.tracker.set(point(1_337_124));
      EbFoldingBlockSink.Verdict other =
          h.gate.validate(ANNOUNCE_SLOT, CERT_SLOT + 1, EB_HASH, closure);
      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, other.decision(), other.reason());
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.UNJUDGED_ACCOUNT_STATE_AHEAD,
          h.gate.validate(ANNOUNCE_SLOT, CERT_SLOT, EB_HASH, closure).decision(),
          "the sibling of the first CertRB is still served its verdict");
    }
  }

  /**
   * (9) ENFORCE: the ahead-state case FOLDS instead of a bounded park (on the base tree it threw
   * {@link LeiosCertRbParkedException}); an unjudged verdict is not a refusal.
   */
  @Test
  void underEnforceAnAheadStateVerdictFolds(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir, true)) {
      Harness h =
          new Harness(
              LedgerHandle.base(store),
              accountsAfter(DEREG_B7CDF8D2, REREG_5A1F3555, DEPOSIT_F1F4E2F6, DEREG_A69378BC),
              point(1_338_362),
              LeiosEbValidatingGate.Mode.ENFORCE,
              null);
      h.replayCertBlock();

      assertEquals(1, h.divergence.count(LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD));
      assertEquals(1, h.utxo.folds.size(), "folded, not parked");
      assertEquals(1, h.sigma.folds.size());
    }
  }

  /** (10) ENFORCE keeps its teeth: the judged account failure of (2) still parks. */
  @Test
  void underEnforceAJudgedAccountFailureStillParks(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir, true)) {
      Harness h =
          new Harness(
              LedgerHandle.base(store),
              accountsAfter(DEREG_B7CDF8D2),
              point(1_337_124),
              LeiosEbValidatingGate.Mode.ENFORCE,
              null);
      h.announce();
      assertThrows(LeiosCertRbParkedException.class, () -> h.certify(CERT_SLOT, 2));
      assertEquals(0, h.utxo.folds.size());
    }
  }

  /** (11) ENFORCE keeps its teeth: the UTxO failure of (4) under an ahead tracker still parks. */
  @Test
  void underEnforceAUtxoFailureUnderAnAheadTrackerStillParks(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir, false)) {
      Harness h =
          new Harness(
              LedgerHandle.base(store),
              accountsAfter(DEREG_B7CDF8D2, REREG_5A1F3555, DEPOSIT_F1F4E2F6),
              point(1_338_000),
              LeiosEbValidatingGate.Mode.ENFORCE,
              null);
      h.announce();
      assertThrows(LeiosCertRbParkedException.class, () -> h.certify(CERT_SLOT, 2));
      assertEquals(0, h.utxo.folds.size());
    }
  }

  /**
   * (12) One event per re-delivered CertRB: a CertRB first judged a DISAGREEMENT, re-delivered once
   * the tracker has passed it, does not also count as unjudged.
   */
  @Test
  void aReDeliveredDisagreementIsNotAlsoCountedUnjudged() {
    LeiosClosureDivergence divergence = new LeiosClosureDivergence();
    LedgerPoint certRb = new LedgerPoint(CERT_SLOT, filled(32, 0x51));
    assertEquals(
        1, divergence.record(LeiosClosureDivergence.Kind.DISAGREEMENT, certRb, EB_HASH, "judged"));
    assertEquals(
        0,
        divergence.record(
            LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD, certRb, EB_HASH, "ahead"));
    assertEquals(0, divergence.count(LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD));
    assertEquals(
        1,
        divergence.record(
            LeiosClosureDivergence.Kind.UNJUDGED_ACCOUNT_STATE_AHEAD,
            new LedgerPoint(CERT_SLOT, filled(32, 0x52)),
            EB_HASH,
            "ahead"),
        "another CertRB still counts");
  }

  // ---- scaffolding --------------------------------------------------------------------------

  /**
   * The UTxO fold sink then a σ-shaped sibling, sharing one gate and one divergence record. The
   * account view and the tracker point are mutable so a test can move them between CertRBs.
   */
  private static final class Harness {
    final UtxoFold utxo;
    final UtxoFold sigma;
    final LeiosClosureDivergence divergence = new LeiosClosureDivergence();
    final AtomicReference<RewardAccountView> accounts;
    final AtomicReference<LedgerPoint> tracker;
    final List<byte[]> closure;
    final LeiosEbValidatingGate gate;
    final EbFoldingBlockSink utxoSink;
    final EbFoldingBlockSink sigmaSink;
    private final SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            ANNOUNCE_SLOT,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(EB_HASH, 1082),
            false,
            null,
            List.of());

    Harness(LedgerHandle base, RewardAccountView accounts, LedgerPoint trackerAt) {
      this(base, accounts, trackerAt, LeiosEbValidatingGate.Mode.MONITOR, null);
    }

    /** {@code closure} null: the plain spend then the real f1f4e2f6. */
    Harness(
        LedgerHandle base,
        RewardAccountView accounts,
        LedgerPoint trackerAt,
        LeiosEbValidatingGate.Mode mode,
        List<byte[]> closure) {
      this.utxo = new UtxoFold(base);
      // The σ sibling's own state is irrelevant to the gate; what matters is that it consults the
      // gate AFTER the UTxO fold spent the closure's inputs, as the production fan-out does.
      this.sigma = new UtxoFold(base);
      this.accounts = new AtomicReference<>(accounts);
      this.tracker = new AtomicReference<>(trackerAt);
      this.closure = closure != null ? closure : List.of(plainSpend(), hex(DEPOSIT_F1F4E2F6));
      RewardAccountView live =
          new RewardAccountView() {
            @Override
            public Accounts lookup(Collection<Credential> credentials) {
              return Harness.this.accounts.get().lookup(credentials);
            }

            @Override
            public long accountsVersion() {
              return Harness.this.accounts.get().accountsVersion();
            }
          };
      this.gate =
          new LeiosEbValidatingGate(
              utxo::live,
              mode,
              () -> new ProtocolParams(0, 0),
              0,
              live,
              (credentials, pools) -> CertState.EMPTY,
              () -> GovState.EMPTY);
      gate.setAccountStateApplied(() -> Optional.of(tracker.get()));
      EbFoldingBlockSink.ClosureResolver resolver =
          (slot, ebHash) -> slot == ANNOUNCE_SLOT ? Optional.of(this.closure) : Optional.empty();
      this.utxoSink =
          new EbFoldingBlockSink(
              utxo, resolver, null, 0, EbFoldingBlockSink.ClosureFetcher.NONE, gate);
      this.sigmaSink =
          new EbFoldingBlockSink(
              sigma, resolver, null, 0, EbFoldingBlockSink.ClosureFetcher.NONE, gate);
      utxoSink.setClosureDivergence(divergence);
      sigmaSink.setClosureDivergence(divergence);
    }

    /** Present the announcing RB and the certifying RB to both sinks, UTxO first. */
    void replayCertBlock() {
      announce();
      certify(CERT_SLOT, 2);
    }

    void announce() {
      LedgerPoint announced = new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash());
      utxoSink.applyBlock(announced, announcer.block());
      sigmaSink.applyBlock(announced, announcer.block());
    }

    /** A CertRB at {@code slot} on the announcer; {@code blockNo} varies its header hash. */
    void certify(long slot, int blockNo) {
      var certRb =
          SyntheticLeiosBlocks.v2Block(
              blockNo,
              slot,
              announcer.headerHash(),
              null,
              true,
              SyntheticLeiosBlocks.wellFormedCertificate(),
              List.of());
      LedgerPoint certified = new LedgerPoint(slot, certRb.headerHash());
      utxoSink.applyBlock(certified, certRb.block());
      sigmaSink.applyBlock(certified, certRb.block());
    }

    void rollbackToAnnouncer() {
      LedgerPoint announced = new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash());
      utxoSink.rollbackTo(announced);
      sigmaSink.rollbackTo(announced);
    }
  }

  /** A fold sink that spends each folded closure transaction's inputs, and unwinds on rollback. */
  private static final class UtxoFold implements BlockSink {
    private LedgerHandle live;
    private final NavigableMap<Long, LedgerHandle> beforeBlock = new TreeMap<>();
    final List<List<byte[]>> folds = new ArrayList<>();

    UtxoFold(LedgerHandle base) {
      this.live = base;
    }

    LedgerHandle live() {
      return live;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      beforeBlock.put(point.slot(), live);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> closure) {
      beforeBlock.put(point.slot(), live);
      folds.add(closure);
      Map<UtxoKey, UtxoLookup> spent = new HashMap<>();
      for (byte[] tx : closure) {
        for (Transaction.Input in : DijkstraTx.decodeClosureEntry(tx).body().inputs()) {
          spent.put(new UtxoKey(in.txId(), in.index()), UtxoLookup.TOMBSTONE);
        }
      }
      live = live.apply(spent, point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      var above = beforeBlock.tailMap(point.slot(), false);
      if (!above.isEmpty()) {
        live = above.firstEntry().getValue();
        above.clear();
      }
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  /**
   * A W42 block_transaction spending WITHDRAW_INPUT#0 that withdraws 1 ADA from the synthetic key's
   * registered reward account, with a validity interval (ttl, body key 3) long expired.
   */
  private static byte[] expiredWithdrawal() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] body =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(WITHDRAW_INPUT)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(plainAddress(), PLAIN_COIN + WITHDRAWN - PLAIN_FEE))
            .writeUInt(2)
            .writeUInt(PLAIN_FEE)
            .writeUInt(3)
            .writeUInt(100)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeBytes(plainRewardAccount())
            .writeUInt(WITHDRAWN)
            .toByteArray();
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(body)))
            .toByteArray();
    return TxEnvelope.blockInclusion(body, witnesses, null, true);
  }

  /** The synthetic key's (network 0) reward account. */
  private static byte[] plainRewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, account, 1, 28);
    return account;
  }

  /**
   * The reward accounts after folding {@code txHex} in order through bean's own account overlay,
   * from a start where all three touched credentials are registered and {@code e0844a34…} holds the
   * 5 ADA that b7cdf8d2 withdraws before deregistering it.
   */
  private static RewardAccountView accountsAfter(String... txHex) {
    Map<Credential, Long> start = new LinkedHashMap<>();
    start.put(STAKE_844A, 5_000_000L);
    start.put(SCRIPT_1FD0, 0L);
    start.put(SCRIPT_764B, 0L);
    // The synthetic key's account, registered throughout, holding what (5) withdraws.
    start.put(Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED))), WITHDRAWN);
    RewardAccountView.Overlay state =
        new RewardAccountView.Overlay(new RewardAccountView.Accounts(start.keySet(), start, 1));
    state.setWithdrawalPrototype(LeiosPrototype.W42);
    for (String tx : txHex) {
      for (Transaction level :
          DijkstraLedgerValidator.levelProjections(DijkstraTx.decodeClosureEntry(hex(tx)))) {
        state.applyValidated(level);
      }
    }
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>(credentials);
        Map<Credential, Long> registered = new HashMap<>();
        for (Credential c : queried) {
          if (state.isRegistered(c)) {
            registered.put(c, state.balanceOf(c));
          }
        }
        return new Accounts(queried, registered, 1);
      }

      @Override
      public long accountsVersion() {
        return 1;
      }
    };
  }

  private static LsmUtxoStore seeded(Path dir, boolean withAf164f47) throws IOException {
    LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    store.put(TX_B7CDF8D2, 0, txOut(ADDRESS, B7CDF8D2_0_COIN), 5);
    store.put(PLAIN_INPUT, 0, txOut(plainAddress(), PLAIN_COIN), 5);
    store.put(WITHDRAW_INPUT, 0, txOut(plainAddress(), PLAIN_COIN), 5);
    if (withAf164f47) {
      store.put(TX_AF164F47, 0, txOut(ADDRESS, AF164F47_0_COIN), 5);
    }
    store.flush(5);
    return store;
  }

  /** A W42 block_transaction spending PLAIN_INPUT#0: no certificate, withdrawal or deposit. */
  private static byte[] plainSpend() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(PLAIN_INPUT)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(plainAddress(), PLAIN_COIN - PLAIN_FEE))
            .writeUInt(2)
            .writeUInt(PLAIN_FEE)
            .toByteArray();
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(body)))
            .toByteArray();
    return TxEnvelope.blockInclusion(body, witnesses, null, true);
  }

  /** An enterprise (network 0) address paying the synthetic key. */
  private static byte[] plainAddress() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, address, 1, 28);
    return address;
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

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, 0x7A));
  }

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
