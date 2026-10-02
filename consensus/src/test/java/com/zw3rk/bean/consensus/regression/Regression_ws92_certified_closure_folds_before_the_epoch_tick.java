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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS92 item A — a certified Endorser Block's closure is folded onto the <em>unticked</em> parent
 * state, BEFORE the certifying ranking block's epoch tick. Real magic-164 data.
 *
 * <p>Upstream (ouroboros-consensus {@code 27fa649}, the rev the w38a oracle node {@code 8c44d145}
 * was built from): {@code Forker.hs:651-662} applies the closure with {@code
 * resolveAndApplyLeiosClosure ... ls} — {@code ls} the parent's unticked ledger state — and only
 * then {@code tickThenApply}s the CertRB on {@code lcaStateAfterEB}; the reapply paths do the same
 * ({@code Forker.hs:574-594}, {@code V2/LedgerSeq.hs:298-311}), and {@code
 * Shelley/Ledger/Leios.hs:150-159,187} documents it ("Apply an EB closure's transactions onto an
 * /unticked/ Dijkstra-era ledger state ... an unticked state we can hand to 'tickThenApply' for the
 * CertRB", env slot = the parent tip's). So when the CertRB is the first block of a new epoch, the
 * closure belongs to the epoch that ENDS: the tick's SNAP freezes it into the mark ({@code
 * ssStakeMark = istakeSnap}) and its fees into {@code ssFee = fees} (cardano-ledger {@code
 * a8202cd7f3} {@code Shelley/Rules/Snap.hs:80,96,101}, run by {@code Dijkstra/Rules/Epoch.hs:231}).
 *
 * <p>bean folded the closure AFTER {@code advanceEpochTo}, i.e. into the new epoch. On magic-164
 * block 32787 (slot 712803, the first block of epoch 33) certifies EB {@code 87118f1c…} announced
 * by block 32786 (slot 712779, epoch 32); 63 of its txs spend and re-pay each of the two delegators
 * of pool {@code 0505176e…}, costing each exactly 10,398,843 lovelace in fees. The Haskell oracle's
 * epoch-33 mark ({@code cardano-cli query ledger-state}, {@code pstakeMark.epochNo = 33}) has both
 * credentials 10,398,843 lower than bean's: the WS88 delta, and with it bean's committee-34 seat
 * swap.
 *
 * <p>The resource holds the real CertRB bytes, the real closure transactions that touch the two
 * credentials (in EB order, from the oracle's own LeiosDb) and the credential outputs they spend.
 */
final class Regression_ws92_certified_closure_folds_before_the_epoch_tick {

  private static final HexFormat HEX = HexFormat.of();

  /** magic-164 shelley-genesis {@code epochLength}; slot 712800 opens epoch 33. */
  private static final long EPOCH_LENGTH = 21_600L;

  private static final long CERT_RB_SLOT = 712_803L;
  private static final byte[] POOL_0505 =
      HEX.parseHex("0505176ec91c5e6a804c9f14336b01c16e1a8b9f2394dc3d012676b9");
  private static final String CD503F21 = "cd503f211454ddfa4b21865847c6aa0ab4fb82a6b85a985ad1c98e19";
  private static final String E7D646B0 = "e7d646b0ce4cebb1f425eacfc99e12c2293197e455e2d72c6a1ce863";

  /**
   * The oracle's epoch-33 mark for each credential (WS88 {@code ledger-state-e33.json}, {@code
   * pstakeMark.snapShot.activeStake}, {@code reward = 0} for both).
   */
  private static final Map<String, Long> ORACLE_MARK_33 =
      Map.of(CD503F21, 17_958_722_297L, E7D646B0, 17_678_587_539L);

  /** The oracle's epoch-33 {@code stakePoolsSnapShot} stake of pool {@code 0505176e…}. */
  private static final long ORACLE_POOL_0505_MARK_33 = 35_637_309_836L;

  private static final long SEEDED_FEE_POT = 1_000_000L;

  /**
   * (+) the closure is in the mark the CertRB's boundary freezes — the oracle's numbers exactly.
   */
  @Test
  void theClosureCertifiedByTheFirstBlockOfEpoch33IsInTheMarkFrozenEnteringIt() throws IOException {
    Fixture f = new Fixture();
    f.sigma.applyCertifiedBlock(new LedgerPoint(CERT_RB_SLOT, f.certRbHash()), f.certRb, f.closure);

    StakeSnapshot mark = f.state.stakeSnapshots().orElseThrow().mark();
    assertAll(
        () -> assertEquals(33L, f.state.currentEpoch(), "the CertRB crossed into epoch 33"),
        () ->
            assertEquals(
                ORACLE_MARK_33.get(CD503F21),
                mark.stake().get(cred(CD503F21)),
                "cd503f21: the epoch-33 mark must hold the closure's spend (oracle)"),
        () ->
            assertEquals(
                ORACLE_MARK_33.get(E7D646B0),
                mark.stake().get(cred(E7D646B0)),
                "e7d646b0: the epoch-33 mark must hold the closure's spend (oracle)"),
        () ->
            assertEquals(
                ORACLE_POOL_0505_MARK_33,
                mark.stakeByPool().get(HEX.formatHex(POOL_0505)),
                "pool 0505176e…'s epoch-33 σ (oracle)"));
  }

  /** (+) the closure's fees are in the fee snapshot the same boundary freezes ({@code ssFee}). */
  @Test
  void theClosureFeesAreInTheFeeSnapshotOfTheEpochThatEnds() throws IOException {
    Fixture f = new Fixture();
    long closureFees = 0;
    for (byte[] tx : f.closure) {
      closureFees += ConwayTx.decodeTransaction(tx).body().fee();
    }
    f.sigma.applyCertifiedBlock(new LedgerPoint(CERT_RB_SLOT, f.certRbHash()), f.certRb, f.closure);

    assertEquals(
        SEEDED_FEE_POT + closureFees,
        f.state.rewardFeeSnapshot(),
        "ssFee frozen entering epoch 33 = the epoch-32 fees, the closure's included");
  }

  /**
   * (−) the live stake after the block is the same either way: only the epoch it lands in moves.
   */
  @Test
  void theLiveStakeAfterTheBlockIsThePostClosureStake() throws IOException {
    Fixture f = new Fixture();
    f.sigma.applyCertifiedBlock(new LedgerPoint(CERT_RB_SLOT, f.certRbHash()), f.certRb, f.closure);

    assertAll(
        () ->
            assertEquals(
                ORACLE_MARK_33.get(CD503F21),
                f.state.utxoStakeOf(cred(CD503F21)),
                "cd503f21 after the closure"),
        () ->
            assertEquals(
                ORACLE_MARK_33.get(E7D646B0),
                f.state.utxoStakeOf(cred(E7D646B0)),
                "e7d646b0 after the closure"));
  }

  // ---------------------------------------------------------------------------------------------

  /**
   * σ at the end of epoch 32 (after block 32786): both credentials delegated to pool {@code
   * 0505176e…}, holding their real pre-closure stake — the outputs the closure spends at their real
   * refs and coins, plus one remainder output each, so the totals match the chain.
   */
  private static final class Fixture {
    final LedgerState state = new LedgerState();
    final LedgerStateTracker sigma;
    final byte[] certRb;
    final List<byte[]> closure = new ArrayList<>();

    Fixture() throws IOException {
      Map<String, Long> pre = new LinkedHashMap<>();
      Map<String, Long> seeded = new LinkedHashMap<>();
      byte[] rb = null;
      StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
      state.seedSnapshots(empty, empty, empty, 32L);
      state.seedPots(new Pots(0L, 0L, SEEDED_FEE_POT));
      state.seedDelegations(Map.of(cred(CD503F21), POOL_0505, cred(E7D646B0), POOL_0505));
      for (String line : resource()) {
        String[] f = line.split(" ");
        switch (f[0]) {
          case "certrb" -> rb = HEX.parseHex(f[1]);
          case "cred" -> pre.put(f[1], Long.parseLong(f[3]));
          case "seed" -> {
            long coin = Long.parseLong(f[4]);
            state.seedUtxo(
                new Transaction.Input(HEX.parseHex(f[2]), Long.parseLong(f[3])),
                baseAddress(f[1]),
                coin);
            seeded.merge(f[1], coin, Long::sum);
          }
          case "closure" -> closure.add(HEX.parseHex(f[1]));
          default -> throw new IllegalStateException("unexpected resource line: " + f[0]);
        }
      }
      certRb = rb;
      // The rest of each credential's epoch-32 stake: one output the closure does not touch.
      for (Map.Entry<String, Long> e : pre.entrySet()) {
        byte[] remainderRef = new byte[32];
        Arrays.fill(remainderRef, (byte) (e.getKey().equals(CD503F21) ? 0xA1 : 0xA2));
        state.seedUtxo(
            new Transaction.Input(remainderRef, 0),
            baseAddress(e.getKey()),
            e.getValue() - seeded.getOrDefault(e.getKey(), 0L));
      }
      sigma = new LedgerStateTracker(state, EpochSchedule.fromGenesis(EPOCH_LENGTH));
      assertEquals(2, pre.size(), "precondition: both credentials in the resource");
      assertEquals(17_969_121_140L, state.utxoStakeOf(cred(CD503F21)), "precondition: cd503f21");
      assertEquals(17_688_986_382L, state.utxoStakeOf(cred(E7D646B0)), "precondition: e7d646b0");
    }

    byte[] certRbHash() {
      return new byte[32]; // the tracker keys on the slot; the hash only names the point
    }
  }

  private static List<String> resource() throws IOException {
    List<String> out = new ArrayList<>();
    try (InputStream in =
            Regression_ws92_certified_closure_folds_before_the_epoch_tick.class.getResourceAsStream(
                "/leios/ws92-e33-boundary-closure.txt");
        BufferedReader r =
            new BufferedReader(
                new InputStreamReader(
                    java.util.Objects.requireNonNull(in, "resource"), StandardCharsets.US_ASCII))) {
      for (String line; (line = r.readLine()) != null; ) {
        if (!line.isBlank() && !line.startsWith("#")) {
          out.add(line.strip());
        }
      }
    }
    return out;
  }

  private static Credential cred(String hex) {
    return Credential.keyHash(HEX.parseHex(hex));
  }

  /** A testnet key/key base address (header 0x00) whose stake part is {@code stakeHex}. */
  private static byte[] baseAddress(String stakeHex) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    System.arraycopy(HEX.parseHex(stakeHex), 0, a, 29, 28);
    return a;
  }
}
