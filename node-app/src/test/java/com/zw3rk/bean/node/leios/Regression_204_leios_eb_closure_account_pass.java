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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.NodeConfig;
import com.zw3rk.bean.node.StatefulValidationWiring;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #204 — the <b>Leios EB closure</b> arm of the withdrawal drain rule, driven through the real
 * production seam: {@link LeiosEbValidatingGate#validate}, the {@code ClosureValidator} the live
 * follow loop installs on the Leios wire.
 *
 * <p>Two distinct defects are pinned here, and they fail in opposite directions:
 *
 * <ul>
 *   <li><b>Liveness.</b> The gate's validator fails closed on a withdrawal it cannot check. If
 *       {@code FullNodeMain} builds the gate without the live {@code LedgerStateTracker}, every
 *       certified EB carrying <em>any</em> withdrawal — including perfectly valid ones — is judged
 *       invalid and routed to BODY_ONLY/PARK. Wiring is therefore load-bearing for liveness, not
 *       just correctness: {@link #wiredViewLetsAnExactDrainClosureFold} and {@link
 *       #unwiredViewFailsClosedOnAWithdrawal} are the two halves of that.
 *   <li><b>Correctness.</b> An EB's closure is a <em>sequence</em>: the applier threads a growing
 *       UTxO handle through it. Reward accounts must be threaded the same way. Judged against
 *       independent snapshots, two closure transactions withdrawing the same account each see the
 *       original balance and both look like complete drains — the exact shape that invalidated
 *       mainnet block 13782439. {@link #twoClosureWithdrawalsCannotBothDrainTheSameBalance} is the
 *       teeth: delete the {@code beginAccountsPass} call in {@code computeVerdict} and it fails.
 * </ul>
 */
final class Regression_204_leios_eb_closure_account_pass {

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long EB_SLOT = 81_117;
  private static final byte[] EB_HASH = filled(32, 0x0E);

  /** The staking credential every withdrawal below drains, and its on-chain balance. */
  private static final byte[] STAKE_HASH = Blake2b.hash224(Ed25519.derivePublicKey(SEED));

  private static final long BALANCE = 500_000L;

  // ---- (+) wired view: an exact-drain closure folds --------------------------

  @Test
  void wiredViewLetsAnExactDrainClosureFold(@TempDir Path dir) throws Exception {
    byte[] input = filled(32, 0xAB);
    // consumed = 1_000_000 input + 500_000 withdrawal ; produced = 1_330_000 out + 170_000 fee
    byte[] tx = withdrawTx(input, BALANCE, 1_330_000, 170_000);

    try (LsmUtxoStore store = settled(dir, Map.of(input, 1_000_000L))) {
      LeiosEbValidatingGate gate = gate(store, view(BALANCE));

      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          gate.validate(EB_SLOT, EB_HASH, List.of(tx)).decision(),
          "a withdrawal that exactly drains its account folds — the wiring is what makes this"
              + " possible at all");
    }
  }

  @Test
  void ledgerBearingProfileKeepsAValidWithdrawalLive(@TempDir Path dir) throws Exception {
    byte[] input = filled(32, 0xAA);
    byte[] tx = withdrawTx(input, BALANCE, 1_330_000, 170_000);
    try (LsmUtxoStore store = settled(dir, Map.of(input, 1_000_000L))) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(
              () -> base,
              LeiosEbValidatingGate.Mode.MONITOR,
              () -> new ProtocolParams(0, 0),
              0,
              view(BALANCE),
              (credentials, pools) -> CertState.EMPTY,
              () -> GovState.EMPTY);
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          gate.validate(EB_SLOT, EB_HASH, List.of(tx)).decision(),
          "full production state wiring must not turn a valid EB withdrawal into BODY_ONLY");
    }
  }

  // ---- (-) wired view: a short withdrawal does not fold ----------------------

  @Test
  void incompleteDrainDoesNotFold(@TempDir Path dir) throws Exception {
    byte[] input = filled(32, 0xAB);
    // withdraws 400_000 of a 500_000 balance — upstream IncompleteWithdrawals
    byte[] tx = withdrawTx(input, 400_000, 1_230_000, 170_000);

    try (LsmUtxoStore store = settled(dir, Map.of(input, 1_000_000L))) {
      LeiosEbValidatingGate gate = gate(store, view(BALANCE));

      EbFoldingBlockSink.Verdict v = gate.validate(EB_SLOT, EB_HASH, List.of(tx));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          v.decision(),
          "a withdrawal that leaves 100_000 behind is not a drain");
      assertTrue(
          v.reason().contains("does not drain its reward account"),
          "the verdict names the drain rule, not some incidental failure: " + v.reason());
    }
  }

  // ---- (-) THE TEETH: sequencing across the closure --------------------------

  @Test
  void twoClosureWithdrawalsCannotBothDrainTheSameBalance(@TempDir Path dir) throws Exception {
    byte[] inputA = filled(32, 0xAB);
    byte[] inputB = filled(32, 0xCD);
    // Each transaction, judged ALONE against the on-chain balance, is a perfect drain of 500_000.
    // Only the pass overlay knows the first one already emptied the account.
    byte[] first = withdrawTx(inputA, BALANCE, 1_330_000, 170_000);
    byte[] second = withdrawTx(inputB, BALANCE, 1_330_000, 170_000);

    try (LsmUtxoStore store = settled(dir, Map.of(inputA, 1_000_000L, inputB, 1_000_000L))) {
      RecordingView accounts = view(BALANCE);
      LeiosEbValidatingGate gate = gate(store, accounts);

      EbFoldingBlockSink.Verdict v = gate.validate(EB_SLOT, EB_HASH, List.of(first, second));

      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          v.decision(),
          "the second withdrawal drains an account the first already emptied — without the"
              + " pass overlay both look valid and the EB folds divergent state");
      assertTrue(
          v.reason().contains("the account holds 0"),
          "the second tx is judged against the overlay's post-drain balance: " + v.reason());
      assertEquals(
          1,
          accounts.lookups.size(),
          "ONE atomic resolution for the whole closure — a per-transaction lookup would let a"
              + " followed block land mid-closure and yield a torn view");
      assertEquals(
          Set.of(Credential.keyHash(STAKE_HASH)),
          accounts.lookups.get(0),
          "and that one resolution covers the whole closure's credential union");
    }
  }

  // ---- (-) unwired view: fails closed, and that is a LIVENESS cost -----------

  @Test
  void unwiredViewFailsClosedOnAWithdrawal(@TempDir Path dir) throws Exception {
    byte[] input = filled(32, 0xAB);
    byte[] tx = withdrawTx(input, BALANCE, 1_330_000, 170_000);

    try (LsmUtxoStore store = settled(dir, Map.of(input, 1_000_000L))) {
      // The pre-fix production shape: no RewardAccountView reaches the gate.
      LeiosEbValidatingGate gate = gate(store, null);

      EbFoldingBlockSink.Verdict v = gate.validate(EB_SLOT, EB_HASH, List.of(tx));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          v.decision(),
          "unchecked is not an option — but note this is the SAME transaction that folds when the"
              + " view is wired, which is why leaving the gate unwired is a liveness regression");
      assertTrue(
          v.reason().contains("no reward-account state is wired"),
          "the reason must name the wiring gap so it is diagnosable in the field: " + v.reason());
    }
  }

  // ---- a withdrawal-free closure is unaffected by any of this ----------------

  @Test
  void withdrawalFreeClosureNeverConsultsTheView(@TempDir Path dir) throws Exception {
    byte[] input = filled(32, 0xAB);
    byte[] tx = plainSpendTx(input, 830_000, 170_000);

    try (LsmUtxoStore store = settled(dir, Map.of(input, 1_000_000L))) {
      RecordingView accounts = view(BALANCE);
      LeiosEbValidatingGate gate = gate(store, accounts);

      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          gate.validate(EB_SLOT, EB_HASH, List.of(tx)).decision());
      assertTrue(
          accounts.lookups.isEmpty(),
          "the overwhelmingly common case must not pay for the rule at all");
    }
  }

  // ---- an undecodable entry contributes nothing to the union ----------------

  @Test
  void undecodableEntryDoesNotBreakThePass(@TempDir Path dir) throws Exception {
    byte[] input = filled(32, 0xAB);
    byte[] tx = withdrawTx(input, BALANCE, 1_330_000, 170_000);
    byte[] synthetic = {(byte) 0xFF, 0x00, 0x01}; // magic-164-style payload: skipped by the fold

    try (LsmUtxoStore store = settled(dir, Map.of(input, 1_000_000L))) {
      LeiosEbValidatingGate gate = gate(store, view(BALANCE));

      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          gate.validate(EB_SLOT, EB_HASH, List.of(synthetic, tx)).decision(),
          "an entry the fold skips must not derail the credential union it plays no part in");
    }
  }

  // ---- the construction site itself -----------------------------------------

  /**
   * The defect this issue keeps re-learning is not a wrong rule, it is a <b>construction site that
   * forgot to wire one</b> — {@code LedgerHandleTxApplier.setRewardAccounts} shipped with zero
   * callers, so the fail-closed rule silently became "no Leios EB may carry a withdrawal".
   *
   * <p>Every other test here builds the gate itself, so none of them can observe the boot dropping
   * the argument again. This one builds the gate through {@link
   * StatefulValidationWiring#buildEbValidatingGate}, the step the boot runs, over a real live
   * ledger-state tracker: the exact drain folds only because the gate reads the tracker's balance,
   * and the same withdrawal stops folding when the tracker holds more.
   */
  @Test
  void fullNodeMainConstructsTheGateWithTheLiveAccountView(@TempDir Path dir) throws Exception {
    byte[] input = filled(32, 0xAB);
    byte[] tx = withdrawTx(input, BALANCE, 1_330_000, 170_000);
    Credential stake = Credential.keyHash(STAKE_HASH);

    try (LsmUtxoStore store = settled(dir, Map.of(input, 1_000_000L))) {
      MultiForkUtxoSink forkSink = forkSink(store);

      LedgerStateTracker exact = new LedgerStateTracker();
      exact.ledgerState().seedRegisteredStake(List.of(stake));
      exact.ledgerState().seedRewards(Map.of(stake, BALANCE));
      EbFoldingBlockSink.Verdict folded =
          productionGate(forkSink, exact).validate(EB_SLOT, EB_HASH, List.of(tx));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          folded.decision(),
          "the production gate must receive the live reward-account state, or every certified EB"
              + " carrying a withdrawal fails closed to BODY_ONLY/PARK: "
              + folded.reason());

      LedgerStateTracker richer = new LedgerStateTracker();
      richer.ledgerState().seedRegisteredStake(List.of(stake));
      richer.ledgerState().seedRewards(Map.of(stake, BALANCE + 100_000L));
      EbFoldingBlockSink.Verdict v =
          productionGate(forkSink, richer).validate(EB_SLOT, filled(32, 0x0F), List.of(tx));
      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, v.decision());
      assertTrue(
          v.reason().contains("does not drain its reward account"),
          "the balance the gate judges against is the tracker's own: " + v.reason());
    }
  }

  // ---- fixtures --------------------------------------------------------------

  /** The live multi-fork UTxO sink over {@code store}, the way the boot builds it. */
  private static MultiForkUtxoSink forkSink(LsmUtxoStore store) {
    SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, null, store);
    MultiForkUtxo forks = new MultiForkUtxo(lsm.settledBacking(), "main");
    return new MultiForkUtxoSink(forks, "main", lsm, new LedgerPoint(5, new byte[32]));
  }

  /** Gate B as the boot constructs it on the CIP wire, over the leios-164 genesis parameters. */
  private static LeiosEbValidatingGate productionGate(
      MultiForkUtxoSink forkSink, LedgerStateTracker tracker) throws IOException {
    try (InputStream in =
        Regression_204_leios_eb_closure_account_pass.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      ShelleyGenesis genesis =
          ShelleyGenesis.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
      return StatefulValidationWiring.buildEbValidatingGate(
          NodeConfig.LeiosWire.CIP,
          forkSink,
          LeiosEbValidatingGate.Mode.MONITOR,
          null,
          Optional.of(genesis),
          0,
          tracker,
          new GovernanceTracker());
    }
  }

  private static LeiosEbValidatingGate gate(LsmUtxoStore store, RewardAccountView accounts) {
    LedgerHandle base = LedgerHandle.base(store);
    return new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR, accounts);
  }

  private static RecordingView view(long balance) {
    return new RecordingView(Map.of(Credential.keyHash(STAKE_HASH), balance));
  }

  /** A {@link RewardAccountView} that records every batch it is asked to resolve. */
  private static final class RecordingView implements RewardAccountView {
    private final Map<Credential, Long> balances;
    final List<Set<Credential>> lookups = new ArrayList<>();

    RecordingView(Map<Credential, Long> balances) {
      this.balances = new HashMap<>(balances);
    }

    @Override
    public Accounts lookup(Collection<Credential> credentials) {
      lookups.add(new LinkedHashSet<>(credentials));
      Map<Credential, Long> resolved = new HashMap<>();
      for (Credential c : credentials) {
        Long b = balances.get(c);
        if (b != null) {
          resolved.put(c, b);
        }
      }
      return new Accounts(new LinkedHashSet<>(credentials), resolved, 7L);
    }

    @Override
    public long accountsVersion() {
      return 7L;
    }
  }

  /** A standalone Dijkstra tx spending {@code input} and withdrawing {@code withdrawal}. */
  private static byte[] withdrawTx(byte[] input, long withdrawal, long out, long fee) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] rawBody = withdrawalBody(input, withdrawal, out, fee, enterprise(Blake2b.hash224(vkey)));
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
  }

  private static byte[] plainSpendTx(byte[] input, long out, long fee) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(addr, out))
            .writeUInt(2)
            .writeUInt(fee)
            .toByteArray();
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
  }

  /**
   * A Conway-shaped body with a withdrawal (key 5). Conservation: {@code input + withdrawal == out
   * + fee}, so the drain rule — which upstream runs <em>before</em> conservation — is what any
   * rejection below is actually about.
   */
  private static byte[] withdrawalBody(
      byte[] input, long withdrawal, long out, long fee, byte[] outAddr) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(outAddr, out))
        .writeUInt(2)
        .writeUInt(fee)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeBytes(rewardAddress(STAKE_HASH))
        .writeUInt(withdrawal)
        .toByteArray();
  }

  /** {@code 0xE0 || stake key hash} — a testnet key-hash reward account. */
  private static byte[] rewardAddress(byte[] stakeHash) {
    byte[] addr = new byte[29];
    addr[0] = (byte) 0xE0;
    System.arraycopy(stakeHash, 0, addr, 1, 28);
    return addr;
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

  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static LsmUtxoStore settled(Path dir, Map<byte[], Long> inputs) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    byte[] addr = enterprise(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    for (Map.Entry<byte[], Long> e : inputs.entrySet()) {
      s.put(e.getKey(), 0, txOut(addr, e.getValue()), 5);
    }
    s.flush(5);
    return s;
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
