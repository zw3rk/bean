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

import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;

/**
 * When each registered DRep stops counting in a RATIFY tally, and how many epochs passed with
 * nothing to vote on: upstream's {@code drepExpiry} of every entry of {@code vsDReps} and {@code
 * vsNumDormantEpochs} (the {@code VState} of the certificate state). The one implementation of the
 * rules below, shared by the node's governance fold and the accounting projection.
 *
 * <p>The rules, at cardano-ledger {@code a8202cd7f3} under {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway} (the relays' {@code cardano-ledger-conway-1.22.1.0}
 * has the same text; its line numbers are in brackets):
 *
 * <ol>
 *   <li><b>A transaction that tables a proposal</b>, while the counter is above 0: every expiry
 *       grows by the counter, unless the sum is still below the current epoch, and the counter
 *       becomes 0 ({@code Rules/Certs.hs:266-277} and {@code :317-338} [262-273, 313-334]).
 *   <li><b>A DRep's vote</b>: the expiry of that DRep, if it is registered, becomes {@code epoch +
 *       dRepActivity - counter} ({@code Rules/Certs.hs:281-300} [277-296]; {@code
 *       computeDRepExpiry} at {@code Rules/GovCert.hs:294-306} [297-309]).
 *   <li><b>{@code reg_drep}</b>: the same value from protocol version 10 on; in version 9 {@code
 *       epoch + dRepActivity} without the counter ({@code Rules/GovCert.hs:210-232} and {@code
 *       :278-292} [213-235, 281-295]). <b>{@code update_drep}</b>: {@code epoch + dRepActivity -
 *       counter} in every version ({@code :256-270} [259-273]). <b>{@code unreg_drep}</b> removes
 *       the DRep ({@code :234-255} [237-258]).
 *   <li><b>An epoch boundary</b> that leaves no proposal with {@code enteredEpoch <=
 *       gasExpiresAfter}: the counter grows by one ({@code Rules/Epoch.hs:199-205}, called at
 *       {@code :345} [202-208, 348]).
 * </ol>
 *
 * <p>Rules 1 and 2 run, in that order, before the transaction's certificates, in every protocol
 * version: to version 10 in the base case of CERTS ({@code Rules/Certs.hs:232-249} [228-245]), from
 * 11 on in LEDGER ahead of CERTS ({@code Rules/Ledger.hs:399-407} [413-421]). {@link #applyTx}
 * keeps that order. {@code dRepActivity} is the parameter in force when the transaction is applied.
 *
 * <p>RATIFY leaves a DRep out of both sides of the ratio when {@code reCurrentEpoch > drepExpiry}
 * and when it is not registered ({@code Rules/Ratify.hs:264-267} [264-267]); {@link #expiredAt}
 * answers both. The map and the epoch are the ones frozen with the DRep pulser ({@code
 * Governance.hs:504-505} [506-507]).
 *
 * <p><b>Tracked or not.</b> A state that was never given the DRep expiries of the point it starts
 * from (a governance checkpoint older than format 4, a snapshot whose {@code VState} did not
 * decode, a fold that has no {@code dRepActivity}) is {@link #UNTRACKED}: it knows no expiry, says
 * so, and stays that way whatever is folded into it. Mixing a DRep it saw register with DReps it
 * never saw would call the latter unregistered and drop their No from the tally. A caller that
 * finds {@link #tracked} false must not use {@link #expiredAt}.
 *
 * <p>Immutable. The expiries are held in a {@link PersistentMap}, so a fold costs in proportion to
 * the DReps it touches and an earlier state stays valid (the governance fold keeps the state from
 * before a block as that block's undo). Iteration order depends on the keys alone.
 */
public final class DRepActivity {

  /** Script flag first, then the hash bytes, unsigned: the gov checkpoint's credential order. */
  private static final Comparator<Credential> CREDENTIAL_ORDER =
      Comparator.comparing(Credential::isScript)
          .thenComparing(Credential::hash, Arrays::compareUnsigned);

  /** No expiry is known. Every fold returns this same state. */
  public static final DRepActivity UNTRACKED =
      new DRepActivity(false, PersistentMap.empty(CREDENTIAL_ORDER), 0L);

  /** No DRep is registered and no epoch was dormant: the state at Conway's first block. */
  public static final DRepActivity EMPTY =
      new DRepActivity(true, PersistentMap.empty(CREDENTIAL_ORDER), 0L);

  private final boolean tracked;
  private final PersistentMap<Credential, Long> expiry;
  private final long numDormantEpochs;

  private DRepActivity(
      boolean tracked, PersistentMap<Credential, Long> expiry, long numDormantEpochs) {
    this.tracked = tracked;
    this.expiry = expiry;
    this.numDormantEpochs = numDormantEpochs;
  }

  /**
   * A tracked state from its parts: {@code vsDReps}' expiries and {@code vsNumDormantEpochs} of a
   * ledger snapshot, or the fields of a governance checkpoint.
   */
  public static DRepActivity of(Map<Credential, Long> expiryByDRep, long numDormantEpochs) {
    Objects.requireNonNull(expiryByDRep, "expiryByDRep");
    if (numDormantEpochs < 0) {
      throw new IllegalArgumentException("numDormantEpochs " + numDormantEpochs);
    }
    return new DRepActivity(
        true, PersistentMap.copyOf(expiryByDRep, CREDENTIAL_ORDER), numDormantEpochs);
  }

  /** Whether this state knows the DRep expiries (see the class comment). */
  public boolean tracked() {
    return tracked;
  }

  /** {@code vsNumDormantEpochs}. */
  public long numDormantEpochs() {
    return numDormantEpochs;
  }

  /** Each registered DRep's {@code drepExpiry}. Unmodifiable; the order depends on the keys. */
  public Map<Credential, Long> expiries() {
    return Collections.unmodifiableMap(expiry);
  }

  /** {@code drepExpiry} of {@code dRep}, or empty when it is not registered. */
  public OptionalLong expiryOf(Credential dRep) {
    Long e = expiry.get(dRep);
    return e == null ? OptionalLong.empty() : OptionalLong.of(e);
  }

  /**
   * Whether RATIFY at {@code reCurrentEpoch} leaves {@code dRep} out of the ratio: it is not
   * registered, or {@code reCurrentEpoch > drepExpiry} ({@code Rules/Ratify.hs:264-267}).
   *
   * @throws IllegalStateException on an untracked state, which knows no expiry
   */
  public boolean expiredAt(Credential dRep, long reCurrentEpoch) {
    if (!tracked) {
      throw new IllegalStateException("DRep expiry is not tracked");
    }
    Long e = expiry.get(dRep);
    return e == null || reCurrentEpoch > e;
  }

  /** One DRep certificate, in the order the transaction carries them. */
  public sealed interface Step {
    Credential dRep();

    /** {@code reg_drep}. */
    record Register(Credential dRep) implements Step {}

    /** {@code update_drep}. */
    record Update(Credential dRep) implements Step {}

    /** {@code unreg_drep}. */
    record Unregister(Credential dRep) implements Step {}
  }

  /**
   * What one valid transaction contributes: whether it tables a proposal, the DReps that vote in it
   * and its DRep certificates in certificate order.
   */
  public record TxActivity(boolean tablesProposal, Set<Credential> dRepVoters, List<Step> steps) {

    public TxActivity {
      dRepVoters = Set.copyOf(dRepVoters);
      steps = List.copyOf(steps);
    }

    /** Whether this transaction can change the state at all. */
    public boolean isEmpty() {
      return !tablesProposal && dRepVoters.isEmpty() && steps.isEmpty();
    }

    /** The DRep voters of {@code gov} and the DRep certificates of {@code certs}. */
    public static TxActivity of(Governance.TxGovernance gov, DelegationCerts.TxDelegations certs) {
      Set<Credential> voters = new java.util.LinkedHashSet<>();
      for (Governance.Voter voter : gov.votes().keySet()) {
        switch (voter.role()) {
          case DREP_KEY -> voters.add(Credential.keyHash(voter.hash()));
          case DREP_SCRIPT -> voters.add(Credential.scriptHash(voter.hash()));
          default -> {
            /* a committee member or a pool: no DRep expiry moves */
          }
        }
      }
      return new TxActivity(!gov.proposals().isEmpty(), voters, certs.dRepSteps());
    }
  }

  /**
   * Fold one valid transaction applied in {@code currentEpoch}: rule 1, rule 2, then the
   * certificates (rule 3), as upstream orders them.
   *
   * @param dRepActivity the {@code dRepActivity} parameter in force for the transaction
   * @param protocolMajor the protocol major in force; 9 is the Conway bootstrap phase
   */
  public DRepActivity applyTx(
      TxActivity tx, long currentEpoch, long dRepActivity, int protocolMajor) {
    if (!tracked || tx.isEmpty()) {
      return this;
    }
    if (currentEpoch < 0 || dRepActivity < 0) {
      throw new IllegalArgumentException(
          "epoch " + currentEpoch + ", dRepActivity " + dRepActivity);
    }
    PersistentMap<Credential, Long> next = expiry;
    long dormant = numDormantEpochs;
    if (tx.tablesProposal() && dormant != 0) {
      // updateDormantDRepExpiry: bump every DRep that the bump keeps unexpired, reset the counter.
      for (Map.Entry<Credential, Long> e : expiry.entrySet()) {
        long bumped = Math.addExact(e.getValue(), dormant);
        if (bumped >= currentEpoch) {
          next = next.with(e.getKey(), bumped);
        }
      }
      dormant = 0;
    }
    // computeDRepExpiry: (epoch + dRepActivity) - dormant. Upstream subtracts epoch numbers
    // unsigned; the counter never exceeds the epoch it was counted in, so the result is >= 0.
    long active = Math.subtractExact(Math.addExact(currentEpoch, dRepActivity), dormant);
    for (Credential voter : tx.dRepVoters()) {
      if (next.containsKey(voter)) { // Map.adjust: a vote of an unregistered DRep moves nothing
        next = next.with(voter, active);
      }
    }
    for (Step step : tx.steps()) {
      switch (step) {
        case Step.Register r ->
            next =
                next.with(
                    r.dRep(),
                    protocolMajor == VoteDelegationState.CONWAY_GENESIS_MAJOR
                        ? Math.addExact(currentEpoch, dRepActivity)
                        : active);
        case Step.Update u -> {
          if (next.containsKey(u.dRep())) {
            next = next.with(u.dRep(), active);
          }
        }
        case Step.Unregister u -> next = next.without(u.dRep());
      }
    }
    return next == expiry && dormant == numDormantEpochs
        ? this
        : new DRepActivity(true, next, dormant);
  }

  /**
   * Rule 4: the state after an epoch boundary that left no proposal to vote on. The caller decides
   * that from the proposals the boundary keeps ({@link #boundaryIsDormant}).
   */
  public DRepActivity afterDormantEpoch() {
    return tracked ? new DRepActivity(true, expiry, Math.addExact(numDormantEpochs, 1L)) : this;
  }

  /**
   * Whether the boundary into {@code enteredEpoch} counts a dormant epoch: none of the proposals it
   * keeps has {@code enteredEpoch <= gasExpiresAfter} ({@code Rules/Epoch.hs:201-205}).
   *
   * @param expiresAfterOfKept {@code gasExpiresAfter} of every proposal still tabled after the
   *     boundary removed the enacted, the expired and their dependants
   */
  public static boolean boundaryIsDormant(long enteredEpoch, Iterable<Long> expiresAfterOfKept) {
    for (long expiresAfter : expiresAfterOfKept) {
      if (enteredEpoch <= expiresAfter) {
        return false;
      }
    }
    return true;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof DRepActivity other
        && tracked == other.tracked
        && numDormantEpochs == other.numDormantEpochs
        && expiry.equals(other.expiry);
  }

  @Override
  public int hashCode() {
    return Objects.hash(tracked, numDormantEpochs, expiry);
  }

  @Override
  public String toString() {
    return tracked
        ? "DRepActivity[" + expiry.size() + " DReps, dormant " + numDormantEpochs + "]"
        : "DRepActivity[untracked]";
  }
}
