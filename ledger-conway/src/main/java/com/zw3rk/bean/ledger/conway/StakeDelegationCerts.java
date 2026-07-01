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

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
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

  /** A {@code stake_credential → pool_keyhash} delegation cast by a certificate. */
  public record PoolDelegation(Credential staker, byte[] poolId) {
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
  public record PoolRegistration(byte[] poolId, byte[] vrfKeyHash, PoolParameters params) {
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
  public record PoolRetirement(byte[] poolId, long epoch) {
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
      java.util.OptionalLong crossPotCoin) {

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
      List<MirMove> mirMoves) {

    public static final TxStakeCerts EMPTY =
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(), java.util.Map.of(), List.of());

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
      return poolDelegations.isEmpty()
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
    CborReader r = new CborReader(MemorySegment.ofArray(rawTxBody));
    TxStakeCerts[] out = {TxStakeCerts.EMPTY};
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
    forEachItem(
        r,
        () -> {
          long n = r.readArrayHeader(); // [tag, ...fields]
          int tag = (int) r.readUInt();
          int read = 1; // the discriminant
          switch (tag) {
            case 0 -> { // (0, stake_credential) — deprecated register, no deposit field
              registrations.add(decodeCredential(r));
              read += 1;
            }
            case 7 -> { // (7, stake_credential, coin) — register with explicit deposit
              Credential c = decodeCredential(r);
              registrations.add(c);
              registrationDeposits.put(c, r.readUInt()); // coin = the paid deposit
              read += 2;
            }
            case 1, 8 -> { // (1|8, stake_credential[, coin]) — deregister
              deregistrations.add(decodeCredential(r));
              read += 1;
            }
            case 2 -> { // (2, stake_credential, pool_keyhash) — delegate
              Credential staker = decodeCredential(r);
              byte[] pool = bytes(r.readByteString());
              poolDelegations.add(new PoolDelegation(staker, pool));
              read += 2;
            }
            case 10 -> { // (10, stake_credential, pool_keyhash, drep) — delegate (+vote)
              Credential staker = decodeCredential(r);
              byte[] pool = bytes(r.readByteString());
              poolDelegations.add(new PoolDelegation(staker, pool));
              read += 2; // drep consumed by the trailing skip
            }
            case 11 -> { // (11, stake_credential, pool_keyhash, coin) — register + delegate
              Credential staker = decodeCredential(r);
              byte[] pool = bytes(r.readByteString());
              registrations.add(staker);
              poolDelegations.add(new PoolDelegation(staker, pool));
              registrationDeposits.put(staker, r.readUInt()); // coin = field 3
              read += 3;
            }
            case 13 -> { // (13, stake_credential, pool_keyhash, drep, coin) — register + delegate
              Credential staker = decodeCredential(r);
              byte[] pool = bytes(r.readByteString());
              registrations.add(staker);
              poolDelegations.add(new PoolDelegation(staker, pool));
              r.skipValue(); // drep (field 3)
              registrationDeposits.put(staker, r.readUInt()); // coin = field 4
              read += 4;
            }
            case 12 -> { // (12, stake_credential, drep, coin) — register (no pool)
              Credential c = decodeCredential(r);
              registrations.add(c);
              r.skipValue(); // drep (field 2)
              registrationDeposits.put(c, r.readUInt()); // coin = field 3
              read += 3;
            }
            case 3 -> { // (3, operator, vrf, pledge, cost, margin, reward_account, owners, …)
              byte[] poolId = bytes(r.readByteString()); // operator (= pool id)
              byte[] vrf = bytes(r.readByteString()); // vrf_keyhash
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
              byte[] rawRelays = bytes(r.readRawItem()); // [* relay] (verbatim)
              List<Relay> relays =
                  Relay.decodeList(new CborReader(MemorySegment.ofArray(rawRelays)));
              // pool_metadata = [url, hash] / null — captured verbatim too (the StakePoolParams
              // wire
              // form is encodeNullStrictMaybe, byte-identical to the cert's metadata field). It is
              // field index 9 (after the discriminant + 7 params + relays = 9 items consumed), so
              // it
              // is present iff the cert array has more than 9 elements.
              byte[] rawMetadata = (read + 8) < n ? bytes(r.readRawItem()) : null;
              poolRegistrations.add(
                  new PoolRegistration(
                      poolId,
                      vrf,
                      new PoolParameters(pledge, cost, margin, rewardAccount, owners, relays)
                          .withRawWire(Optional.of(rawRelays), Optional.ofNullable(rawMetadata))));
              read += rawMetadata != null ? 9 : 8; // 7 params + relays (+ metadata) read here
            }
            case 4 -> { // (4, pool_keyhash, epoch_no) — pool retirement
              byte[] poolId = bytes(r.readByteString());
              long epoch = r.readUInt();
              poolRetirements.add(new PoolRetirement(poolId, epoch));
              read += 2;
            }
            case 6 -> { // (6, move_instantaneous_reward) — pre-Conway MIR (removed in Conway)
              mirMoves.add(decodeMir(r));
              read += 1; // the nested move_instantaneous_reward array (cert element index 1)
            }
            // tag 5 (genesis_key_delegation), 9 (vote-only), 14–18 (committee/DRep) carry no
            // stake/pool/pot binding: skip whole.
            default -> {}
          }
          // Consume any fields of this certificate we did not read, to leave the reader aligned.
          for (long i = read; i < n; i++) {
            r.skipValue();
          }
        });
    return new TxStakeCerts(
        poolDelegations,
        registrations,
        deregistrations,
        poolRegistrations,
        poolRetirements,
        registrationDeposits,
        mirMoves);
  }

  /**
   * Decode a {@code move_instantaneous_reward = [ 0/1, {* stake_credential => delta_coin} / coin ]}
   * (the payload of a tag-6 MIR certificate). The first element is the source pot (0 reserves / 1
   * treasury); the second is either a map (credit reward accounts, signed {@code delta_coin} via
   * {@link CborReader#readInt}) or a bare {@code coin} (a cross-pot transfer). The reader is left
   * aligned past the whole 2-element array.
   */
  private static MirMove decodeMir(CborReader r) {
    r.readArrayHeader(); // [pot, distribution / coin] — a 2-element array
    boolean fromReserves = r.readUInt() == 0; // 0 = reserves, 1 = treasury
    if (r.peekMajorType() == 5) { // major 5 = map ⇒ per-credential distribution
      java.util.Map<Credential, Long> deltas = new java.util.LinkedHashMap<>();
      long m = r.readMapHeader();
      if (m < 0) {
        while (!r.tryReadBreak()) {
          Credential c = decodeCredential(r);
          deltas.put(c, r.readInt()); // delta_coin is signed (int)
        }
      } else {
        for (long i = 0; i < m; i++) {
          Credential c = decodeCredential(r);
          deltas.put(c, r.readInt());
        }
      }
      return MirMove.toRewards(fromReserves, deltas);
    }
    return MirMove.crossPot(fromReserves, r.readUInt()); // coin ⇒ move to the other pot
  }

  /** {@code credential = [0, addr_keyhash // 1, script_hash]} (0 = key, 1 = script). */
  private static Credential decodeCredential(CborReader r) {
    r.readArrayHeader(); // [type, hash]
    long type = r.readUInt();
    byte[] hash = bytes(r.readByteString());
    return new Credential(type == 1, hash);
  }

  /** {@code unit_interval = #6.30([uint, uint])} (the pool margin) → an exact {@link Ratio}. */
  private static Ratio readUnitInterval(CborReader r) {
    if (r.peekMajorType() == 6) {
      r.readTag(); // 30 (rational)
    }
    r.readArrayHeader(); // [numerator, denominator]
    long numerator = r.readUInt();
    long denominator = r.readUInt();
    return Ratio.of(numerator, denominator);
  }

  /**
   * {@code reward_account} — a 29-byte stake address ({@code header ‖ 28-byte hash}); the
   * operator's leader reward is paid here. The header's bit 4 marks a script credential (stake
   * header {@code 0xF…}), else a key credential ({@code 0xE…}).
   */
  private static Credential readRewardAccount(CborReader r) {
    byte[] addr = bytes(r.readByteString());
    boolean isScript = (addr[0] & 0x10) != 0;
    byte[] hash = new byte[28];
    System.arraycopy(addr, 1, hash, 0, 28);
    return new Credential(isScript, hash);
  }

  /** {@code pool_owners = set<addr_keyhash>} (optional set tag 258) → key credentials. */
  private static List<Credential> readOwners(CborReader r) {
    if (r.peekMajorType() == 6) {
      r.readTag(); // 258 (set)
    }
    List<Credential> owners = new ArrayList<>();
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        owners.add(Credential.keyHash(bytes(r.readByteString())));
      }
    } else {
      for (long i = 0; i < n; i++) {
        owners.add(Credential.keyHash(bytes(r.readByteString())));
      }
    }
    return owners;
  }

  // ---- small CBOR helpers (mirroring DelegationCerts' private conventions) ---------------------

  /** Iterate a CBOR array (definite or indefinite), tolerating an optional set tag (258). */
  private static void forEachItem(CborReader r, Runnable item) {
    if (r.peekMajorType() == 6) {
      r.readTag(); // optional set tag (258)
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

  private static byte[] bytes(MemorySegment seg) {
    return seg.toArray(ValueLayout.JAVA_BYTE);
  }
}
