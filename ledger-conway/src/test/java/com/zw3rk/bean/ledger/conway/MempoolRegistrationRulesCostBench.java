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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Measurement harness for what the registration rules cost the mempool: the revalidation pass that
 * runs after every adopted block, and the admissions that fill the mempool to that size. Not a
 * gate: it prints numbers and asserts nothing about them.
 *
 * <pre>{@code
 * BEAN_BENCH=1 nix develop -c gradle --no-daemon --rerun-tasks :ledger-conway:test \
 *   --tests '*MempoolRegistrationRulesCostBench' -i | grep BENCH
 * }</pre>
 *
 * <p>It uses nothing the rules added, so the same file measures the code before them: check out the
 * main sources of the commit before the first of them and run it again. The difference is their
 * cost. Four held sets, each at several sizes:
 *
 * <ul>
 *   <li>{@code payments}: plain payments, which no registration rule reads. The control.
 *   <li>{@code stake}: every transaction registers or deregisters a stake credential, so every one
 *       is judged against the reward accounts.
 *   <li>{@code drep}: every transaction registers a DRep or votes as one, so every one is judged
 *       against the DRep registrations.
 *   <li>{@code mixed}: nine payments to one of the above, about what a mempool holds.
 * </ul>
 *
 * <p>The certificate source is a targeted projection, as the node's is: a hash lookup per requested
 * credential, a small immutable result.
 */
@EnabledIfEnvironmentVariable(named = "BEAN_BENCH", matches = "1")
final class MempoolRegistrationRulesCostBench {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long DREP_DEPOSIT = 500_000_000L;
  private static final long FEE = 200_000L;
  private static final long INPUT = 1_000_000_000L;
  private static final int WARMUP = 300;
  private static final int PASSES = 1_000;

  private static final ProtocolParams PP =
      new ProtocolParams(
          0,
          0,
          KEY_DEPOSIT,
          0,
          0,
          0,
          Ratio.ZERO,
          0,
          0,
          0,
          0,
          0,
          0,
          CostModels.EMPTY,
          Ratio.ZERO,
          Ratio.ZERO,
          0,
          0,
          0,
          DREP_DEPOSIT);

  private static final byte[] TABLED_TX = Blake2b.hash256(new byte[] {0x7A});
  private static final Governance.GovActionId TABLED = new Governance.GovActionId(TABLED_TX, 0);

  private enum Composition {
    PAYMENTS,
    STAKE,
    DREP,
    MIXED
  }

  @Test
  void measure() {
    // The first round only warms the JIT up: admission is measured once per fixture, cold
    // otherwise.
    for (boolean report : new boolean[] {false, true}) {
      for (Composition composition : Composition.values()) {
        for (int held : new int[] {114, 300, 1_000, 3_000}) {
          measure(composition, held, report);
        }
      }
    }
  }

  private static void measure(Composition composition, int held, boolean report) {
    Fixture f = new Fixture(held);
    List<Mempool.Tx> txs = new ArrayList<>(held);
    for (int i = 0; i < held; i++) {
      txs.add(f.tx(composition, i));
    }
    long admitStart = System.nanoTime();
    for (Mempool.Tx tx : txs) {
      if (!f.mempool.add(tx)) {
        throw new AssertionError("fixture: " + composition + " tx was refused");
      }
    }
    long admitNanos = System.nanoTime() - admitStart;
    for (int i = 0; i < WARMUP; i++) {
      f.mempool.revalidate();
    }
    long[] pass = new long[PASSES];
    for (int i = 0; i < PASSES; i++) {
      long t0 = System.nanoTime();
      f.mempool.revalidate();
      pass[i] = System.nanoTime() - t0;
    }
    if (f.mempool.size() != held) {
      throw new AssertionError("fixture: revalidation dropped held txs: " + f.mempool.size());
    }
    if (!report) {
      return;
    }
    Arrays.sort(pass);
    long median = pass[PASSES / 2];
    System.out.println(
        String.format(
            Locale.ROOT,
            "BENCH registration-rules %-8s held=%4d  revalidate min=%7.1f us median=%7.1f us"
                + " (%5.0f ns/tx)  admit mean=%6.1f us/tx",
            composition.name().toLowerCase(Locale.ROOT),
            held,
            pass[0] / 1_000.0,
            median / 1_000.0,
            (double) median / held,
            admitNanos / 1_000.0 / held));
  }

  /** One mempool over funded inputs, wired to a tip the transactions below are valid against. */
  private static final class Fixture {
    final Map<Credential, Long> accounts = new HashMap<>();
    final Set<Credential> dreps = new LinkedHashSet<>();
    final Mempool mempool;

    Fixture(int held) {
      Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
      for (int i = 0; i < held; i++) {
        utxo.put(input(i), UtxoEntry.ofCoin(INPUT));
        // The odd half of every composition acts on what the tip already holds.
        accounts.put(stake(i), 0L);
        dreps.add(drep(i));
      }
      GovState gov =
          GovState.EMPTY.applyTx(
              TABLED_TX,
              new Governance.TxGovernance(
                  List.of(
                      new Governance.ProposalProcedure(
                          0, new byte[29], new Governance.GovAction.InfoAction())),
                  Map.of()));
      mempool = new Mempool(utxo, PP, -1, 256L << 20);
      mempool.setGovStateSource(() -> gov);
      mempool.setRewardAccounts(
          new RewardAccountView() {
            @Override
            public Accounts lookup(Collection<Credential> credentials) {
              Set<Credential> queried = new LinkedHashSet<>(credentials);
              Map<Credential, Long> resolved = new HashMap<>();
              for (Credential credential : queried) {
                Long balance = accounts.get(credential);
                if (balance != null) {
                  resolved.put(credential, balance);
                }
              }
              return new Accounts(queried, resolved, 0);
            }

            @Override
            public long accountsVersion() {
              return 0;
            }
          });
      mempool.setCertStateSource(
          (credentials, pools) -> {
            Map<Credential, Long> stakeDeposits = new HashMap<>();
            Map<Credential, Long> drepDeposits = new HashMap<>();
            for (Credential credential : credentials) {
              if (accounts.containsKey(credential)) {
                stakeDeposits.put(credential, KEY_DEPOSIT);
              }
              if (dreps.contains(credential)) {
                drepDeposits.put(credential, DREP_DEPOSIT);
              }
            }
            return new CertState(stakeDeposits, Map.of(), Map.of(), drepDeposits, Map.of());
          });
      mempool.requireCertState();
    }

    Mempool.Tx tx(Composition composition, int i) {
      // A registration of a fresh credential, or (onTheTip) an act on one the tip already holds:
      // a deregistration, a vote. Alternating in the pure sets; in the mixed set every tenth
      // transaction is one of the four, in turn.
      Composition kind = composition;
      boolean onTheTip = i % 2 == 1;
      if (composition == Composition.MIXED) {
        int turn = (i / 10) % 4;
        kind = i % 10 != 0 ? Composition.PAYMENTS : turn < 2 ? Composition.STAKE : Composition.DREP;
        onTheTip = turn % 2 == 1;
      }
      Certificates certs = Certificates.NONE;
      Governance.TxGovernance governance = Governance.TxGovernance.EMPTY;
      long deposits = 0;
      long refunds = 0;
      switch (kind) {
        case PAYMENTS -> {}
        case STAKE -> {
          if (onTheTip) {
            refunds = KEY_DEPOSIT;
            certs =
                new Certificates(
                    0,
                    0,
                    false,
                    0,
                    refunds,
                    List.of(new Cert.UnRegStaking(stake(i), OptionalLong.of(KEY_DEPOSIT))));
          } else {
            deposits = KEY_DEPOSIT;
            certs =
                new Certificates(
                    0,
                    0,
                    false,
                    deposits,
                    0,
                    List.of(new Cert.RegStaking(fresh(i), OptionalLong.of(KEY_DEPOSIT))));
          }
        }
        case DREP -> {
          if (onTheTip) {
            governance =
                new Governance.TxGovernance(
                    List.of(),
                    Map.of(
                        new Governance.Voter(Governance.Role.DREP_KEY, drep(i).hash()),
                        Map.of(TABLED, Governance.Vote.YES)));
          } else {
            deposits = DREP_DEPOSIT;
            certs =
                new Certificates(
                    0,
                    0,
                    false,
                    deposits,
                    0,
                    List.of(new Cert.RegDRep(fresh(i), DREP_DEPOSIT, Optional.empty())));
          }
        }
        case MIXED -> throw new AssertionError();
      }
      Transaction tx =
          new Transaction(
              Blake2b.hash256(new byte[] {0x5B, (byte) (i >> 8), (byte) i}),
              List.of(input(i)),
              List.of(
                  new Transaction.Output(
                      new byte[29], Transaction.Value.ada(INPUT + refunds - deposits - FEE))),
              FEE,
              0,
              0,
              certs,
              Transaction.Collateral.NONE,
              List.of(),
              Transaction.ValidityInterval.ALWAYS,
              MultiAsset.EMPTY,
              List.of(),
              -1,
              -1,
              List.of(),
              List.of(),
              List.of(),
              !governance.isEmpty(),
              governance);
      return new Mempool.Tx(tx, new WitnessSet(List.of()), 300);
    }
  }

  private static Transaction.Input input(int i) {
    return new Transaction.Input(Blake2b.hash256(new byte[] {0x1A, (byte) (i >> 8), (byte) i}), 0);
  }

  /** A stake credential the tip holds. */
  private static Credential stake(int i) {
    return Credential.keyHash(hash28(0x2A, i));
  }

  /** A DRep the tip holds. */
  private static Credential drep(int i) {
    return Credential.keyHash(hash28(0x3A, i));
  }

  /** A credential the tip holds neither as a stake account nor as a DRep. */
  private static Credential fresh(int i) {
    return Credential.keyHash(hash28(0x4A, i));
  }

  private static byte[] hash28(int domain, int i) {
    return Arrays.copyOf(
        Blake2b.hash256(new byte[] {(byte) domain, (byte) (i >> 8), (byte) i}), 28);
  }
}
