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

import static com.zw3rk.bean.ledger.conway.ConwayCbor.readCredential;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * Conway vote-delegation + DRep-lifecycle certificate decoders — the {@code stake→DRep} bindings
 * needed to build a <b>DRep stake distribution</b>. Increment 3a of the live-pparams enactment
 * milestone ({@code lode/plan/conway-governance-pparam-enactment.md}): bean's existing {@link
 * ConwayTx} certificate pass summarises deposits/witnesses and <em>skips</em> the DRep targets
 * (deferred); this is a separate, focused, independently-tested pass that extracts only the
 * delegation content, leaving the consensus-critical deposit path untouched.
 *
 * <p>Grounded in the upstream Conway CDDL ({@code eras/conway/impl/cddl/data/conway.cddl}). The
 * certificate forms that bind a stake credential to a DRep:
 *
 * <pre>
 *   (9,  stake_credential, drep)                          delegation_to_drep
 *   (10, stake_credential, pool_keyhash, drep)            delegation_to_stake_pool_and_drep
 *   (12, stake_credential, drep, coin)                    account_registration_delegation_to_drep
 *   (13, stake_credential, pool_keyhash, drep, coin)      account_registration_delegation_to_pool_and_drep
 * </pre>
 *
 * and the DRep-set lifecycle: {@code (16, drep_credential, coin, anchor/nil)} register, {@code (17,
 * drep_credential, coin)} unregister, {@code (18, drep_credential, anchor/nil)} update (no
 * membership or delegation change; it renews the DRep's expiry, {@link TxDelegations#dRepSteps}).
 * {@code credential = [0, addr_keyhash // 1, script_hash]}; {@code drep = [0, addr_keyhash // 1,
 * script_hash // 2 // 3]} (2 = always-abstain, 3 = always-no-confidence).
 *
 * <p><b>K-ENACTSEED</b> also extracts the constitutional committee's hot-key lifecycle, because a
 * from-genesis node has no snapshot {@code VState} to seed it from and RATIFY counts a committee
 * member's vote only through its <em>hot</em> credential:
 *
 * <pre>
 *   (14, committee_cold_credential, committee_hot_credential)   auth_committee_hot
 *   (15, committee_cold_credential, anchor/nil)                 resign_committee_cold
 * </pre>
 *
 * <p>All other certificate tags are consumed but not modelled (they carry neither a DRep delegation
 * nor a committee authorization).
 */
public final class DelegationCerts {

  private DelegationCerts() {}

  /** The target of a vote-delegation: {@code drep}. */
  public sealed interface DRep {
    /**
     * A registered DRep identified by its key- or script-credential ({@code [0,kh]}/{@code
     * [1,sh]}).
     */
    record Credentialed(Credential credential) implements DRep {}

    /** The {@code always-abstain} pseudo-DRep ({@code [2]}). */
    record Abstain() implements DRep {}

    /** The {@code always-no-confidence} pseudo-DRep ({@code [3]}). */
    record NoConfidence() implements DRep {}
  }

  /** A single {@code stake_credential → drep} vote delegation cast by a certificate. */
  public record VoteDelegation(Credential staker, DRep target) {}

  /**
   * One DRep-delegation effect, in certificate order. Upstream CERTS is a left fold ({@code
   * GovCert.hs:233-254}, {@code Deleg.hs} {@code processDelegationInternal}). The type buckets
   * above do not carry that order; {@link TxDelegations#certificateOrder()} does.
   */
  public sealed interface CertificateStep {
    record RegisterDRep(Credential drep) implements CertificateStep {}

    record UnregisterDRep(Credential drep) implements CertificateStep {}

    record DeregisterStake(Credential staker) implements CertificateStep {}

    record Delegate(VoteDelegation delegation) implements CertificateStep {}
  }

  /**
   * One committee cold credential's hot-key change, in certificate order: {@code hot} present is an
   * {@code auth_committee_hot} (tag 14) binding that hot credential, {@code hot} empty is a {@code
   * resign_committee_cold} (tag 15) removing whatever was bound. Both live in <b>one ordered
   * list</b> rather than two, so a transaction that resigns and re-authorizes the same cold
   * credential folds in the ledger's certificate order instead of an invented one.
   *
   * <p>The hot credential is the only one a committee vote is cast under, so RATIFY cannot count a
   * member without it.
   */
  public record CommitteeCert(Credential cold, java.util.Optional<Credential> hot) {}

  /**
   * The DRep- and committee-relevant certificate content of one transaction body: the vote
   * delegations it casts, the DRep registrations/unregistrations it performs, and the committee
   * hot-key authorizations / cold resignations it records (all in certificate order).
   */
  public record TxDelegations(
      List<VoteDelegation> voteDelegations,
      List<Credential> dRepRegistrations,
      List<Credential> dRepUnregistrations,
      List<CommitteeCert> committeeCerts,
      List<Credential> stakeDeregistrations,
      List<CertificateStep> certificateOrder,
      List<DRepActivity.Step> dRepSteps) {

    public TxDelegations {
      certificateOrder = certificateOrder == null ? List.of() : List.copyOf(certificateOrder);
      dRepSteps = dRepSteps == null ? List.of() : List.copyOf(dRepSteps);
    }

    /**
     * Without the {@code update_drep} certificates: {@link #dRepSteps} is the registrations and
     * unregistrations of {@code certificateOrder}, in that order. {@link #decodeCertificates}
     * passes the list with the updates in their place.
     */
    public TxDelegations(
        List<VoteDelegation> voteDelegations,
        List<Credential> dRepRegistrations,
        List<Credential> dRepUnregistrations,
        List<CommitteeCert> committeeCerts,
        List<Credential> stakeDeregistrations,
        List<CertificateStep> certificateOrder) {
      this(
          voteDelegations,
          dRepRegistrations,
          dRepUnregistrations,
          committeeCerts,
          stakeDeregistrations,
          certificateOrder,
          lifecycleOf(certificateOrder));
    }

    /** The DRep registrations and unregistrations of {@code order}, in order. */
    private static List<DRepActivity.Step> lifecycleOf(List<CertificateStep> order) {
      List<DRepActivity.Step> steps = new ArrayList<>();
      if (order != null) {
        for (CertificateStep step : order) {
          if (step instanceof CertificateStep.RegisterDRep r) {
            steps.add(new DRepActivity.Step.Register(r.drep()));
          } else if (step instanceof CertificateStep.UnregisterDRep u) {
            steps.add(new DRepActivity.Step.Unregister(u.drep()));
          }
        }
      }
      return steps;
    }

    /**
     * Bucket constructor. Callers that never saw a wire order keep the historical grouped fold
     * (registrations, unregistrations, stake deregistrations, vote delegations). {@link
     * #decodeCertificates} passes the real certificate order instead.
     */
    public TxDelegations(
        List<VoteDelegation> voteDelegations,
        List<Credential> dRepRegistrations,
        List<Credential> dRepUnregistrations,
        List<CommitteeCert> committeeCerts,
        List<Credential> stakeDeregistrations) {
      this(
          voteDelegations,
          dRepRegistrations,
          dRepUnregistrations,
          committeeCerts,
          stakeDeregistrations,
          groupedOrder(
              dRepRegistrations, dRepUnregistrations, stakeDeregistrations, voteDelegations));
    }

    /**
     * The pre-stake-deregistration form. A transaction with no stake deregistration is exactly this
     * case, so existing call sites stay source-compatible.
     */
    public TxDelegations(
        List<VoteDelegation> voteDelegations,
        List<Credential> dRepRegistrations,
        List<Credential> dRepUnregistrations,
        List<CommitteeCert> committeeCerts) {
      this(voteDelegations, dRepRegistrations, dRepUnregistrations, committeeCerts, List.of());
    }

    /**
     * The DRep-only form. Kept as a secondary constructor so the many callers that predate the
     * committee field — and the tests that pin DRep behaviour — read unchanged; a transaction with
     * no committee certificates is exactly this case.
     */
    public TxDelegations(
        List<VoteDelegation> voteDelegations,
        List<Credential> dRepRegistrations,
        List<Credential> dRepUnregistrations) {
      this(voteDelegations, dRepRegistrations, dRepUnregistrations, List.of());
    }

    public static final TxDelegations EMPTY = new TxDelegations(List.of(), List.of(), List.of());

    /**
     * The pre-wire-order fold: every registration, then every unregistration, then every stake
     * deregistration, then every vote delegation. Synthetic callers have no certificate order.
     */
    private static List<CertificateStep> groupedOrder(
        List<Credential> dRepRegistrations,
        List<Credential> dRepUnregistrations,
        List<Credential> stakeDeregistrations,
        List<VoteDelegation> voteDelegations) {
      List<CertificateStep> steps = new ArrayList<>();
      for (Credential drep : dRepRegistrations) {
        steps.add(new CertificateStep.RegisterDRep(drep));
      }
      for (Credential drep : dRepUnregistrations) {
        steps.add(new CertificateStep.UnregisterDRep(drep));
      }
      for (Credential staker : stakeDeregistrations) {
        steps.add(new CertificateStep.DeregisterStake(staker));
      }
      for (VoteDelegation vote : voteDelegations) {
        steps.add(new CertificateStep.Delegate(vote));
      }
      return steps;
    }

    /**
     * Whether this transaction changes no delegation, registration or committee key. An {@code
     * update_drep} alone leaves this true: it is in {@link #dRepSteps} only, and moves nothing but
     * that DRep's expiry.
     */
    public boolean isEmpty() {
      return voteDelegations.isEmpty()
          && dRepRegistrations.isEmpty()
          && dRepUnregistrations.isEmpty()
          && committeeCerts.isEmpty()
          && stakeDeregistrations.isEmpty();
    }
  }

  // ---- decoders ------------------------------------------------------------------------------

  /**
   * Extract the delegation certificates (tx body key 4) from a raw Conway {@code transaction_body},
   * ignoring all other keys. The wire is preserved for hashing elsewhere; this only reads key 4.
   */
  public static TxDelegations fromTxBody(byte[] rawTxBody) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(rawTxBody, TxPartGrammar.Part.BODY)));
    TxDelegations[] out = {TxDelegations.EMPTY};
    forEachMapEntry(
        r,
        () -> {
          long key = r.readUInt();
          if (key == 4) {
            out[0] = decodeCertificates(r);
          } else {
            r.skipValue();
          }
        });
    // See StakeDelegationCerts.fromTxBody: a reader that stops early loses certificates silently.
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after transaction_body");
    }
    return out[0];
  }

  /**
   * Decode the {@code certificates} array (tolerating the optional set tag 258), extracting the
   * vote-delegation and DRep-lifecycle certificates and consuming the rest.
   */
  public static TxDelegations decodeCertificates(CborReader r) {
    List<VoteDelegation> delegations = new ArrayList<>();
    List<Credential> registrations = new ArrayList<>();
    List<Credential> unregistrations = new ArrayList<>();
    List<CommitteeCert> committeeCerts = new ArrayList<>();
    List<Credential> stakeDeregistrations = new ArrayList<>();
    List<CertificateStep> order = new ArrayList<>();
    List<DRepActivity.Step> dRepSteps = new ArrayList<>();
    forEachItem(
        r,
        () -> {
          long n = r.readArrayHeader(); // [tag, ...fields]
          int tag = new StrictCborReader(r).readWord32();
          int read = 1; // the discriminant
          switch (tag) {
            case 1, 8 -> { // stake deregistration: drop this account's DRep delegation
              Credential staker = readCredential(r);
              stakeDeregistrations.add(staker);
              order.add(new CertificateStep.DeregisterStake(staker));
              read += 1;
            }
            case 9 -> { // (9, stake_credential, drep)
              Credential staker = readCredential(r);
              DRep drep = decodeDRep(r);
              VoteDelegation vote = new VoteDelegation(staker, drep);
              delegations.add(vote);
              order.add(new CertificateStep.Delegate(vote));
              read += 2;
            }
            case 10 -> { // (10, stake_credential, pool_keyhash, drep)
              Credential staker = readCredential(r);
              r.skipValue(); // pool_keyhash
              DRep drep = decodeDRep(r);
              VoteDelegation vote = new VoteDelegation(staker, drep);
              delegations.add(vote);
              order.add(new CertificateStep.Delegate(vote));
              read += 3;
            }
            case 12 -> { // (12, stake_credential, drep, coin)
              Credential staker = readCredential(r);
              DRep drep = decodeDRep(r);
              VoteDelegation vote = new VoteDelegation(staker, drep);
              delegations.add(vote);
              order.add(new CertificateStep.Delegate(vote));
              read += 2; // coin consumed by the trailing skip
            }
            case 13 -> { // (13, stake_credential, pool_keyhash, drep, coin)
              Credential staker = readCredential(r);
              r.skipValue(); // pool_keyhash
              DRep drep = decodeDRep(r);
              VoteDelegation vote = new VoteDelegation(staker, drep);
              delegations.add(vote);
              order.add(new CertificateStep.Delegate(vote));
              read += 3; // coin consumed by the trailing skip
            }
            case 14 -> { // (14, committee_cold_credential, committee_hot_credential)
              Credential cold = readCredential(r);
              Credential hot = readCredential(r);
              committeeCerts.add(new CommitteeCert(cold, java.util.Optional.of(hot)));
              read += 2;
            }
            case 15 -> { // (15, committee_cold_credential, anchor/nil)
              committeeCerts.add(new CommitteeCert(readCredential(r), java.util.Optional.empty()));
              read += 1; // anchor consumed by the trailing skip
            }
            case 16 -> { // (16, drep_credential, coin, anchor/nil)
              Credential drep = readCredential(r);
              registrations.add(drep);
              order.add(new CertificateStep.RegisterDRep(drep));
              dRepSteps.add(new DRepActivity.Step.Register(drep));
              read += 1; // coin + anchor consumed by the trailing skip
            }
            case 17 -> { // (17, drep_credential, coin)
              Credential drep = readCredential(r);
              unregistrations.add(drep);
              order.add(new CertificateStep.UnregisterDRep(drep));
              dRepSteps.add(new DRepActivity.Step.Unregister(drep));
              read += 1; // coin consumed by the trailing skip
            }
            case 18 -> { // (18, drep_credential, anchor/nil): renews the DRep's expiry
              dRepSteps.add(new DRepActivity.Step.Update(readCredential(r)));
              read += 1; // anchor consumed by the trailing skip
            }
            // Every other certificate carries neither a DRep delegation, a DRep lifecycle step nor
            // a committee authorization: skip whole.
            default -> {}
          }
          // Consume any fields of this certificate we did not read (to the break, for an indefinite
          // one), to leave the reader aligned.
          RecordFraming.skipRest(r, n, read);
        });
    return new TxDelegations(
        delegations,
        registrations,
        unregistrations,
        committeeCerts,
        stakeDeregistrations,
        order,
        dRepSteps);
  }

  /** {@code drep = [0, addr_keyhash // 1, script_hash // 2 // 3]}. */
  private static DRep decodeDRep(CborReader r) {
    long n = r.readArrayHeader();
    int tag = new StrictCborReader(r).readWord32();
    int read = 1;
    DRep drep =
        switch (tag) {
          case 0 -> {
            DRep d =
                new DRep.Credentialed(Credential.keyHash(CborSegments.bytes(r.readByteString())));
            read = 2;
            yield d;
          }
          case 1 -> {
            DRep d =
                new DRep.Credentialed(
                    Credential.scriptHash(CborSegments.bytes(r.readByteString())));
            read = 2;
            yield d;
          }
          case 2 -> new DRep.Abstain();
          case 3 -> new DRep.NoConfidence();
          default -> throw new IllegalStateException("unknown drep tag " + tag);
        };
    RecordFraming.skipRest(r, n, read);
    return drep;
  }

  // ---- small CBOR helpers (mirroring Governance's / ConwayTx's private conventions) -----------

  /**
   * Iterate a CBOR array (definite or indefinite), tolerating an optional set tag — which, when
   * present, must be exactly 258 (BEAN-AR2-23; upstream {@code allowTag setTag}, cardano-ledger
   * 9edd1c66 {@code Binary/Decoding/Decoder.hs:872-873, 1357-1364}). The {@code certificates} field
   * this reads (tx body key 4) is an {@code OSet TxCert} upstream, so a non-258 tag fails the whole
   * transaction decode; {@link ConwayTx#decodeCertificates} on the validation path already enforced
   * it, this monitor-side copy did not.
   */
  private static void forEachItem(CborReader r, Runnable item) {
    if (r.peekMajorType() == 6) {
      ConwayCbor.requireSetTag258(r); // optional set tag — if present must be 258
    }
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        item.run();
      }
    } else {
      for (long i = 0; i < n; i++) {
        item.run();
      }
    }
  }

  /** Iterate a CBOR map's entries (definite or indefinite); {@code entry} reads key then value. */
  private static void forEachMapEntry(CborReader r, Runnable entry) {
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.run();
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.run();
      }
    }
  }
}
