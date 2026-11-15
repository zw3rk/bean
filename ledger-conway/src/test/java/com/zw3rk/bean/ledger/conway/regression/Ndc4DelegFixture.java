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
package com.zw3rk.bean.ledger.conway.regression;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Shared fixture of the NDC-4 DELEG/POOL regressions: a tip that the test moves (registered stake
 * accounts, pools and DReps), the validators and the mempool wired to it as the node wires them,
 * and balanced transactions over the certificates they carry.
 */
final class Ndc4DelegFixture {

  static final long KEY_DEPOSIT = 2_000_000L;
  static final long DREP_DEPOSIT = 500_000_000L;
  static final long FEE = 1_000_000L;
  static final long INPUT = 2_000_000_000L;
  static final long SLOT = 500L * 86_400 + 17;

  static final Credential STAKE = Credential.keyHash(MempoolTxs.keyHash(0x33));
  static final Credential DREP = Credential.keyHash(MempoolTxs.keyHash(0x44));
  static final byte[] POOL = MempoolTxs.keyHash(0x77);
  static final byte[] OTHER_POOL = MempoolTxs.keyHash(0x78);

  private Ndc4DelegFixture() {}

  /** Parameters with the deposits the fixture needs, and protocol-major-agnostic zeros. */
  static ProtocolParams pparams() {
    return new ProtocolParams(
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
  }

  /** The tip as the test moves it. */
  static final class Tip {
    final Map<Credential, Long> accounts = new HashMap<>();
    CertState certState = CertState.EMPTY;

    /** Every (credentials, poolIds) request the validation source was asked. */
    final List<Request> requests = new ArrayList<>();

    record Request(Set<Credential> credentials, Set<String> poolIds) {}

    Tip stake(Credential stake) {
      accounts.put(stake, 0L);
      certState = certState.registerStakeKey(stake, KEY_DEPOSIT);
      return this;
    }

    Tip pool(byte[] poolId) {
      certState = certState.registerPool(HexFormat.of().formatHex(poolId), 0L);
      return this;
    }

    Tip drep(Credential drep) {
      certState = certState.registerDRep(drep, DREP_DEPOSIT);
      return this;
    }

    RewardAccountView accountsView() {
      return new RewardAccountView() {
        @Override
        public Accounts lookup(Collection<Credential> credentials) {
          Set<Credential> queried = new LinkedHashSet<>(credentials);
          Map<Credential, Long> resolved = new HashMap<>();
          for (Credential credential : queried) {
            if (accounts.containsKey(credential)) {
              resolved.put(credential, accounts.get(credential));
            }
          }
          return new Accounts(queried, resolved, 0);
        }

        @Override
        public long accountsVersion() {
          return 0;
        }
      };
    }

    /**
     * A source that answers as {@code LedgerStateTracker.validationCertState} does: only for what
     * it is asked, so a credential or pool nobody requested reads as unregistered.
     */
    com.zw3rk.bean.ledger.conway.CertStateSource source() {
      return (credentials, poolIds) -> {
        requests.add(new Request(new LinkedHashSet<>(credentials), new LinkedHashSet<>(poolIds)));
        Map<Credential, Long> stakes = new HashMap<>();
        Map<Credential, Long> dreps = new HashMap<>();
        for (Credential credential : credentials) {
          if (certState.isStakeRegistered(credential)) {
            stakes.put(credential, KEY_DEPOSIT);
          }
          if (certState.isDRepRegistered(credential)) {
            dreps.put(credential, DREP_DEPOSIT);
          }
        }
        Map<String, Long> pools = new HashMap<>();
        for (String poolId : poolIds) {
          if (certState.isPoolRegistered(poolId)) {
            pools.put(poolId, 0L);
          }
        }
        return new CertState(stakes, Map.of(), pools, dreps, Map.of());
      };
    }

    /** A full-validation mempool over {@code inputs}, wired to this tip as the node wires it. */
    Mempool mempool(int major, Transaction.Input... inputs) {
      Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
      for (Transaction.Input in : inputs) {
        utxo.put(in, UtxoEntry.ofCoin(INPUT));
      }
      Mempool mempool = new Mempool(utxo, pparams(), -1, 1 << 20);
      mempool.setRewardAccounts(accountsView());
      mempool.setCertStateSource(source());
      mempool.requireCertState();
      mempool.setProtocolMajor(major);
      return mempool;
    }

    /**
     * An armed validator (the mempool and forge posture) over {@code inputs} at protocol major
     * {@code major}, judging against this tip: the accounts, the cert state and the DReps.
     */
    LedgerValidator armed(int major, Transaction.Input... inputs) {
      LedgerValidator validator = bare(major, inputs);
      validator.enforceRegistrationRules();
      validator.setRewardAccounts(accountsView());
      validator.pinDRepRegistrations(new CertState.DRepRegistrations(certState));
      return validator;
    }

    /** A validator in the chain-data posture (nothing armed), over this tip's cert state. */
    LedgerValidator bare(int major, Transaction.Input... inputs) {
      Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
      for (Transaction.Input in : inputs) {
        utxo.put(in, UtxoEntry.ofCoin(INPUT));
      }
      LedgerValidator validator = new LedgerValidator(utxo, pparams());
      validator.setProtocolMajor(major);
      validator.setCertState(certState);
      validator.setRewardAccounts(accountsView());
      validator.setEpochOfSlot(slot -> slot / 86_400);
      return validator;
    }
  }

  // ---- certificates -------------------------------------------------------------------------

  static Cert regStake() {
    return new Cert.RegStaking(STAKE, OptionalLong.of(KEY_DEPOSIT));
  }

  static Cert unregStake() {
    return new Cert.UnRegStaking(STAKE, OptionalLong.of(KEY_DEPOSIT));
  }

  static Cert regDRep() {
    return new Cert.RegDRep(DREP, DREP_DEPOSIT, Optional.empty());
  }

  static Cert unregDRep() {
    return new Cert.UnRegDRep(DREP, DREP_DEPOSIT);
  }

  static Cert regPool(byte[] poolId) {
    // HC29 encodes the certificate, and the wire has no empty reward account: the operator's own.
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(poolId, 0, rewardAccount, 1, 28);
    return new Cert.PoolRegister(
        poolId, filled(32, 0x44), null, 0, 0, 0.0, rewardAccount, List.of(), List.of());
  }

  static Cert retire(byte[] poolId) {
    return new Cert.PoolRetire(poolId, 3);
  }

  static Cert delegatePool(byte[] poolId) {
    return new Cert.DelegStaking(STAKE, new Cert.Delegatee.Stake(poolId));
  }

  static Cert delegateDRep(Cert.DRep drep) {
    return new Cert.DelegStaking(STAKE, new Cert.Delegatee.Vote(drep));
  }

  static Cert delegateBoth(byte[] poolId, Cert.DRep drep) {
    return new Cert.DelegStaking(STAKE, new Cert.Delegatee.StakeVote(poolId, drep));
  }

  static Cert.DRep drepCred() {
    return new Cert.DRep.Cred(DREP);
  }

  // ---- transactions ---------------------------------------------------------------------------

  /** A transaction carrying {@code certs}, balanced over the deposits and refunds they declare. */
  static Transaction tx(int seed, Transaction.Input in, List<Cert> certs) {
    long deposits = 0;
    long refunds = 0;
    boolean pool = false;
    for (Cert cert : certs) {
      switch (cert) {
        case Cert.RegStaking r -> deposits += r.deposit().orElse(0);
        case Cert.RegDeleg r -> deposits += r.deposit();
        case Cert.RegDRep r -> deposits += r.deposit();
        case Cert.UnRegStaking u -> refunds += u.refund().orElse(0);
        case Cert.UnRegDRep u -> refunds += u.refund();
        case Cert.PoolRegister p -> pool = true;
        default -> {
          // delegations and retirements move no coin
        }
      }
    }
    return new Transaction(
        Blake2b.hash256(new byte[] {0x50, 0x11, (byte) seed}),
        List.of(in),
        List.of(
            new Transaction.Output(
                com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(INPUT + refunds - deposits - FEE))),
        FEE,
        0,
        0,
        new Certificates(0, 0, pool, deposits, refunds, new ArrayList<>(certs)));
  }

  /**
   * {@link #tx} pledging {@code collateral}, for a chain-invalid ({@code is_valid = false}) block.
   */
  static Transaction txWithCollateral(
      int seed, Transaction.Input in, Transaction.Input collateral, List<Cert> certs) {
    Transaction base = tx(seed, in, certs);
    return new Transaction(
        base.txId(),
        base.inputs(),
        base.outputs(),
        base.fee(),
        0,
        0,
        base.certificates(),
        new Transaction.Collateral(List.of(collateral), null, 0));
  }

  static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  static ConwayBlockBody.BlockTransaction blockTx(Transaction tx, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(10, 0), noWits(), filled(10, 0), null, valid);
  }

  static WitnessSet noWits() {
    return new WitnessSet(List.of());
  }

  static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }
}
