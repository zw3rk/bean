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
import java.util.Optional;

/**
 * Conway <b>stake-side</b> certificate decoder — the {@code stake_credential → pool_keyhash}
 * bindings, stake-key (de)registrations, and pool registration/retirement needed to maintain a live
 * <b>stake distribution</b> for Praos leader election (plan 1b, {@code
 * lode/plan/block-producer-readiness.md}).
 *
 * <p>This is the deliberate counterpart to {@link DelegationCerts}, which extracts the
 * <em>vote</em> side ({@code stake → DRep}) and {@code skipValue()}s the {@code pool_keyhash}.
 * Neither this pass nor that one touches {@link ConwayTx}'s consensus-critical deposit/witness
 * certificate pass — each is a focused, independently-tested read of certificate key 4, leaving the
 * others untouched (zero-conflict with concurrent header/phase-1/phase-2 work).
 *
 * <p>Grounded in the upstream Conway CDDL ({@code eras/conway/impl/cddl/data/conway.cddl}). The
 * certificate forms that bind a stake credential to a pool, (de)register a stake credential, or
 * register/retire a pool:
 *
 * <pre>
 *   (0,  stake_credential)                                  stake_registration   (deprecated; no deposit)
 *   (1,  stake_credential)                                  stake_deregistration (deprecated)
 *   (2,  stake_credential, pool_keyhash)                    stake_delegation
 *   (3,  pool_keyhash, vrf_keyhash, ...)                    pool_registration
 *   (4,  pool_keyhash, epoch_no)                            pool_retirement
 *   (7,  stake_credential, coin)                            reg_cert
 *   (8,  stake_credential, coin)                            unreg_cert
 *   (10, stake_credential, pool_keyhash, drep)              stake_vote_deleg_cert
 *   (11, stake_credential, pool_keyhash, coin)              stake_reg_deleg_cert        (registers + delegates)
 *   (12, stake_credential, drep, coin)                      vote_reg_deleg_cert         (registers, no pool)
 *   (13, stake_credential, pool_keyhash, drep, coin)        stake_vote_reg_deleg_cert   (registers + delegates)
 * </pre>
 *
 * Certificates 9 (vote-only), 14–18 (committee/DRep) carry no stake/pool binding and are consumed
 * but not modelled here. {@code credential = [0, addr_keyhash // 1, script_hash]}; {@code
 * pool_keyhash} and {@code vrf_keyhash} are bare 28-/32-byte strings. {@code pool_registration}
 * (tag 3) is decoded in full: the operator key hash (= pool id) and VRF key hash feed the
 * leader-election distribution, and the reward-relevant {@link PoolParameters} (pledge, cost,
 * margin {@code unit_interval}, reward-account credential, owner credentials) feed the epoch reward
 * calculation; relays and pool metadata are consumed but not modelled.
 */
public final class StakeDelegationCerts {

  private StakeDelegationCerts() {}

  /**
   * One stake-side certificate effect, in the position it occupied in the transaction (wire) order.
   *
   * <p>cardano-ledger applies {@code DELEG}/{@code POOL} certificates <b>strictly in transaction
   * order</b> (LEDGER → CERTS folds the certs list left-to-right), so the fold in {@link
   * LedgerState#applyStakeCerts} must honour it too. {@link TxStakeCerts#ordered()} carries the
   * certificates in that order; the type-bucketed lists ({@link TxStakeCerts#stakeRegistrations()}
   * etc.) remain for callers that only need presence, but must NOT be used to drive the fold — a
   * grouped fold (all registrations, then delegations, …, de-registrations last) diverges from the
   * chain on valid intra-tx patterns like {@code [dereg C, reg C]} or {@code [pool_retirement P,
   * pool_registration P]} and under-counts leadership σ (deep review LED-2).
   *
   * <p>A combined register+delegate certificate (Conway tags 11/13) decomposes into a {@link
   * StakeRegistration} immediately followed by a {@link PoolDelegation}, mirroring cardano-ledger's
   * {@code registerStakeKey >> delegate} order within the one certificate.
   */
  public sealed interface StakeCert
      permits StakeRegistration,
          StakeDeregistration,
          PoolDelegation,
          PoolRegistration,
          PoolRetirement,
          LeiosKeyRegistration,
          DRepRegistration,
          DRepDeregistration,
          DRepAnchorUpdate,
          MirMove {}

  /**
   * A DRep registration ({@code reg_drep_cert}, tag 16) and the deposit it recorded.
   * L-REFUND-DREPSEED: upstream stores {@code drepDeposit = ppDRepDeposit} in the new {@code
   * DRepState}, and a chain-valid tag 16 declares exactly that parameter ({@code
   * ConwayDRepIncorrectDeposit} otherwise — {@code Conway/Rules/GovCert.hs:210-232}), so the
   * declared coin IS the recorded one.
   */
  public record DRepRegistration(Credential drep, long deposit) implements StakeCert {
    public DRepRegistration {
      java.util.Objects.requireNonNull(drep, "drep");
    }
  }

  /**
   * A DRep deregistration ({@code unreg_drep_cert}, tag 17): the DRep leaves {@code vsDReps} and
   * its recorded deposit is refunded ({@code Conway/Rules/GovCert.hs:234-255}).
   */
  public record DRepDeregistration(Credential drep) implements StakeCert {
    public DRepDeregistration {
      java.util.Objects.requireNonNull(drep, "drep");
    }
  }

  /**
   * A DRep anchor update ({@code reg_drep_cert}, tag 16, or {@code update_drep}, tag 18):
   * upstream stores the {@code StrictMaybe Anchor} in the DRep's {@code DRepState}
   * ({@code Conway/Rules/GovCert.hs:213-232, 281-295}), so the fold records it in the
   * canonical {@code 82 url hash} form cardano-ledger re-emits (see classifyAnchor below).
   * {@code anchorCbor} holds the canonical anchor item bytes ({@code [url, hash]}) or is empty for
   * an explicit {@code null} ({@code SNothing}, which clears a previously stored anchor on
   * re-registration). An absent update (a 2-arg registration shorthand, never the wire)
   * carries no anchor information at all.
   */
  public record DRepAnchorUpdate(Credential drep, Optional<byte[]> anchorCbor)
      implements StakeCert {
    public DRepAnchorUpdate {
      java.util.Objects.requireNonNull(drep, "drep");
      java.util.Objects.requireNonNull(anchorCbor, "anchorCbor");
      anchorCbor = anchorCbor.map(b -> b.clone());
    }

    @Override
    public Optional<byte[]> anchorCbor() {
      return anchorCbor.map(b -> b.clone());
    }
  }

  /**
   * A stake-credential registration (Conway {@code reg_cert} 7 / deprecated {@code
   * stake_registration} 0, and the registration half of the {@code *_reg_deleg} certs). {@code
   * deposit} is the explicit {@code coin} the Conway certs carry — empty for the deposit-less tag-0
   * form (the fold then falls back to the {@code keyDeposit} pparam).
   */
  public record StakeRegistration(Credential cred, java.util.OptionalLong deposit, int certIndex)
      implements StakeCert {
    public StakeRegistration {
      java.util.Objects.requireNonNull(cred, "cred");
      java.util.Objects.requireNonNull(deposit, "deposit");
    }

    /**
     * Backwards-compatible registration without a wire position: {@code certIndex} is -1 (no
     * certificate pointer is recorded for it).
     */
    public StakeRegistration(Credential cred, java.util.OptionalLong deposit) {
      this(cred, deposit, -1);
    }
  }

  /** A stake-credential de-registration (Conway {@code unreg_cert} 8 / deprecated tag 1). */
  public record StakeDeregistration(Credential cred) implements StakeCert {
    public StakeDeregistration {
      java.util.Objects.requireNonNull(cred, "cred");
    }
  }

  /** A {@code stake_credential → pool_keyhash} delegation cast by a certificate. */
  public record PoolDelegation(Credential staker, byte[] poolId) implements StakeCert {
    public PoolDelegation {
      poolId = poolId.clone();
    }

    /** The pool id bytes (28-byte cold-key hash). The returned array is a copy. */
    @Override
    public byte[] poolId() {
      return poolId.clone();
    }
  }

  /**
   * A pool registration: the pool id (operator key hash), its VRF key hash, and its reward-relevant
   * {@link PoolParameters} (pledge, cost, margin, reward account, owners). The id + VRF feed the
   * leader-election distribution; the parameters feed the epoch reward calculation.
   */
  public record PoolRegistration(byte[] poolId, byte[] vrfKeyHash, PoolParameters params)
      implements StakeCert {
    public PoolRegistration {
      poolId = poolId.clone();
      vrfKeyHash = vrfKeyHash.clone();
    }

    /** The pool id bytes (28-byte cold-key hash). The returned array is a copy. */
    @Override
    public byte[] poolId() {
      return poolId.clone();
    }

    /** The VRF key hash bytes. The returned array is a copy. */
    @Override
    public byte[] vrfKeyHash() {
      return vrfKeyHash.clone();
    }
  }

  /** A pool retirement: the pool id and the epoch at the end of which it retires. */
  public record PoolRetirement(byte[] poolId, long epoch) implements StakeCert {
    public PoolRetirement {
      poolId = poolId.clone();
    }

    /** The pool id bytes (28-byte cold-key hash). The returned array is a copy. */
    @Override
    public byte[] poolId() {
      return poolId.clone();
    }
  }

  /**
   * A pool's <b>Leios voting-key registration</b> (Dijkstra certificate tag 19, cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6048">#6048</a>): the registering
   * pool, its 96-byte compressed G2 BLS verification key, and the 48-byte proof of possession.
   *
   * <p>Registering again <em>renews</em> — upstream's rule is {@code spsBlsKeyL .~ SJust
   * (BlsKeyState blsKey currentEpoch)}, so rotation is simply re-registration, and the recorded
   * epoch is what activation and expiry are judged against.
   */
  public record LeiosKeyRegistration(byte[] poolId, byte[] blsPubKey, byte[] blsPop)
      implements StakeCert {
    public LeiosKeyRegistration {
      poolId = poolId.clone();
      blsPubKey = blsPubKey.clone();
      blsPop = blsPop.clone();
    }

    /** The registering pool's 28-byte cold-key hash. The returned array is a copy. */
    @Override
    public byte[] poolId() {
      return poolId.clone();
    }

    /** The 96-byte compressed G2 Leios verification key. The returned array is a copy. */
    @Override
    public byte[] blsPubKey() {
      return blsPubKey.clone();
    }

    /** The 48-byte compressed G1 proof of possession. The returned array is a copy. */
    @Override
    public byte[] blsPop() {
      return blsPop.clone();
    }
  }

  /**
   * A pre-Conway <b>move-instantaneous-rewards</b> effect (certificate tag 6, removed in Conway):
   * {@code move_instantaneous_reward = [ 0/1, {* stake_credential => delta_coin} / coin ]}. The
   * first field is the <b>source pot</b> — {@code 0} = reserves, {@code 1} = treasury (captured as
   * {@link #fromReserves}). The second is exclusive:
   *
   * <ul>
   *   <li>a <b>map</b> of per-credential signed {@code delta_coin} → the funds are credited to
   *       those reward accounts ({@link #rewardDeltas}; {@link #crossPotCoin} empty); or
   *   <li>a single <b>coin</b> → the funds are moved to the <em>other</em> pot ({@link
   *       #crossPotCoin} present; {@link #rewardDeltas} empty).
   * </ul>
   *
   * Applied by {@link LedgerState#applyMir}. The Shelley form is map-only with unsigned coins;
   * Allegra+ added the signed {@code delta_coin} and the cross-pot {@code coin} alternative.
   */
  public record MirMove(
      boolean fromReserves,
      java.util.Map<Credential, Long> rewardDeltas,
      java.util.OptionalLong crossPotCoin)
      implements StakeCert {

    public MirMove {
      rewardDeltas = java.util.Map.copyOf(rewardDeltas);
      java.util.Objects.requireNonNull(crossPotCoin, "crossPotCoin");
    }

    /** A MIR that credits reward accounts (per-credential signed deltas) drawn from a pot. */
    public static MirMove toRewards(
        boolean fromReserves, java.util.Map<Credential, Long> rewardDeltas) {
      return new MirMove(fromReserves, rewardDeltas, java.util.OptionalLong.empty());
    }

    /** A MIR that moves {@code coin} from the source pot to the other pot. */
    public static MirMove crossPot(boolean fromReserves, long coin) {
      return new MirMove(fromReserves, java.util.Map.of(), java.util.OptionalLong.of(coin));
    }

    /** Whether this MIR is a cross-pot transfer (else a reward-account distribution). */
    public boolean isCrossPot() {
      return crossPotCoin.isPresent();
    }
  }

  /**
   * One change to the credentialed-DRep → delegator set, in certificate wire order. {@code drep}
   * null on {@link DRepDelegatorChange.Move} means the stake credential left every credentialed
   * DRep (always-abstain or always-no-confidence).
   *
   * <p>{@link RegisterDRep} edits no set. It is in this list because a bootstrap-phase vote
   * delegation joins the set of a DRep only when that DRep is registered at the delegation's place
   * in the certificate list ({@code Conway/Rules/Deleg.hs:366-368}, {@code Map.adjust} on {@code
   * vsDReps}), and a registration starts with {@code drepDelegs = mempty} ({@code
   * Conway/Rules/GovCert.hs:229}): {@code [vote_deleg S D, reg_drep D]} leaves D's set empty,
   * {@code [reg_drep D, vote_deleg S D]} puts S in it.
   */
  public sealed interface DRepDelegatorChange {
    record Move(Credential staker, Credential drep) implements DRepDelegatorChange {}

    record DropDRep(Credential drep) implements DRepDelegatorChange {}

    record DropStake(Credential staker) implements DRepDelegatorChange {}

    /** {@code reg_drep_cert} (16): from here on {@code drep} is registered, with an empty set. */
    record RegisterDRep(Credential drep) implements DRepDelegatorChange {}
  }

  /**
   * The stake/pool-relevant certificate content of one transaction body, in certificate order: the
   * pool delegations it casts, the stake credentials it registers/deregisters, the pool
   * registrations/retirements it performs, and the <b>explicit registration deposit</b> each
   * Conway-style reg cert paid.
   *
   * <p>{@code registrationDeposits} maps a registered credential to the {@code coin} its
   * registration certificate carried — Conway's {@code reg_cert} (7), {@code stake_reg_deleg_cert}
   * (11), {@code vote_reg_deleg_cert} (12) and {@code stake_vote_reg_deleg_cert} (13) all carry an
   * explicit deposit. The deprecated {@code stake_registration} (0) carries none and is omitted
   * from the map (the fold then falls back to the {@code keyDeposit} pparam in force at
   * registration). The N2C {@code GetStakeDelegDeposits} (22) reply serves the
   * <em>actually-paid</em> deposit per credential, which can differ from the current {@code
   * keyDeposit} after a governance change — so this is the byte-exact source rather than the live
   * pparam.
   */
  public record TxStakeCerts(
      List<PoolDelegation> poolDelegations,
      List<Credential> stakeRegistrations,
      List<Credential> stakeDeregistrations,
      List<PoolRegistration> poolRegistrations,
      List<PoolRetirement> poolRetirements,
      java.util.Map<Credential, Long> registrationDeposits,
      List<MirMove> mirMoves,
      List<StakeCert> ordered,
      // L-REFUND-DREPSEED: the DRep registrations (16) and deregistrations (17), in wire order.
      // Kept out of `ordered` and of isEmpty(): they bind no stake, pool or pot — they touch only
      // the recorded-DRep-deposit map, which no stake certificate touches, so folding them after
      // `ordered` is order-equivalent to upstream's single in-order CERTS fold.
      List<StakeCert> drepCerts,
      // WS11: vote-deleg / unreg_drep / stake-dereg events that edit drepDelegs, in wire order, and
      // the reg_drep events that decide whether a bootstrap-phase vote-deleg joins a set (N4).
      List<DRepDelegatorChange> delegatorChanges) {

    /**
     * {@code ordered}, {@code drepCerts} and {@code delegatorChanges} are normalised to immutable
     * copies (never {@code null}); the type-bucketed lists keep their existing (uncopied)
     * semantics.
     */
    public TxStakeCerts {
      ordered = ordered == null ? List.of() : List.copyOf(ordered);
      drepCerts = drepCerts == null ? List.of() : List.copyOf(drepCerts);
      delegatorChanges = delegatorChanges == null ? List.of() : List.copyOf(delegatorChanges);
    }

    /** Without DRep certificates — the pre-L-REFUND-DREPSEED shape. */
    public TxStakeCerts(
        List<PoolDelegation> poolDelegations,
        List<Credential> stakeRegistrations,
        List<Credential> stakeDeregistrations,
        List<PoolRegistration> poolRegistrations,
        List<PoolRetirement> poolRetirements,
        java.util.Map<Credential, Long> registrationDeposits,
        List<MirMove> mirMoves,
        List<StakeCert> ordered) {
      this(
          poolDelegations,
          stakeRegistrations,
          stakeDeregistrations,
          poolRegistrations,
          poolRetirements,
          registrationDeposits,
          mirMoves,
          ordered,
          List.of(),
          List.of());
    }

    /**
     * Whether folding this transaction changes {@link LedgerState} at all: a stake/pool/pot effect
     * ({@code !isEmpty()}), a DRep deposit record, or a {@code drepDelegs} edit. The gate every
     * fold site must use — {@link #isEmpty()} alone would skip a vote-only or DRep-only
     * certificate.
     */
    public boolean hasLedgerEffect() {
      return !isEmpty() || !drepCerts.isEmpty() || !delegatorChanges.isEmpty();
    }

    public static final TxStakeCerts EMPTY =
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(), java.util.Map.of(), List.of());

    /**
     * Without an explicit ordered list (back-compat for callers that construct from the
     * type-bucketed lists — e.g. synthetic tests): the ordered list is <b>derived</b> from the
     * buckets in the historical grouped order (registrations, delegations, pool registrations, pool
     * retirements, de-registrations, MIR) so those callers keep their exact previous fold
     * behaviour. The wire decoder ({@link #decodeCertificates}) instead supplies the true
     * transaction order.
     */
    public TxStakeCerts(
        List<PoolDelegation> poolDelegations,
        List<Credential> stakeRegistrations,
        List<Credential> stakeDeregistrations,
        List<PoolRegistration> poolRegistrations,
        List<PoolRetirement> poolRetirements,
        java.util.Map<Credential, Long> registrationDeposits,
        List<MirMove> mirMoves) {
      this(
          poolDelegations,
          stakeRegistrations,
          stakeDeregistrations,
          poolRegistrations,
          poolRetirements,
          registrationDeposits,
          mirMoves,
          deriveOrdered(
              poolDelegations,
              stakeRegistrations,
              stakeDeregistrations,
              poolRegistrations,
              poolRetirements,
              registrationDeposits,
              mirMoves));
    }

    /** Without MIR moves (back-compat for callers that do not track pre-Conway MIR). */
    public TxStakeCerts(
        List<PoolDelegation> poolDelegations,
        List<Credential> stakeRegistrations,
        List<Credential> stakeDeregistrations,
        List<PoolRegistration> poolRegistrations,
        List<PoolRetirement> poolRetirements,
        java.util.Map<Credential, Long> registrationDeposits) {
      this(
          poolDelegations,
          stakeRegistrations,
          stakeDeregistrations,
          poolRegistrations,
          poolRetirements,
          registrationDeposits,
          List.of());
    }

    /**
     * Rebuild the ordered stake-cert list from the type buckets in the <b>historical grouped
     * order</b>. This preserves the exact pre-LED-2 fold for callers that build a {@link
     * TxStakeCerts} directly from buckets (which never carried a wire order to begin with).
     */
    private static List<StakeCert> deriveOrdered(
        List<PoolDelegation> poolDelegations,
        List<Credential> stakeRegistrations,
        List<Credential> stakeDeregistrations,
        List<PoolRegistration> poolRegistrations,
        List<PoolRetirement> poolRetirements,
        java.util.Map<Credential, Long> registrationDeposits,
        List<MirMove> mirMoves) {
      List<StakeCert> out = new ArrayList<>();
      for (Credential c : stakeRegistrations) {
        Long d = registrationDeposits.get(c);
        out.add(
            new StakeRegistration(
                c, d == null ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(d)));
      }
      out.addAll(poolDelegations);
      out.addAll(poolRegistrations);
      out.addAll(poolRetirements);
      for (Credential c : stakeDeregistrations) {
        out.add(new StakeDeregistration(c));
      }
      out.addAll(mirMoves);
      return out;
    }

    /** Without explicit deposits or MIR (back-compat for callers that track neither). */
    public TxStakeCerts(
        List<PoolDelegation> poolDelegations,
        List<Credential> stakeRegistrations,
        List<Credential> stakeDeregistrations,
        List<PoolRegistration> poolRegistrations,
        List<PoolRetirement> poolRetirements) {
      this(
          poolDelegations,
          stakeRegistrations,
          stakeDeregistrations,
          poolRegistrations,
          poolRetirements,
          java.util.Map.of(),
          List.of());
    }

    public boolean isEmpty() {
      // `ordered` is the authority: every bucket contributes to it, and a certificate that has no
      // bucket at all — the Dijkstra Leios key registration (tag 19) — appears ONLY there. Without
      // this term a transaction carrying nothing but a key registration looked empty, the fold was
      // skipped, and the key never reached ledger state.
      return ordered.isEmpty()
          && poolDelegations.isEmpty()
          && stakeRegistrations.isEmpty()
          && stakeDeregistrations.isEmpty()
          && poolRegistrations.isEmpty()
          && poolRetirements.isEmpty()
          && mirMoves.isEmpty();
    }
  }

  // ---- decoders ------------------------------------------------------------------------------

  /**
   * Extract the stake/pool certificates (tx body key 4) from a raw Conway {@code transaction_body},
   * ignoring all other keys. The wire is preserved for hashing elsewhere; this only reads key 4.
   */
  public static TxStakeCerts fromTxBody(byte[] rawTxBody) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(rawTxBody, TxPartGrammar.Part.BODY)));
    TxStakeCerts[] out = {TxStakeCerts.EMPTY};
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          long key = r.readUInt();
          if (key == 4) {
            out[0] = decodeCertificates(r);
          } else {
            r.skipValue();
          }
        });
    // A reader that stops early loses certificates silently (an indefinite record whose break was
    // never consumed ends the map one level too soon). The body is one item; anything left over is
    // a malformed body, as ConwayTx.decodeBody refuses it.
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after transaction_body");
    }
    return out[0];
  }

  /**
   * Decode the {@code certificates} array (tolerating the optional set tag 258), extracting the
   * stake/pool certificates and consuming the rest. Each certificate is a {@code [tag, ...fields]}
   * array; after reading the fields we care about we skip any trailing fields to stay aligned.
   */
  public static TxStakeCerts decodeCertificates(CborReader r) {
    List<PoolDelegation> poolDelegations = new ArrayList<>();
    List<Credential> registrations = new ArrayList<>();
    List<Credential> deregistrations = new ArrayList<>();
    List<PoolRegistration> poolRegistrations = new ArrayList<>();
    List<PoolRetirement> poolRetirements = new ArrayList<>();
    List<MirMove> mirMoves = new ArrayList<>();
    // Explicit per-credential registration deposits (Conway reg_cert/reg_deleg_cert coin).
    // Pre-Conway
    // tag-0 registrations carry none and are absent — the fold falls back to
    // keyDeposit-at-the-time.
    java.util.Map<Credential, Long> registrationDeposits = new java.util.LinkedHashMap<>();
    // The certificates in transaction (wire) order — the list LedgerState#applyStakeCerts folds, so
    // valid intra-tx orderings (e.g. [dereg C, reg C]) match cardano-ledger's strict in-order CERTS
    // fold and never under-count σ (deep review LED-2). The type-bucketed lists above are populated
    // in lock-step for callers that only need presence. A combined register+delegate cert (11/13)
    // appends a StakeRegistration then a PoolDelegation, mirroring registerStakeKey >> delegate.
    List<StakeCert> ordered = new ArrayList<>();
    List<StakeCert> drepCerts = new ArrayList<>();
    List<DRepDelegatorChange> delegatorChanges = new ArrayList<>();
    // LED13-2: the 0-based wire position of each certificate — a registration's certificate
    // pointer (slot, txIx, certIx) is resolved from it.
    int[] certIdx = {0};
    forEachItem(
        r,
        () -> {
          long n = r.readArrayHeader(); // [tag, ...fields]
          int tag = new StrictCborReader(r).readWord32();
          int read = 1; // the discriminant
          int idx = certIdx[0]++;
          switch (tag) {
            case 0 -> { // (0, stake_credential) — deprecated register, no deposit field
              Credential c = readCredential(r);
              registrations.add(c);
              ordered.add(new StakeRegistration(c, java.util.OptionalLong.empty(), idx));
              read += 1;
            }
            case 7 -> { // (7, stake_credential, coin) — register with explicit deposit
              Credential c = readCredential(r);
              long deposit = r.readUInt(); // coin = the paid deposit
              registrations.add(c);
              registrationDeposits.put(c, deposit);
              ordered.add(new StakeRegistration(c, java.util.OptionalLong.of(deposit), idx));
              read += 2;
            }
            case 1, 8 -> { // (1|8, stake_credential[, coin]) — deregister
              Credential c = readCredential(r);
              deregistrations.add(c);
              ordered.add(new StakeDeregistration(c));
              delegatorChanges.add(new DRepDelegatorChange.DropStake(c));
              read += 1;
            }
            case 2 -> { // (2, stake_credential, pool_keyhash) — delegate
              Credential staker = readCredential(r);
              byte[] pool = CborSegments.bytes(r.readByteString());
              PoolDelegation d = new PoolDelegation(staker, pool);
              poolDelegations.add(d);
              ordered.add(d);
              read += 2;
            }
            case 9 -> { // (9, stake_credential, drep) — vote delegation only
              Credential staker = readCredential(r);
              delegatorChanges.add(new DRepDelegatorChange.Move(staker, readCredentialedDRep(r)));
              read += 2;
            }
            case 10 -> { // (10, stake_credential, pool_keyhash, drep) — delegate (+vote)
              Credential staker = readCredential(r);
              byte[] pool = CborSegments.bytes(r.readByteString());
              PoolDelegation d = new PoolDelegation(staker, pool);
              poolDelegations.add(d);
              ordered.add(d);
              delegatorChanges.add(new DRepDelegatorChange.Move(staker, readCredentialedDRep(r)));
              read += 3;
            }
            case 11 -> { // (11, stake_credential, pool_keyhash, coin) — register + delegate
              Credential staker = readCredential(r);
              byte[] pool = CborSegments.bytes(r.readByteString());
              long deposit = r.readUInt(); // coin = field 3
              PoolDelegation d = new PoolDelegation(staker, pool);
              registrations.add(staker);
              poolDelegations.add(d);
              registrationDeposits.put(staker, deposit);
              ordered.add(new StakeRegistration(staker, java.util.OptionalLong.of(deposit), idx));
              ordered.add(d); // register THEN delegate, within the one cert
              read += 3;
            }
            case 13 -> { // (13, stake_credential, pool_keyhash, drep, coin) — register + delegate
              Credential staker = readCredential(r);
              byte[] pool = CborSegments.bytes(r.readByteString());
              PoolDelegation d = new PoolDelegation(staker, pool);
              registrations.add(staker);
              poolDelegations.add(d);
              delegatorChanges.add(new DRepDelegatorChange.Move(staker, readCredentialedDRep(r)));
              long deposit = r.readUInt(); // coin = field 4
              registrationDeposits.put(staker, deposit);
              ordered.add(new StakeRegistration(staker, java.util.OptionalLong.of(deposit), idx));
              ordered.add(d); // register THEN delegate, within the one cert
              read += 4;
            }
            case 12 -> { // (12, stake_credential, drep, coin) — register (no pool)
              Credential c = readCredential(r);
              registrations.add(c);
              delegatorChanges.add(new DRepDelegatorChange.Move(c, readCredentialedDRep(r)));
              long deposit = r.readUInt(); // coin = field 3
              registrationDeposits.put(c, deposit);
              ordered.add(new StakeRegistration(c, java.util.OptionalLong.of(deposit), idx));
              read += 3;
            }
            case 3 -> { // (3, operator, vrf, pledge, cost, margin, reward_account, owners, …)
              byte[] poolId = CborSegments.bytes(r.readByteString()); // operator (= pool id)
              byte[] vrf = CborSegments.bytes(r.readByteString()); // vrf_keyhash
              // OPTIONAL leios_key (Leios prototype-2026w30, protocol version ≥ 12 ⇒ Dijkstra).
              // Must be consumed BEFORE pledge or every later field shifts by one; reading pledge
              // positionally here is what wedged the live magic-164 producer for ~58h.
              PoolParameters.LeiosKeySlot leiosKey = PoolParameters.readOptionalLeiosKey(r);
              int leiosKeyFields = leiosKey.consumed();
              long pledge = r.readUInt();
              long cost = r.readUInt();
              Ratio margin = readUnitInterval(r); // tag 30 [num, den]
              Credential rewardAccount = readRewardAccount(r); // 29-byte stake address
              List<Credential> owners = readOwners(r); // set<addr_keyhash>
              // Capture the relays array's verbatim CBOR for byte-exact N2C re-emission (the
              // GetStakePoolParams/GetPoolState relays field must be byte-identical to what the
              // pool
              // registered with — bean's normalised Relay model is lossy), then decode the captured
              // bytes into the model used for P2P ledger-peer discovery.
              byte[] rawRelays = CborSegments.bytes(r.readRawItem()); // [* relay] (verbatim)
              List<Relay> relays =
                  Relay.decodeList(new CborReader(MemorySegment.ofArray(rawRelays)));
              // pool_metadata = [url, hash] / null — captured verbatim too (the StakePoolParams
              // wire
              // form is encodeNullStrictMaybe, byte-identical to the cert's metadata field). It is
              // field index 9 (after the discriminant + 7 params + relays = 9 items consumed), so
              // it
              // is present iff the cert array has more than 9 elements.
              byte[] rawMetadata =
                  (n < 0 ? !r.atBreak() : (read + 8 + leiosKeyFields) < n)
                      ? CborSegments.bytes(r.readRawItem())
                      : null;
              PoolRegistration p =
                  new PoolRegistration(
                      poolId,
                      vrf,
                      new PoolParameters(pledge, cost, margin, rewardAccount, owners, relays)
                          .withRawWire(Optional.of(rawRelays), Optional.ofNullable(rawMetadata))
                          .withLeiosKey(leiosKey.rawKey()));
              poolRegistrations.add(p);
              ordered.add(p);
              // 7 params + relays (+ metadata) (+ the optional leios_key slot) read here
              read += (rawMetadata != null ? 9 : 8) + leiosKeyFields;
            }
            case 4 -> { // (4, pool_keyhash, epoch_no) — pool retirement
              byte[] poolId = CborSegments.bytes(r.readByteString());
              long epoch = r.readUInt();
              PoolRetirement p = new PoolRetirement(poolId, epoch);
              poolRetirements.add(p);
              ordered.add(p);
              read += 2;
            }
            case 19 -> {
              // (19, pool_keyhash, bls_pubkey, bls_possession_proof) — the Dijkstra Leios
              // voting-key registration (cardano-ledger#6048). Read defensively, for the same
              // reason ConwayTx#decodeLeiosKeyRegistration does: #6048 is still open, and a fold
              // that threw on an unexpected layout would wedge the follow that decode exists to
              // keep alive. Every field is consumed as a RAW ITEM, so the reader stays aligned
              // whatever the layout turns out to be, and the key only reaches ledger state when
              // all three fields match the surveyed shape.
              List<byte[]> raw = new ArrayList<>();
              if (n < 0) { // indefinite-length certificate array — read to its break
                while (!r.tryReadBreak()) {
                  raw.add(CborSegments.bytes(r.readRawItem()));
                }
              } else {
                for (long f = read; f < n; f++) {
                  raw.add(CborSegments.bytes(r.readRawItem()));
                }
                read = (int) n;
              }
              if (n < 0) {
                n = 0; // the break is consumed above: nothing is left to skip
                read = 0;
              }
              byte[] poolId = byteStringOfSize(raw, 0, 28);
              byte[] blsPubKey = byteStringOfSize(raw, 1, PoolParameters.LEIOS_PUBKEY_SIZE);
              byte[] blsPop = byteStringOfSize(raw, 2, PoolParameters.LEIOS_POSSESSION_PROOF_SIZE);
              if (raw.size() == 3 && poolId != null && blsPubKey != null && blsPop != null) {
                ordered.add(new LeiosKeyRegistration(poolId, blsPubKey, blsPop));
              }
            }
            case 6 -> { // (6, move_instantaneous_reward) — pre-Conway MIR (removed in Conway)
              MirMove mir = decodeMir(r);
              mirMoves.add(mir);
              ordered.add(mir);
              read += 1; // the nested move_instantaneous_reward array (cert element index 1)
            }
            case 16 -> { // (16, drep_credential, coin, anchor / null) — reg_drep_cert
              Credential drep = readCredential(r);
              drepCerts.add(new DRepRegistration(drep, r.readUInt()));
              delegatorChanges.add(new DRepDelegatorChange.RegisterDRep(drep));
              // DEBUG-EPOCHSTATE gate 1: retain the anchor canonically (was: trailing
              // skip); classifyAnchor re-encodes to the 82 form (see its doc).
              drepCerts.add(new DRepAnchorUpdate(drep, classifyAnchor(r.readRawItem())));
              read += 3;
            }
            case 17 -> { // (17, drep_credential, coin) — unreg_drep_cert
              Credential drep = readCredential(r);
              drepCerts.add(new DRepDeregistration(drep));
              delegatorChanges.add(new DRepDelegatorChange.DropDRep(drep));
              read += 1; // the refund is consumed by the trailing skip
            }
            case 18 -> { // (18, drep_credential, anchor / null) — update_drep
              // No deposit and no delegation change (expiry moves in DRepActivity's own path);
              // only the anchor is retained (DEBUG-EPOCHSTATE gate 1).
              Credential drep = readCredential(r);
              drepCerts.add(new DRepAnchorUpdate(drep, classifyAnchor(r.readRawItem())));
              read += 2;
            }
            // tag 5 (genesis_key_delegation) and 14/15 (committee) carry no
            // stake/pool/pot/deposit binding: skip whole.
            default -> {}
          }
          // Consume any fields of this certificate we did not read (to the break, for an indefinite
          // one), to leave the reader aligned.
          RecordFraming.skipRest(r, n, read);
        });
    return new TxStakeCerts(
        poolDelegations,
        registrations,
        deregistrations,
        poolRegistrations,
        poolRetirements,
        registrationDeposits,
        mirMoves,
        ordered,
        drepCerts,
        delegatorChanges);
  }

  /**
   * A credentialed DRep ({@code [0, keyhash]} / {@code [1, scripthash]}), or null for
   * always-abstain ({@code [2]}), always-no-confidence ({@code [3]}), or an unknown tag. Unknown
   * tags are consumed, not thrown: a throw here would wedge the follow.
   */
  private static Credential readCredentialedDRep(CborReader r) {
    long n = r.readArrayHeader();
    int tag = new StrictCborReader(r).readWord32();
    int read = 1;
    Credential cred = null;
    if (tag == 0 || tag == 1) {
      byte[] hash = CborSegments.bytes(r.readByteString());
      cred = tag == 0 ? Credential.keyHash(hash) : Credential.scriptHash(hash);
      read = 2;
    }
    RecordFraming.skipRest(r, n, read);
    return cred;
  }

  /**
   * The canonical anchor of a tag-16/18 DRep certificate, already consumed as a raw item:
   * the canonical {@code [url, hash]} bytes, or empty for CBOR {@code null} ({@code
   * SNothing}).
   *
   * <p>The item is re-encoded canonically ({@code 82 url hash}, exactly what cardano-ledger's
   * {@code Rec}-based {@code EncCBOR Anchor} emits) rather than retained verbatim, because {@link
   * #fromTxBody} decodes the {@link TxPartGrammar}-normalised body: a header-first anchor ({@code
   * 9fff url hash} on the wire) reaches this site already normalised to the definite {@code 9802}
   * form, while its definite twin stays {@code 82} — verbatim retention would make the two framings
   * compare (and re-emit) differently. Anything that does not parse as {@code [text, bytes]}
   * passes through verbatim — the DebugEpochState encoder re-emits these bytes, so the fold never
   * wedges on an unexpected shape.
   */
  private static Optional<byte[]> classifyAnchor(MemorySegment rawItem) {
    return ConwayCbor.canonicalAnchorItem(CborSegments.bytes(rawItem));
  }

  /**
   * The payload of already-consumed raw CBOR item {@code index}, when it is a definite-length byte
   * string of exactly {@code size} bytes; {@code null} for anything else (absent, wrong major type,
   * wrong length, malformed). Never throws — the tolerant tag-19 fold treats every {@code null} as
   * "not the surveyed shape" and simply does not record the key.
   */
  private static byte[] byteStringOfSize(List<byte[]> rawItems, int index, int size) {
    if (index >= rawItems.size()) {
      return null;
    }
    try {
      CborReader item = new CborReader(MemorySegment.ofArray(rawItems.get(index)));
      if (item.peekMajorType() != 2) {
        return null;
      }
      byte[] value = CborSegments.bytes(item.readByteString());
      return value.length == size ? value : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * The source pot of a MIR (Q17): {@code 0} the reserves or {@code 1} the treasury. {@code MIRPot}
   * is {@code decodeWord >>= \case 0 -> ReservesMIR; 1 -> TreasuryMIR; k -> invalidKey k}
   * (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:325-330}; {@code
   * cardano-ledger-conway-1.22.1.0} {@code :324-329}), so any other word fails the decode of the
   * transaction. It used to be taken for the treasury, and the move applied. {@link ConwayTx}'s
   * certificate decoder refuses the same words.
   */
  static long readMirPot(CborReader r) {
    long pot = r.readUInt();
    if (pot != 0 && pot != 1) {
      throw new IllegalStateException(
          "MIR source pot must be 0 (reserves) or 1 (treasury), was " + Long.toUnsignedString(pot));
    }
    return pot;
  }

  /**
   * Decode a {@code move_instantaneous_reward = [ 0/1, {* stake_credential => delta_coin} / coin ]}
   * (the payload of a tag-6 MIR certificate). The first element is the source pot (0 reserves / 1
   * treasury); the second is either a map (credit reward accounts, signed {@code delta_coin} via
   * {@link CborReader#readInt}) or a bare {@code coin} (a cross-pot transfer). The reader is left
   * aligned past the whole 2-element array.
   */
  private static MirMove decodeMir(CborReader r) {
    StrictCborReader sr = new StrictCborReader(r);
    // decodeRecordNamed "MIRCert" (const 2) (Shelley/TxCert.hs:376-378, a8202cd7f3): a definite
    // header must declare 2 elements, an indefinite one must break right after them.
    boolean indef = sr.readRecordHeader(2); // [pot, distribution / coin]
    boolean fromReserves = readMirPot(r) == 0; // 0 = reserves, 1 = treasury
    if (r.peekMajorType() == 5) { // major 5 = map ⇒ per-credential distribution
      java.util.Map<Credential, Long> deltas = new java.util.LinkedHashMap<>();
      long m = r.readMapHeader();
      if (m < 0) {
        while (!r.tryReadBreak()) {
          Credential c = readCredential(r);
          deltas.put(c, r.readInt()); // delta_coin is signed (int)
        }
      } else {
        for (long i = 0; i < m; i++) {
          Credential c = readCredential(r);
          deltas.put(c, r.readInt());
        }
      }
      sr.readRecordEnd(indef);
      return MirMove.toRewards(fromReserves, deltas);
    }
    MirMove crossPot = MirMove.crossPot(fromReserves, r.readUInt()); // coin ⇒ other pot
    sr.readRecordEnd(indef);
    return crossPot;
  }

  /**
   * {@code unit_interval = #6.30([uint, uint])} (the pool margin) → an exact {@link Ratio}, through
   * the one reader of a transaction's {@code UnitInterval} ({@link #readUnitInterval(CborReader,
   * boolean)}: tag 30 required, arity exactly 2, no zero denominator, at most one). The fold has no
   * decoder version, so it takes the wider term domain of the versions below 12 and never drops a
   * margin a verdict reader accepted.
   */
  private static Ratio readUnitInterval(CborReader r) {
    return readUnitInterval(r, false);
  }

  /**
   * The pool margin as both of its readers take it, this fold and the verdict ({@code ConwayTx}):
   * {@link ConwayCbor#readUnitInterval}, then the upper bound of the type.
   *
   * <p>The margin is a {@code UnitInterval} ({@code sppMargin}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:459, :705} at cardano-ledger
   * {@code a8202cd7f3}), whose upper bound is one ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:559-561}). Its decoder fails where
   * {@code boundRational} is {@code Nothing} ({@code BaseTypes.hs:396-403}, {@code :419-428}), and
   * that is the case for a value above the bound ({@code fromRatioBoundedRatio}, {@code
   * BaseTypes.hs:366-378}), at every decoder version and in every era. {@code
   * cardano-ledger-conway-1.22.1.0} has the same rule ({@code StakePool.hs:426, :558}, {@code
   * BaseTypes.hs:524-526, :380-387, :350-362}). The value is compared, so {@code 2/2} is one.
   *
   * <p>A margin above one that reached the pool parameters paid the operator more than the pool's
   * reward pot (C4). Below decoder version 12 ({@code !word64Terms}), signed terms whose reduced
   * ratio lies in {@code [0, 1]} with {@code Word64} reduced numerator and denominator (e.g. {@code
   * 30([-1, -2])} -> {@code 1/2}) are accepted via {@link ConwayCbor#readUnitInterval(CborReader,
   * boolean)} (X68-SIB).
   */
  static Ratio readUnitInterval(CborReader r, boolean word64Terms) {
    Ratio margin = ConwayCbor.readUnitInterval(r, word64Terms);
    if (margin.compareTo(Ratio.ONE) > 0) {
      throw new IllegalStateException(
          "unit interval is above one: " + margin.numerator() + "/" + margin.denominator());
    }
    return margin;
  }

  /**
   * {@code reward_account} — a 29-byte stake address ({@code header ‖ 28-byte hash}); the
   * operator's leader reward is paid here. The header's bit 4 marks a script credential (stake
   * header {@code 0xF…}), else a key credential ({@code 0xE…}).
   *
   * <p>Exactly 29 bytes (N8). The field is an {@code AccountAddress} ({@code sppAccountAddress},
   * {@code libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:460, :706} at
   * cardano-ledger {@code a8202cd7f3}), and its decoder reads the header and the 28-byte hash and
   * then fails on any byte left over ({@code decodeAccountAddressT}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:938-955}, {@code ensureBufIsConsumed} at
   * {@code :953}), at every decoder version; {@code cardano-ledger-conway-1.22.1.0} has the same
   * decoder ({@code Address.hs:931-948}). Copying bytes 1 to 28 of a longer string stored a
   * credential the certificate does not name.
   *
   * <p>The header is an account address's (Q16): {@code decodeAccountAddressT} fails unless {@code
   * headerIsAccountAddress}, {@code header .&. 0b11101110 == 0b11100000}, so {@code e0}, {@code
   * e1}, {@code f0} or {@code f1} ({@code Address.hs:930-932, :944-947} at {@code a8202cd7f3};
   * {@code :923-925, :937-940} at {@code cardano-ledger-conway-1.22.1.0}; {@link
   * Addresses#isAccountAddress}). Bit 4 of any other header was read as the kind of credential, so
   * the payment key of an enterprise address became the pool's reward credential.
   */
  private static Credential readRewardAccount(CborReader r) {
    byte[] addr = CborSegments.bytes(r.readByteString());
    if (addr.length != 29) {
      throw new IllegalStateException(
          "pool reward_account must be 29 bytes (header + hash28), got " + addr.length);
    }
    if (!Addresses.isAccountAddress(addr)) {
      throw new IllegalStateException(
          "pool reward_account is not an account address (header e0, e1, f0 or f1): header "
              + String.format("%02x", addr[0] & 0xff));
    }
    boolean isScript = (addr[0] & 0x10) != 0;
    byte[] hash = new byte[28];
    System.arraycopy(addr, 1, hash, 0, 28);
    return new Credential(isScript, hash);
  }

  /** {@code pool_owners = set<addr_keyhash>} (optional set tag 258) → key credentials. */
  private static List<Credential> readOwners(CborReader r) {
    if (r.peekMajorType() == 6) {
      ConwayCbor.requireSetTag258(r); // a present set tag must be 258 (T107)
    }
    List<Credential> owners = new ArrayList<>();
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        owners.add(Credential.keyHash(CborSegments.bytes(r.readByteString())));
      }
    } else {
      for (long i = 0; i < n; i++) {
        owners.add(Credential.keyHash(CborSegments.bytes(r.readByteString())));
      }
    }
    return owners;
  }

  // ---- small CBOR helpers (mirroring DelegationCerts' private conventions) ---------------------

  /** Iterate a CBOR array (definite or indefinite), tolerating an optional set tag (258). */
  private static void forEachItem(CborReader r, Runnable item) {
    if (r.peekMajorType() == 6) {
      ConwayCbor.requireSetTag258(r); // a present set tag must be 258 (T107)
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
}
