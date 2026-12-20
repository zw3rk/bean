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
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Deterministic CBOR (de)serialization of a {@link LedgerState.Snapshot} — the settled
 * ledger-accounting checkpoint (plan {@code from-genesis-accounting-and-checkpoint.md} §W2a). It
 * lets a persistent index backend restore the σ / rewards / pots / pool state at (near) the tip on
 * restart instead of re-folding it from genesis; the incremental UTxO stake is deliberately
 * <em>not</em> here (the index re-derives it from the persisted UTxO, §W2b).
 *
 * <p><b>Byte-exact contract.</b> Encoding is order-independent: every map is emitted with its keys
 * sorted (credentials by {@code (isScript, hash)}, pool ids by their hex string, gov-action ids by
 * {@code (txId, index)}), so the same logical state always produces the identical byte string
 * regardless of the live {@link HashMap} iteration order. {@code decode(encode(s))} restored and
 * re-encoded is byte-identical to the original encoding — the property {@link
 * LedgerState#snapshot()} / {@link LedgerState#restore} round-trips are verified against.
 *
 * <p><b>Completeness.</b> The payload captures every non-UTxO-derivable {@link
 * LedgerState.Snapshot} field, including the ones a v1 checkpoint silently omitted (a bug): the
 * per-credential {@code stakeDeposits}/{@code bootstrapStakeDeposits}, the current {@code
 * currentPoolParams}, the {@code poolDeposit} POOLREAP-refund amount, and the gov-action-deposit
 * return accumulator ({@code proposalDeposits} + {@code govActionLifetime}) — the last two feed σ /
 * pots / treasury at a later epoch boundary. Best-effort, non-reward-relevant {@code poolRelays} is
 * deliberately excluded (see {@link LedgerState.Snapshot}); the reward-relevant relays inside
 * {@code currentPoolParams} are captured.
 *
 * <p>Uses the in-repo {@code cbor} codec (the same {@code CborWriter}/{@code CborReader} the
 * index's own projection store uses). This is pure (de)serialization: it takes / returns the public
 * {@link LedgerState.Snapshot} value and never touches {@link LedgerState}'s internals.
 *
 * <p><b>Size.</b> The three frozen σ snapshots dominate — on mainnet the mark/set/go triple is
 * ~1.3M stake credentials ×3, so the raw CBOR is ≈400–500 MB (preview/preprod tens of MB). The
 * caller (W2c) is responsible for the atomic write + integrity check.
 */
public final class LedgerStateCheckpointCodec {

  /** File/blob magic — guards against decoding an unrelated CBOR blob as a checkpoint. */
  private static final String MAGIC = "bean-ledger-checkpoint";

  /**
   * Bump when the wire layout changes incompatibly; decode rejects any other version — except v2,
   * which v3 still reads (see below). v2 added the six previously-omitted payload fields
   * (stakeDeposits, bootstrapStakeDeposits, currentPoolParams, poolDeposit, govActionLifetime,
   * proposalDeposits) — a completeness fix. v3 (WP12) extends each stake snapshot with its frozen
   * pool set ({@code StakeSnapshot.poolVrfs} — cardano-ledger's {@code ssStakePoolsSnapShot}), the
   * set {@code nesPd}/the Leios committee filter by; a v2 checkpoint decodes with {@code null} pool
   * sets (legacy fallback to the live registration map) until the next self-frozen boundary. v4
   * carries each pool's optional {@code leios_key} (the Leios {@code prototype-2026w30} {@code
   * pool_params} field) so a restart does not downgrade a key-bearing pool's {@code
   * GetStakePoolParams} reply; the pool-parameters entry is self-describing (8 elements without the
   * key, 9 with), so a v2/v3 checkpoint decodes unchanged with no key. v5 appends the pools'
   * <b>Leios voting keys</b> — the Dijkstra tag-19 {@code bls_key_registration_cert} state
   * (cardano-ledger#6048): pool id hex → {@code [bls_pubkey, bls_possession_proof,
   * registeredEpoch]}. It is an eighteenth top-level field rather than more pool-parameter
   * elements, because #6048 moves the key OUT of {@code pool_params} and the registration epoch has
   * no home there. A v2/v3/v4 checkpoint (19 top-level elements) still decodes, with no keys — a
   * producer restart therefore does not need a wipe, it re-learns each key from the next
   * registration or rotation. A v5 checkpoint cannot be read by an older bean.
   *
   * <p>v6 appends the <b>pending treasury donation</b> — upstream's {@code
   * UTxOState.utxosDonation}, the {@code treasury_donation} (tx body key 22) accrued by valid
   * transactions since the last epoch boundary. A donation reaches the treasury at the BOUNDARY,
   * never at the transaction, so a checkpoint cut mid-epoch that omits the accumulator loses every
   * donation accrued so far in that epoch and the treasury comes up short by exactly that sum at
   * the next boundary. A v2–v5 checkpoint decodes with zero, which is precisely the pre-bump
   * behaviour, so no wipe is needed.
   *
   * <p>v7 (L-PPFREEZE) extends each stake snapshot a second time, with its own <b>frozen pool
   * parameters</b> ({@link StakeSnapshot#poolParams()} — cardano-ledger's {@code ssPoolParams}),
   * the parameters the reward calculation must pay the leader/member split from. The nested stake
   * snapshot goes from a 3- to a 4-element array and, like the pool-parameters entry since v4, is
   * self-describing in that count ({@link #readStakeSnapshot}); the TOP-LEVEL arity is unchanged,
   * so {@link #expectedArity} maps v6 and v7 to the same value. A v2–v6 checkpoint decodes with
   * {@code null} frozen parameters, which falls back to the live parameter map — precisely the
   * pre-bump behaviour — until the next self-frozen boundary replaces the snapshot, so a producer
   * restart onto an existing checkpoint needs no wipe. A v7 checkpoint cannot be read by an older
   * bean, which is what the bump is for: that reader would demand a 3-element snapshot and fail
   * loudly rather than misread one.
   *
   * <p>v8 (L-CKPT) carries the <b>frozen fee snapshot</b> ({@link LedgerState#rewardFeeSnapshot()}
   * — cardano-ledger's {@code ssFee}), the fee value the next reward update consumes. It differs
   * from the live fee pot by every fee accrued since the last boundary, so a mid-epoch checkpoint
   * that omits it resumes with a reward pot one epoch of fees too large. It rides inside the pots
   * entry, which grows from {@code [treasury, reserves, fees]} to {@code [treasury, reserves, fees,
   * feeSnapshot]} and, like the stake snapshot since v7, is self-describing in that count ({@link
   * #readOptionalPots}). The top-level arity is again unchanged. A v2–v7 checkpoint decodes with no
   * frozen value, and {@link LedgerState#restore} re-derives it from the live pot, which is exactly
   * the pre-bump behaviour, so a producer restart needs no wipe. A v8 checkpoint cannot be read by
   * an older bean: its version check refuses 8, and its pots reader demands 3 elements.
   *
   * <p>v8 (L-RWPP, same version) also carries the <b>staged reward-formula parameters</b> —
   * ρ/τ/a₀/nOpt a governance {@code ParameterChange} put in force from an epoch later than the one
   * {@code rewardParams} covers ({@link LedgerState.Snapshot#stagedRewardParams()}). A checkpoint
   * cut between such an enactment and the next boundary would otherwise lose it. It rides inside
   * the reward-params entry, likewise self-describing in its count — 5 elements with nothing
   * staged, 6 with the staged {@code epoch => params} map. The two v8 extensions sit in different
   * entries and are independent: each reader decides from its own entry's count. A v2–v7 stream
   * must still carry exactly 5 there.
   *
   * <p>v9 (L-REFUND-DREPSEED) appends the <b>recorded DRep deposits</b> ({@link
   * LedgerState.Snapshot#drepDeposits()} — upstream's {@code DRepState.drepDeposit} per registered
   * DRep), a twentieth top-level field: the top-level arity grows from 21 to 22, and the
   * version/arity pair check keeps a v9 stream from being read as a v6–v8 one. A v2–v8 checkpoint
   * decodes with no deposits, so every DRep falls back to the refund rule's parameter bound — the
   * pre-bump behaviour — and a producer restart needs no wipe.
   *
   * <p><b>A state with no recorded DRep deposit, no registration stamps, and no DRep delegators is
   * written as v8</b>, byte-identical to what the v8 writer produced. This is the same
   * minimal-encoding rule the self-describing entries already follow (an unstaged reward-params
   * entry keeps its v7 five elements): the version word names the layout the stream actually uses,
   * never more. A v8 reader can therefore still read such a stream, correctly — it lacks nothing —
   * while a stream that does carry DRep deposits is v9 and refused by a v8 reader, which is what
   * the bump is for.
   *
   * <p>v10 appends two fields, in order. First the per-pool <b>registration-epoch stamps</b>
   * ({@link LedgerState.Snapshot#poolRegistrationEpochs()} — upstream's {@code bksRegisteredIn},
   * L-CERTFOLLOW C2). Expiry of a Leios key is judged from the latest stamp at or before the
   * freeze. A checkpoint that drops them restores every stamp as unknown, and unknown counts as not
   * expired, so a key that had already aged out is seated again after restart. Second, the
   * credentialed-DRep → stake-credential <b>delegator sets</b> ({@link
   * LedgerState.Snapshot#drepDelegators()} — upstream's {@code drepDelegs}). An empty map is
   * unknown, not "nobody delegates"; {@code drepDelegationCleared} is the only negative answer and
   * is not in this checkpoint, so a v2–v9 restore cannot reject a withdrawal merely because the set
   * was absent. The top-level arity grows from 22 to 24. A v10 stream always carries the v9
   * DRep-deposit field (empty when none are recorded), then the stamp map, then the delegator map.
   * A v2–v9 checkpoint decodes with no stamps and no delegators. A state with deposits but neither
   * v10 field stays v9, byte-identical; a state with either v10 field is v10.
   *
   * <p>v11 appends {@code psFutureStakePoolParams} ({@link
   * LedgerState.Snapshot#futureStakePools()}): pool id hex → {@code [vrf, pool parameters]}.
   * POOLREAP applies that map at the epoch boundary (cardano-ledger {@code a8202cd7f3}, {@code
   * PoolReap.hs} {@code poolReapTransition}), which Conway's EPOCH runs after SNAP. A checkpoint
   * cut before that boundary must still be holding the map, or the resume pays the
   * pre-re-registration margin. The constant {@link #FORMAT_VERSION} stays 10: {@code version >=
   * FORMAT_VERSION} is the gate for the v10 fields, and v11 is {@link #FORMAT_VERSION_V11}. A v11
   * stream carries the v9 and v10 fields even when they are empty, so the new map stays at one
   * position. An empty future-pool map is written as v8, v9, or v10, the bytes those writers
   * already produced. A v2–v10 checkpoint decodes with an empty map.
   *
   * <p>v12 appends the per-pool {@code spsDeposit} ({@link LedgerState.Snapshot#poolDeposits()}).
   * POOLREAP refunds that amount, not the protocol {@code poolDeposit} in force at the boundary. A
   * v12 stream carries the v11 future-pool map even when it is empty. An empty deposit map keeps
   * the v8–v11 bytes. A v2–v11 checkpoint decodes with an empty map, and the reap then uses the
   * protocol parameter, which is the pre-bump behaviour.
   *
   * <p>v13 (X38) appends the {@code keyDeposit} parameter σ keeps ({@link
   * LedgerState.Snapshot#keyDeposit()}), a signed integer like {@code poolDeposit}: the amount a
   * deprecated tag-0 stake registration records as the account's deposit (upstream stores {@code
   * ppKeyDeposit} at every registration, cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Rules/Deleg.hs:236-242}). A resume that dropped it would record nothing at such a
   * registration while the live σ records the parameter, so the two would refund differently. A v13
   * stream carries the v9–v12 fields even when they are empty. An unknown key deposit ({@code -1})
   * keeps the v8–v12 bytes. A v2–v12 checkpoint decodes with {@code -1}: a tag-0 registration after
   * the resume records nothing and its refund falls back to the parameter of the day, which is the
   * pre-bump behaviour, so a producer restart needs no wipe; the parameter is known again after the
   * next snapshot seed or enacted change of it. Such a checkpoint is not refused: what it lacks is
   * a record the fold falls back from, not a value it got wrong.
   *
   * <p>v14 (W42-7) appends the live voting-key stamp ({@link LedgerState.Snapshot#w42BlsStamps()}):
   * pool id hex → {@code [raw leios_key, bksRegisteredIn]}. A same-key re-registration keeps that
   * epoch; a rotated key replaces it at POOLREAP. A v14 stream carries the v9–v13 fields even when
   * they are empty, including a {@code keyDeposit} of {@code -1}. An empty stamp map keeps the
   * v8–v13 bytes, so a W36 checkpoint stays the version it already was. A v2–v13 checkpoint decodes
   * with an empty map.
   *
   * <p>v15 appends the pre-Conway pointer-stake table ({@link LedgerState.Snapshot#stakePointers()}
   * plus {@link LedgerState.Snapshot#pointerStakeActive()}): the {@code Ptr(slot, txIx, certIx)} →
   * credential map a resume needs to resolve pointer-address UTxO the same way the fold did, and
   * the flag that says whether that coin counts toward the frozen stake snapshots. Unlike the
   * v9–v14 bumps, v15 is gated on the <em>flag</em>, not on the map: unless v16/v17 is needed, a state with {@code
   * pointerStakeActive == false} — every Conway/Dijkstra state today — keeps its exact v8–v14
   * bytes, while a state with the flag set writes v15 even when the map is empty. A v15 stream
   * carries the v9–v14 fields even when they are empty. A v2–v14 checkpoint decodes with an empty
   * map and a cleared flag, which is the pre-bump behaviour (pointer stake ignored).
   *
   * <p>v16 appends the recorded DRep anchors. A v16 stream carries the v9–v15 fields even when
   * they are empty; an empty anchor map keeps the v8–v15 bytes, and a v2–v15 checkpoint decodes
   * with no anchors (every DRep reads as anchor-unknown — the pre-bump behaviour).
   *
   * <p>v17 appends the exact current DRep account pointers. PV9 reverse memberships can retain
   * stale entries and cannot reconstruct those pointers. Presence of this field, including an
   * empty map, disables legacy reconstruction. States without pointers or reverse memberships
   * retain the older layouts; v2–v16 checkpoints retain the historical restore fallback. A v17
   * stream carries the v16 anchors even when they are empty.
   *
   * <p>Note this bump is deliberately NOT coupled to the deferred {@code Segment} per-record CRC
   * (AR4-06(a)), despite both being called "a format revision". They are different formats with
   * different mechanics: this codec already versions itself and reads every prior version, so
   * adding a field is cheap; {@code Segment} has no version constant at all, so its CRC means
   * introducing versioning where none exists — its own workstream, on its own recorded trigger.
   * Coupling them would have parked this correctness fix behind that one.
   */
  public static final int FORMAT_VERSION = 10;

  /**
   * Layout that carries {@link LedgerState.Snapshot#futureStakePools()}. Not {@link
   * #FORMAT_VERSION}: that constant is the v10 field gate ({@code version >= FORMAT_VERSION}).
   */
  private static final int FORMAT_VERSION_V11 = 11;

  /** Layout that carries {@link LedgerState.Snapshot#poolDeposits()}. */
  private static final int FORMAT_VERSION_V12 = 12;

  /** Layout that carries {@link LedgerState.Snapshot#keyDeposit()}. */
  private static final int FORMAT_VERSION_V13 = 13;

  /** Layout that carries {@link LedgerState.Snapshot#w42BlsStamps()}. */
  private static final int FORMAT_VERSION_V14 = 14;

  /**
   * Layout that carries {@link LedgerState.Snapshot#stakePointers()} and {@link
   * LedgerState.Snapshot#pointerStakeActive()}.
   */
  public static final int FORMAT_VERSION_V15 = 15;

  /**
   * v16 (DEBUG-EPOCHSTATE gate 1) appends the recorded DRep anchors ({@link
   * LedgerState.Snapshot#drepAnchors()} — upstream's {@code DRepState.drepAnchor} verbatim
   * item bytes per registered DRep) as a new trailing top-level field (arity 30 → 31): the
   * version/arity pair check keeps a v16 stream from being read as a v15 one. A v15 checkpoint decodes with no
   * anchors (every DRep reads as anchor-unknown — the pre-bump behaviour), and a producer
   * restart loses no anchor it had, since a state with anchors always writes v16. A state
   * with no anchor still writes its older version byte-identically (the minimal-encoding
   * rule), so an empty anchor map does not force v16.
   */
  public static final int FORMAT_VERSION_V16 = 16;

  /** Layout carrying the exact current DRep account pointers independently of reverse sets. */
  private static final int FORMAT_VERSION_V17 = 17;

  /** The v17 top-level arity: v16's plus the exact DRep account pointers. */
  private static final int TOP_ARITY_V17 = 32;

  /** {@link LedgerState.Snapshot#keyDeposit()} when the parameter is unknown. */
  private static final long KEY_DEPOSIT_UNKNOWN = -1L;

  /** The prior versions v10 still decodes (see the version history above). */
  private static final int FORMAT_VERSION_V9 = 9;

  private static final int FORMAT_VERSION_V8 = 8;

  private static final int FORMAT_VERSION_V7 = 7;

  private static final int FORMAT_VERSION_V6 = 6;

  private static final int FORMAT_VERSION_V5 = 5;

  private static final int FORMAT_VERSION_V4 = 4;

  private static final int FORMAT_VERSION_V3 = 3;

  private static final int FORMAT_VERSION_V2 = 2;

  /**
   * Top-level array arity: {@code [magic, version, <19 payload fields>]}. Shared by v6, v7 and v8 —
   * v7's addition is nested inside each stake snapshot and v8's inside the pots entry, not new
   * top-level fields.
   */
  private static final int TOP_ARITY_V8 = 21;

  /** The v14 top-level arity: v13's plus the live {@code (key, bksRegisteredIn)} map. */
  private static final int TOP_ARITY_V14 = 28;

  /** The v15 top-level arity: v14's plus the stake-pointer map and the pointer-stake flag. */
  private static final int TOP_ARITY_V15 = 30;

  /** The v16 top-level arity: v15's plus the recorded DRep anchors. */
  private static final int TOP_ARITY_V16 = 31;

  /** The v13 top-level arity: v12's plus the {@code keyDeposit} parameter. */
  private static final int TOP_ARITY_V13 = 27;

  /** The v12 top-level arity: v11's plus the per-pool {@code spsDeposit} map. */
  private static final int TOP_ARITY_V12 = 26;

  /** The v11 top-level arity: v10's plus {@code psFutureStakePoolParams}. */
  private static final int TOP_ARITY_V11 = 25;

  /** The v10 top-level arity: v9's plus the registration-epoch stamps and the DRep delegators. */
  private static final int TOP_ARITY_V10 = 24;

  /** The v9 top-level arity: v8's plus the recorded DRep deposits. */
  private static final int TOP_ARITY_V9 = 22;

  /** The v5 top-level arity ({@code <18 payload fields>}), still decodable. */
  private static final int TOP_ARITY_V5 = 20;

  /** The v2/v3/v4 top-level arity ({@code <17 payload fields>}), still decodable. */
  private static final int TOP_ARITY_LEGACY = 19;

  /**
   * The arity each accepted version carries. Version and arity are checked as a PAIR: a stream
   * claiming one version with another's arity is malformed, not merely old, and reading it would
   * silently misalign every field after the divergence. v6, v7 and v8 map to the same value — v7
   * and v8 add their fields inside nested entries, so the top level did not grow.
   */
  private static long expectedArity(int version) {
    return switch (version) {
      case FORMAT_VERSION_V17 -> TOP_ARITY_V17;
      case FORMAT_VERSION_V16 -> TOP_ARITY_V16;
      case FORMAT_VERSION_V15 -> TOP_ARITY_V15;
      case FORMAT_VERSION_V14 -> TOP_ARITY_V14;
      case FORMAT_VERSION_V13 -> TOP_ARITY_V13;
      case FORMAT_VERSION_V12 -> TOP_ARITY_V12;
      case FORMAT_VERSION_V11 -> TOP_ARITY_V11;
      case FORMAT_VERSION -> TOP_ARITY_V10;
      case FORMAT_VERSION_V9 -> TOP_ARITY_V9;
      case FORMAT_VERSION_V8, FORMAT_VERSION_V7, FORMAT_VERSION_V6 -> TOP_ARITY_V8;
      case FORMAT_VERSION_V5 -> TOP_ARITY_V5;
      default -> TOP_ARITY_LEGACY;
    };
  }

  /**
   * Total order over credentials: key hash ({@code isScript == false}) before script hash, then
   * unsigned-lexicographic hash. This is the ledger's historical checkpoint order — NOT {@link
   * Credential#LEDGER_ORDER} (script-first), which would silently rewrite every checkpoint's bytes.
   */
  public static final Comparator<Credential> CRED_ORDER =
      (a, b) -> {
        int c = Boolean.compare(a.isScript(), b.isScript());
        return c != 0 ? c : a.compareHashUnsigned(b);
      };

  /** Total order over gov-action ids: unsigned-lexicographic txId first, then the action index. */
  public static final Comparator<Governance.GovActionId> GOV_ACTION_ORDER =
      (a, b) -> {
        int c = a.compareTxIdUnsigned(b);
        return c != 0 ? c : Integer.compare(a.index(), b.index());
      };

  private LedgerStateCheckpointCodec() {}

  // ---- encode ---------------------------------------------------------------------------------

  /** Serialize a checkpoint to a self-describing, deterministically-ordered CBOR byte string. */
  public static byte[] encode(LedgerState.Snapshot s) {
    // R5-S1-011: start from an O(1) size estimate so a full checkpoint does not grow its way up
    // from the default. The bytes are identical either way — this only sizes the first array.
    CborWriter w = new CborWriter(estimatedCapacity(s));
    encodeInto(w, s);
    return w.toByteArray();
  }

  /**
   * Stream {@link #encode}'s exact bytes to {@code out} through a {@code bufferBytes} buffer,
   * without ever holding the whole checkpoint (hundreds of MiB on mainnet) in memory. Returns the
   * number of bytes written. The encoding is deterministic, so two calls on one snapshot produce
   * the same length — a caller may count first and stream second.
   */
  public static long encodeTo(LedgerState.Snapshot s, java.io.OutputStream out, int bufferBytes) {
    CountingOutputStream counted = new CountingOutputStream(out);
    CborWriter w = CborWriter.streaming(counted, bufferBytes);
    encodeInto(w, s);
    w.flush();
    return counted.written;
  }

  private static final class CountingOutputStream extends java.io.OutputStream {
    private final java.io.OutputStream out;
    long written;

    CountingOutputStream(java.io.OutputStream out) {
      this.out = out;
    }

    @Override
    public void write(int b) throws java.io.IOException {
      out.write(b);
      written++;
    }

    @Override
    public void write(byte[] b, int off, int len) throws java.io.IOException {
      out.write(b, off, len);
      written += len;
    }
  }

  private static void encodeInto(CborWriter w, LedgerState.Snapshot s) {
    // Exact account pointers need v17 even when empty: PV9 reverse memberships may be stale.
    // With no pointer field, preserve the older layouts and their restore fallback. v17 whenever
    // a stakeDRep field is present (even empty); v16 only when a recorded DRep anchor has to
    // travel with no stakeDRep field — so a v16 stream always carries a NON-EMPTY anchor map of
    // byte strings, which the reader tells apart from the historical local-parent v16
    // (credential values, possibly empty) by shape. A v17 stream carries both fields, each even
    // when empty. v15 only when pointer stake is active: the flag (not the map) gates it, so a
    // state with pointerStakeActive == false keeps its exact v8–v14 bytes. v14 only when a live
    // W42 voting-key stamp has to travel. v13 only when a known key deposit has to travel (X38),
    // or when v14 needs the field present. v12 only when a stored pool deposit has to travel. v11
    // only when a future-pool re-registration has to travel. Otherwise v10, v9, or v8 as before.
    // An empty new map does not change those bytes.
    boolean v17 = s.stakeDRep().isPresent();
    boolean v16 = v17 || !s.drepAnchors().isEmpty();
    boolean v15 = v16 || s.pointerStakeActive();
    boolean v14 = v15 || !s.w42BlsStamps().isEmpty();
    boolean v13 = v14 || s.keyDeposit() != KEY_DEPOSIT_UNKNOWN;
    boolean v12 = v13 || !s.poolDeposits().isEmpty();
    boolean v11 = v12 || !s.futureStakePools().isEmpty();
    boolean v10 = v11 || !s.poolRegistrationEpochs().isEmpty() || !s.drepDelegators().isEmpty();
    boolean v9 = v10 || !s.drepDeposits().isEmpty();
    int version =
        v17
            ? FORMAT_VERSION_V17
            : v16
                ? FORMAT_VERSION_V16
                : v15
                    ? FORMAT_VERSION_V15
                    : v14
                        ? FORMAT_VERSION_V14
                        : v13
                            ? FORMAT_VERSION_V13
                            : v12
                                ? FORMAT_VERSION_V12
                                : v11
                                    ? FORMAT_VERSION_V11
                                    : v10
                                        ? FORMAT_VERSION
                                        : v9 ? FORMAT_VERSION_V9 : FORMAT_VERSION_V8;
    int arity =
        v17
            ? TOP_ARITY_V17
            : v16
                ? TOP_ARITY_V16
                : v15
                    ? TOP_ARITY_V15
                    : v14
                        ? TOP_ARITY_V14
                        : v13
                            ? TOP_ARITY_V13
                            : v12
                                ? TOP_ARITY_V12
                                : v11
                                    ? TOP_ARITY_V11
                                    : v10
                                        ? TOP_ARITY_V10
                                        : v9 ? TOP_ARITY_V9 : TOP_ARITY_V8;
    w.writeArrayHeader(arity).writeText(MAGIC).writeUInt(version);
    writeSnapshots(w, s.snapshots());
    writeCredLongMap(w, s.rewardBalances());
    writeOptionalPots(w, s.pots(), s.rewardFeeSnapshot());
    writeOptionalRewardParams(w, s.rewardParams(), s.stagedRewardParams());
    writePoolParamsMap(w, s.poolParams());
    writeStrBytesMap(w, s.registeredPools());
    writeCredBytesMap(w, s.delegations());
    writeCredSet(w, s.registeredStake());
    writeStrLongMap(w, s.blocksThisEpoch());
    writeStrLongMap(w, s.blocksPrevEpoch());
    writeStrLongMap(w, s.pendingRetirements());
    // v2 completeness fields.
    writeCredLongMap(w, s.stakeDeposits());
    writeCredLongMap(w, s.bootstrapStakeDeposits());
    writePoolParamsMap(w, s.currentPoolParams());
    w.writeInt(s.poolDeposit()); // signed: -1 = unseeded sentinel
    w.writeInt(s.govActionLifetime()); // signed: -1 = unseeded sentinel
    writeProposalDeposits(w, s.proposalDeposits());
    // v5: the Dijkstra tag-19 Leios voting keys.
    writeLeiosKeys(w, s.poolLeiosKeys());
    // v6: the mid-epoch treasury_donation accumulator.
    w.writeUInt(s.pendingTreasuryDonation());
    // v9: the recorded DRep deposits. A v10 stream carries the field even when it is empty, so the
    // stamp map that follows stays at a fixed position.
    if (v9) {
      writeCredLongMap(w, s.drepDeposits());
    }
    // v10: stamps, then delegators. Both fields are present even when one of them is empty, so a
    // reader can tell them apart by position.
    if (v10) {
      writeRegistrationEpochs(w, s.poolRegistrationEpochs());
      writeDrepDelegators(w, s.drepDelegators());
    }
    if (v11) {
      writeFutureStakePools(w, s.futureStakePools());
    }
    if (v12) {
      writeStrLongMap(w, s.poolDeposits());
    }
    if (v13) {
      w.writeInt(s.keyDeposit()); // signed, like poolDeposit
    }
    if (v14) {
      writeW42BlsStamps(w, s.w42BlsStamps());
    }
    if (v15) {
      writeStakePointers(w, s.stakePointers());
      w.writeBool(s.pointerStakeActive());
    }
    if (v16) {
      writeCredBytesMap(w, s.drepAnchors());
    }
    if (v17) {
      writeDrepPointers(w, s.stakeDRep().orElseThrow());
    }
  }

  /**
   * R5-S1-011: an O(1) starting size for {@link #encode} from the collection sizes alone. Each map
   * entry is charged a coarse per-entry upper bound for its key, value and framing; the stake
   * snapshots (whose entry count is not exposed O(1)) get a flat allowance. Undershooting only
   * costs a grow — the encoded bytes are identical either way — so the total is clamped to {@code
   * [256, 1 << 29]}.
   */
  private static int estimatedCapacity(LedgerState.Snapshot s) {
    long est =
        (1L << 20)
            + 96L * s.rewardBalances().size()
            + 256L * s.poolParams().size()
            + 96L * s.registeredPools().size()
            + 128L * s.delegations().size()
            + 64L * s.registeredStake().size()
            + 48L * s.blocksThisEpoch().size()
            + 48L * s.blocksPrevEpoch().size()
            + 48L * s.pendingRetirements().size()
            + 96L * s.stakeDeposits().size()
            + 96L * s.bootstrapStakeDeposits().size()
            + 256L * s.currentPoolParams().size()
            + 64L * s.proposalDeposits().size()
            + 128L * s.poolLeiosKeys().size()
            + 64L * s.stagedRewardParams().size()
            + 96L * s.drepDeposits().size()
            + 64L * s.poolRegistrationEpochs().size()
            + 128L * s.drepDelegators().size()
            + 256L * s.futureStakePools().size()
            + 48L * s.poolDeposits().size()
            + 128L * s.w42BlsStamps().size()
            + 96L * s.stakePointers().size()
            + 192L * s.drepAnchors().size()
            + 96L * s.stakeDRep().map(Map::size).orElse(0);
    if (s.snapshots().isPresent()) {
      LedgerState.Snapshot.Snapshots snaps = s.snapshots().get();
      est +=
          estimatedStakeSnapshotCapacity(snaps.mark())
              + estimatedStakeSnapshotCapacity(snaps.set())
              + estimatedStakeSnapshotCapacity(snaps.go());
    }
    return (int) Math.min(1 << 29, Math.max(256L, est));
  }

  private static long estimatedStakeSnapshotCapacity(StakeSnapshot snap) {
    if (snap == null) {
      return 0L;
    }
    return 64L * snap.stake().size()
        + 96L * snap.delegations().size()
        + (snap.poolVrfs() == null ? 0L : 96L * snap.poolVrfs().size())
        + (snap.poolParams() == null ? 0L : 256L * snap.poolParams().size());
  }

  /**
   * The pre-Conway pointer-stake table: {@code {Ptr => credential}} with each pointer a {@code
   * [slot, txIx, certIx]} uint triple, emitted sorted by {@code (slot, txIx, certIx)} unsigned for
   * byte-determinism.
   */
  private static void writeStakePointers(CborWriter w, Map<Addresses.StakePointer, Credential> m) {
    List<Addresses.StakePointer> keys = new ArrayList<>(m.keySet());
    keys.sort(
        (a, b) -> {
          int slot = Long.compareUnsigned(a.slot(), b.slot());
          if (slot != 0) {
            return slot;
          }
          int txIx = Integer.compareUnsigned(a.txIx(), b.txIx());
          return txIx != 0 ? txIx : Integer.compareUnsigned(a.certIx(), b.certIx());
        });
    w.writeMapHeader(keys.size());
    for (Addresses.StakePointer p : keys) {
      w.writeArrayHeader(3)
          .writeUInt(p.slot())
          .writeUInt(Integer.toUnsignedLong(p.txIx()))
          .writeUInt(Integer.toUnsignedLong(p.certIx()));
      writeCredential(w, m.get(p));
    }
  }

  /** Sorted by pool-id hex: {@code {poolId => [raw leios_key, bksRegisteredIn]}}. */
  private static void writeW42BlsStamps(CborWriter w, Map<String, LedgerState.W42BlsStamp> m) {
    List<String> keys = sortedKeys(m);
    w.writeMapHeader(keys.size());
    for (String key : keys) {
      LedgerState.W42BlsStamp stamp = m.get(key);
      w.writeText(key)
          .writeArrayHeader(2)
          .writeBytes(stamp.rawKey())
          .writeUInt(stamp.registeredIn());
    }
  }

  /** Sorted by pool-id hex: {@code {poolId => [vrf, pool parameters]}}. */
  private static void writeFutureStakePools(CborWriter w, Map<String, FutureStakePool> m) {
    List<String> keys = sortedKeys(m);
    w.writeMapHeader(keys.size());
    for (String key : keys) {
      FutureStakePool future = m.get(key);
      w.writeText(key).writeArrayHeader(2).writeBytes(future.vrfKeyHash());
      writePoolParameters(w, future.params());
    }
  }

  private static void writeSnapshots(CborWriter w, Optional<LedgerState.Snapshot.Snapshots> snaps) {
    if (snaps.isEmpty()) {
      w.writeNull();
      return;
    }
    LedgerState.Snapshot.Snapshots s = snaps.get();
    w.writeArrayHeader(4);
    writeStakeSnapshot(w, s.mark());
    writeStakeSnapshot(w, s.set());
    writeStakeSnapshot(w, s.go());
    w.writeUInt(s.currentEpoch());
  }

  private static void writeStakeSnapshot(CborWriter w, StakeSnapshot s) {
    // v7: [stake, delegations, poolVrfs/null, poolParams/null] — the frozen pool SET (v3, WP12)
    // and the frozen pool PARAMETERS (v7, L-PPFREEZE) both travel with the snapshot they were
    // frozen alongside.
    w.writeArrayHeader(4);
    writeCredLongMap(w, s.stake());
    writeCredBytesMap(w, s.delegations());
    if (s.poolVrfs() == null) {
      w.writeNull();
    } else {
      writeStrBytesMap(w, s.poolVrfs());
    }
    if (s.poolParams() == null) {
      w.writeNull();
    } else {
      writePoolParamsMap(w, s.poolParams());
    }
  }

  private static void writeOptionalPots(
      CborWriter w, Optional<Pots> pots, OptionalLong feeSnapshot) {
    if (pots.isEmpty()) {
      w.writeNull();
      return;
    }
    Pots p = pots.get();
    // v8: [treasury, reserves, fees, feeSnapshot]; a snapshot that does not carry the frozen value
    // keeps the 3-element form, so it round-trips as "not carried".
    w.writeArrayHeader(feeSnapshot.isPresent() ? 4 : 3)
        .writeUInt(p.treasury())
        .writeUInt(p.reserves())
        .writeUInt(p.fees());
    feeSnapshot.ifPresent(w::writeUInt);
  }

  private static void writeOptionalRewardParams(
      CborWriter w, Optional<RewardParams> rp, Map<Long, RewardParams> staged) {
    if (rp.isEmpty()) {
      if (!staged.isEmpty()) {
        throw new IllegalStateException("staged reward params without seeded reward params");
      }
      w.writeNull();
      return;
    }
    // LED18-1: the Dijkstra CIP-50 pledge-leverage cap (RewardParams.maxPledgeLeverage) travels
    // with the params it caps. The sixth element is the current leverage ratio when set, the
    // last element is the staged map when non-empty — so an unleveled, unstaged state still
    // encodes exactly as v7/v8 did (5 elements), and either extension alone adds one element (6),
    // both together two (7). Each staged entry likewise carries its own leverage as an optional
    // sixth field.
    //
    // EP10: the major-12 reward floors (RewardParams.minPoolCost/minPoolMargin) travel the same
    // way, as one optional element [minPoolCost, num, den] right after the leverage (a three-entry
    // array, where a leverage ratio is a two-entry one), in the current params and in each staged
    // entry. A state without floors encodes exactly as before.
    RewardParams current = rp.get();
    w.writeArrayHeader(
        5 + optionalTailCount(current) + (staged.isEmpty() ? 0 : 1));
    writeRewardParamFields(w, current);
    writeOptionalTail(w, current);
    if (!staged.isEmpty()) {
      List<Long> epochs = new ArrayList<>(staged.keySet());
      epochs.sort(Comparator.naturalOrder());
      w.writeMapHeader(epochs.size());
      for (Long epoch : epochs) {
        RewardParams sp = staged.get(epoch);
        w.writeUInt(epoch);
        w.writeArrayHeader(5 + optionalTailCount(sp));
        writeRewardParamFields(w, sp);
        writeOptionalTail(w, sp);
      }
    }
  }

  /** LED18-1/EP10: how many optional elements (leverage, floors) {@code p} adds to its base five. */
  private static int optionalTailCount(RewardParams p) {
    return (p.maxPledgeLeverage() != null ? 1 : 0) + (p.hasRewardFloors() ? 1 : 0);
  }

  /** LED18-1/EP10: the leverage ratio when set, then the floors {@code [cost, num, den]} when set. */
  private static void writeOptionalTail(CborWriter w, RewardParams p) {
    if (p.maxPledgeLeverage() != null) {
      writeRatio(w, p.maxPledgeLeverage());
    }
    if (p.hasRewardFloors()) {
      w.writeArrayHeader(3)
          .writeUInt(p.minPoolCost())
          .writeInteger(p.minPoolMargin().numerator())
          .writeInteger(p.minPoolMargin().denominator());
    }
  }

  private static void writeRewardParamFields(CborWriter w, RewardParams p) {
    writeRatio(w, p.rho());
    writeRatio(w, p.tau());
    writeRatio(w, p.a0());
    w.writeUInt(p.nOpt());
    writeRatio(w, p.d());
  }

  private static void writeRatio(CborWriter w, Ratio r) {
    w.writeArrayHeader(2).writeInteger(r.numerator()).writeInteger(r.denominator());
  }

  private static void writePoolParamsMap(CborWriter w, Map<String, PoolParameters> m) {
    List<String> keys = sortedKeys(m);
    w.writeMapHeader(keys.size());
    for (String k : keys) {
      w.writeText(k);
      writePoolParameters(w, m.get(k));
    }
  }

  private static void writePoolParameters(CborWriter w, PoolParameters p) {
    // Self-describing arity: 9 when the pool registered a w30 leios_key, 8 otherwise — so a
    // keyless pool's bytes are identical to v3's and a v2/v3 checkpoint still decodes.
    w.writeArrayHeader(p.rawLeiosKey().isPresent() ? 9 : 8)
        .writeUInt(p.pledge())
        .writeUInt(p.cost());
    writeRatio(w, p.margin());
    writeCredential(w, p.rewardAccount());
    w.writeArrayHeader(p.owners().size());
    for (Credential o : p.owners()) {
      writeCredential(w, o);
    }
    w.writeArrayHeader(p.relays().size());
    for (Relay r : p.relays()) {
      writeRelay(w, r);
    }
    writeOptionalBytes(w, p.rawRelays());
    writeOptionalBytes(w, p.rawMetadata());
    p.rawLeiosKey().ifPresent(w::writeBytes);
  }

  /**
   * The Leios voting keys, sorted by pool-id hex for byte-determinism: {@code {poolIdHex =>
   * [bls_pubkey, bls_possession_proof, registeredEpoch]}}. The epoch is signed — {@code -1} is the
   * "epoch unknown when folded" sentinel {@link LedgerState.LeiosKeyState} documents.
   */
  private static void writeLeiosKeys(CborWriter w, Map<String, LedgerState.LeiosKeyState> m) {
    List<String> keys = sortedKeys(m);
    w.writeMapHeader(keys.size());
    for (String k : keys) {
      w.writeText(k);
      LedgerState.LeiosKeyState v = m.get(k);
      w.writeArrayHeader(3)
          .writeBytes(v.blsPubKey())
          .writeBytes(v.blsPop())
          .writeInt(v.registeredEpoch());
    }
  }

  /**
   * Registration-epoch stamps, sorted by pool-id hex: {@code {poolIdHex => [epoch, ...]}} with the
   * epochs ascending. Every epoch is a non-negative uint — {@link LedgerState} does not record a
   * stamp when the epoch is unknown.
   */
  private static void writeRegistrationEpochs(CborWriter w, Map<String, List<Long>> m) {
    List<String> keys = sortedKeys(m);
    w.writeMapHeader(keys.size());
    for (String k : keys) {
      w.writeText(k);
      List<Long> epochs = m.get(k);
      w.writeArrayHeader(epochs.size());
      for (Long epoch : epochs) {
        w.writeUInt(epoch);
      }
    }
  }

  private static void writeRelay(CborWriter w, Relay r) {
    switch (r) {
      case Relay.Address a ->
          w.writeArrayHeader(3).writeUInt(0).writeBytes(a.ip()).writeUInt(a.port());
      case Relay.Host h ->
          w.writeArrayHeader(3).writeUInt(1).writeText(h.dnsName()).writeUInt(h.port());
      case Relay.Srv s -> w.writeArrayHeader(2).writeUInt(2).writeText(s.dnsName());
    }
  }

  public static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeBool(c.isScript()).writeBytes(c.hashReadOnly());
  }

  /**
   * The gov-action-deposit return accumulator: a map keyed by {@code gov_action_id = [txId, index]}
   * with each value the {@code [deposit, returnCredential, expiresAfter]} triple. Emitted sorted by
   * {@link #GOV_ACTION_ORDER} for byte-determinism.
   */
  private static void writeProposalDeposits(
      CborWriter w, Map<Governance.GovActionId, LedgerState.ProposalDeposit> m) {
    List<Governance.GovActionId> keys = new ArrayList<>(m.keySet());
    keys.sort(GOV_ACTION_ORDER);
    w.writeMapHeader(keys.size());
    for (Governance.GovActionId id : keys) {
      writeGovActionId(w, id);
      LedgerState.ProposalDeposit pd = m.get(id);
      w.writeArrayHeader(3).writeUInt(pd.deposit());
      writeCredential(w, pd.returnCredential());
      w.writeUInt(pd.expiresAfter()); // an epoch — non-negative like every other epoch here
    }
  }

  public static void writeGovActionId(CborWriter w, Governance.GovActionId id) {
    w.writeArrayHeader(2).writeBytes(id.txId()).writeUInt(id.index());
  }

  private static void writeCredLongMap(CborWriter w, Map<Credential, Long> m) {
    List<Credential> keys = new ArrayList<>(m.keySet());
    keys.sort(CRED_ORDER);
    w.writeMapHeader(keys.size());
    for (Credential c : keys) {
      writeCredential(w, c);
      w.writeUInt(m.get(c));
    }
  }

  private static void writeCredBytesMap(CborWriter w, Map<Credential, byte[]> m) {
    List<Credential> keys = new ArrayList<>(m.keySet());
    keys.sort(CRED_ORDER);
    w.writeMapHeader(keys.size());
    for (Credential c : keys) {
      writeCredential(w, c);
      w.writeBytes(m.get(c));
    }
  }

  private static void writeCredSet(CborWriter w, Set<Credential> set) {
    List<Credential> creds = new ArrayList<>(set);
    creds.sort(CRED_ORDER);
    w.writeArrayHeader(creds.size());
    for (Credential c : creds) {
      writeCredential(w, c);
    }
  }

  private static void writeStrLongMap(CborWriter w, Map<String, Long> m) {
    List<String> keys = sortedKeys(m);
    w.writeMapHeader(keys.size());
    for (String k : keys) {
      w.writeText(k).writeUInt(m.get(k));
    }
  }

  private static void writeStrBytesMap(CborWriter w, Map<String, byte[]> m) {
    List<String> keys = sortedKeys(m);
    w.writeMapHeader(keys.size());
    for (String k : keys) {
      w.writeText(k).writeBytes(m.get(k));
    }
  }

  private static void writeOptionalBytes(CborWriter w, Optional<byte[]> bytes) {
    if (bytes.isEmpty()) {
      w.writeNull();
    } else {
      w.writeBytes(bytes.get());
    }
  }

  private static List<String> sortedKeys(Map<String, ?> m) {
    List<String> keys = new ArrayList<>(m.keySet());
    keys.sort(Comparator.naturalOrder());
    return keys;
  }

  // ---- decode ---------------------------------------------------------------------------------

  /**
   * Parse a checkpoint. Fails loudly (an unchecked exception) on a wrong magic/version, a malformed
   * or truncated stream, or trailing data — never returns a partially-restored state.
   */
  public static LedgerState.Snapshot decode(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    long topArity = r.readArrayHeader();
    if (topArity != TOP_ARITY_V17
        && topArity != TOP_ARITY_V16
        && topArity != TOP_ARITY_V15
        && topArity != TOP_ARITY_V14
        && topArity != TOP_ARITY_V13
        && topArity != TOP_ARITY_V12
        && topArity != TOP_ARITY_V11
        && topArity != TOP_ARITY_V10
        && topArity != TOP_ARITY_V9
        && topArity != TOP_ARITY_V8
        && topArity != TOP_ARITY_V5
        && topArity != TOP_ARITY_LEGACY) {
      throw new IllegalStateException(
          "ledger checkpoint expected "
              + TOP_ARITY_V17
              + " (or the older "
              + TOP_ARITY_V16
              + " / "
              + TOP_ARITY_V15
              + " / "
              + TOP_ARITY_V14
              + " / "
              + TOP_ARITY_V13
              + " / "
              + TOP_ARITY_V12
              + " / "
              + TOP_ARITY_V11
              + " / "
              + TOP_ARITY_V10
              + " / "
              + TOP_ARITY_V9
              + " / "
              + TOP_ARITY_V8
              + " / "
              + TOP_ARITY_V5
              + " / "
              + TOP_ARITY_LEGACY
              + ") entries but found "
              + topArity);
    }
    String magic = r.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported ledger checkpoint magic: " + magic);
    }
    int version = Math.toIntExact(r.readUInt());
    if (version != FORMAT_VERSION_V17
        && version != FORMAT_VERSION_V16
        && version != FORMAT_VERSION_V15
        && version != FORMAT_VERSION_V14
        && version != FORMAT_VERSION_V13
        && version != FORMAT_VERSION_V12
        && version != FORMAT_VERSION_V11
        && version != FORMAT_VERSION
        && version != FORMAT_VERSION_V9
        && version != FORMAT_VERSION_V8
        && version != FORMAT_VERSION_V7
        && version != FORMAT_VERSION_V6
        && version != FORMAT_VERSION_V5
        && version != FORMAT_VERSION_V4
        && version != FORMAT_VERSION_V3
        && version != FORMAT_VERSION_V2) {
      throw new IllegalStateException("unsupported ledger checkpoint version: " + version);
    }
    if (topArity != expectedArity(version)) {
      throw new IllegalStateException(
          "ledger checkpoint version " + version + " does not match its arity " + topArity);
    }
    // one instance per distinct credential across every map of this decode
    Map<Credential, Credential> in = new HashMap<>();
    Optional<LedgerState.Snapshot.Snapshots> snapshots = readSnapshots(r, in);
    Map<Credential, Long> rewardBalances = readCredLongMap(r, in);
    PotsEntry potsEntry = readOptionalPots(r);
    Map<Long, RewardParams> stagedRewardParams = new HashMap<>();
    Optional<RewardParams> rewardParams =
        readOptionalRewardParams(r, version >= FORMAT_VERSION_V8 ? stagedRewardParams : null);
    Map<String, PoolParameters> poolParams = readPoolParamsMap(r);
    Map<String, byte[]> registeredPools = readStrBytesMap(r);
    Map<Credential, byte[]> delegations = readCredBytesMap(r, in);
    Set<Credential> registeredStake = readCredSet(r, in);
    Map<String, Long> blocksThisEpoch = readStrLongMap(r);
    Map<String, Long> blocksPrevEpoch = readStrLongMap(r);
    Map<String, Long> pendingRetirements = readStrLongMap(r);
    // v2 completeness fields, in the same order encode() wrote them.
    Map<Credential, Long> stakeDeposits = readCredLongMap(r, in);
    Map<Credential, Long> bootstrapStakeDeposits = readCredLongMap(r, in);
    Map<String, PoolParameters> currentPoolParams = readPoolParamsMap(r);
    long poolDeposit = r.readInt();
    long govActionLifetime = r.readInt();
    Map<Governance.GovActionId, LedgerState.ProposalDeposit> proposalDeposits =
        readProposalDeposits(r);
    // v5: the Dijkstra tag-19 Leios voting keys; absent (and empty) in v2/v3/v4.
    Map<String, LedgerState.LeiosKeyState> poolLeiosKeys =
        version >= FORMAT_VERSION_V5 ? readLeiosKeys(r) : Map.of();
    // v6: the mid-epoch treasury_donation accumulator; absent (and zero) before v6, which is the
    // pre-bump behaviour exactly — an older checkpoint restores as it always did.
    long pendingTreasuryDonation = version >= FORMAT_VERSION_V6 ? r.readUInt() : 0L;
    // v9: the recorded DRep deposits; absent (and empty) before v9 — the parameter-bound fallback.
    // Gated on v9, not on FORMAT_VERSION: a v10 stream carries the field too, and a v9 stream must
    // still be read after the bump.
    Map<Credential, Long> drepDeposits =
        version >= FORMAT_VERSION_V9 ? readCredLongMap(r, in) : Map.of();
    // v10: stamps, then delegators. Absent (stamps unknown, delegators unknown) before v10.
    // An empty delegator map is not "nobody delegates" — see LedgerState#drepDelegationCleared.
    Map<String, List<Long>> poolRegistrationEpochs =
        version >= FORMAT_VERSION ? readRegistrationEpochs(r) : Map.of();
    Map<Credential, Set<Credential>> drepDelegators =
        version >= FORMAT_VERSION ? readDrepDelegators(r) : Map.of();
    Map<String, FutureStakePool> futureStakePools =
        version >= FORMAT_VERSION_V11 ? readFutureStakePools(r) : Map.of();
    Map<String, Long> poolDeposits = version >= FORMAT_VERSION_V12 ? readStrLongMap(r) : Map.of();
    // v13 (X38): unknown before v13, which is the pre-bump behaviour.
    long keyDeposit = version >= FORMAT_VERSION_V13 ? r.readInt() : KEY_DEPOSIT_UNKNOWN;
    Map<String, LedgerState.W42BlsStamp> w42BlsStamps =
        version >= FORMAT_VERSION_V14 ? readW42BlsStamps(r) : Map.of();
    // v15: the pointer-stake table and its flag; absent (and empty/cleared) before v15, which is
    // the pre-bump behaviour exactly — pointer stake is ignored.
    Map<Addresses.StakePointer, Credential> stakePointers =
        version >= FORMAT_VERSION_V15 ? readStakePointers(r) : Map.of();
    boolean pointerStakeActive = version >= FORMAT_VERSION_V15 && r.readBool();
    // v16/v17: the recorded DRep anchors, then the exact current DRep account pointers.
    // Absent (and unknown) before v16, which is the pre-bump behaviour exactly. V16 field 31 is
    // ambiguous across history — upstream wrote it as drepAnchors (credential -> bstr, never
    // empty) while the local parent wrote it as stakeDRep (credential -> credential, possibly
    // empty) — so a V16 trailing map is disambiguated by shape: an empty map is an
    // authoritative-empty local stakeDRep (present-but-empty, which disables the
    // reverse-membership fallback, unlike absence); otherwise the value's CBOR major type
    // decides (byte string -> upstream drepAnchors, credential array -> local stakeDRep).
    // V17 carries both fields in order. The writer below never emits an ambiguous V16: V16
    // requires a non-empty drepAnchors map with no stakeDRep field, and any present stakeDRep
    // (even empty) forces V17.
    Map<Credential, byte[]> drepAnchors;
    Optional<Map<Credential, Credential>> stakeDRep;
    if (version >= FORMAT_VERSION_V17) {
      drepAnchors = readCredBytesMap(r, in);
      stakeDRep = Optional.of(readDrepPointers(r));
    } else if (version == FORMAT_VERSION_V16) {
      long n = requireMap(r, "drep anchors or account pointers");
      if (n == 0) {
        drepAnchors = Map.of();
        stakeDRep = Optional.of(Map.of());
      } else {
        Credential first = readCredential(r);
        if (r.peekMajorType() == 2) {
          Map<Credential, byte[]> anchors = new HashMap<>();
          anchors.put(first, readBytes(r));
          for (long i = 1; i < n; i++) {
            anchors.put(readCredential(r), readBytes(r));
          }
          drepAnchors = anchors;
          stakeDRep = Optional.empty();
        } else {
          Map<Credential, Credential> pointers = new HashMap<>();
          pointers.put(first, readCredential(r));
          for (long i = 1; i < n; i++) {
            pointers.put(readCredential(r), readCredential(r));
          }
          drepAnchors = Map.of();
          stakeDRep = Optional.of(pointers);
        }
      }
    } else {
      drepAnchors = Map.of();
      stakeDRep = Optional.empty();
    }
    requireConsumed(r);
    return new LedgerState.Snapshot(
        snapshots,
        rewardBalances,
        potsEntry.pots(),
        rewardParams,
        poolParams,
        registeredPools,
        delegations,
        registeredStake,
        blocksThisEpoch,
        blocksPrevEpoch,
        pendingRetirements,
        stakeDeposits,
        bootstrapStakeDeposits,
        currentPoolParams,
        poolDeposit,
        govActionLifetime,
        proposalDeposits,
        poolLeiosKeys,
        pendingTreasuryDonation,
        potsEntry.feeSnapshot(),
        stagedRewardParams,
        drepDeposits,
        poolRegistrationEpochs,
        drepDelegators,
        futureStakePools,
        poolDeposits,
        keyDeposit,
        w42BlsStamps,
        stakePointers,
        pointerStakeActive,
        stakeDRep,
        drepAnchors);
  }

  private static Map<Addresses.StakePointer, Credential> readStakePointers(CborReader r) {
    long n = requireMap(r, "stake pointers");
    Map<Addresses.StakePointer, Credential> out = new HashMap<>();
    for (long i = 0; i < n; i++) {
      requireArray(r, 3, "stake pointer");
      long slot = r.readUInt();
      long txIx = r.readUInt();
      long certIx = r.readUInt();
      if ((txIx & ~0xffff_ffffL) != 0 || (certIx & ~0xffff_ffffL) != 0) {
        throw new IllegalStateException(
            "stake pointer index out of uint32 range: txIx " + txIx + ", certIx " + certIx);
      }
      Credential cred = readCredential(r);
      out.put(new Addresses.StakePointer(slot, (int) txIx, (int) certIx), cred);
    }
    return out;
  }

  private static Map<String, LedgerState.W42BlsStamp> readW42BlsStamps(CborReader r) {
    long n = requireMap(r, "w42 bls stamps");
    Map<String, LedgerState.W42BlsStamp> out = new HashMap<>();
    for (long i = 0; i < n; i++) {
      String poolId = r.readTextString();
      long arity = r.readArrayHeader();
      if (arity != 2) {
        throw new IllegalStateException("w42 bls stamp is 2 fields, not " + arity);
      }
      byte[] rawKey = readBytes(r);
      long registeredIn = r.readUInt();
      out.put(poolId, new LedgerState.W42BlsStamp(rawKey, registeredIn));
    }
    return out;
  }

  private static Map<String, FutureStakePool> readFutureStakePools(CborReader r) {
    long n = requireMap(r, "future stake pools");
    Map<String, FutureStakePool> out = new HashMap<>();
    for (long i = 0; i < n; i++) {
      String poolId = r.readTextString();
      requireArray(r, 2, "future stake pool");
      byte[] vrf = readBytes(r);
      out.put(poolId, new FutureStakePool(vrf, readPoolParameters(r)));
    }
    return out;
  }

  private static void writeDrepPointers(CborWriter w, Map<Credential, Credential> pointers) {
    List<Credential> stakers = new ArrayList<>(pointers.keySet());
    stakers.sort(CRED_ORDER);
    w.writeMapHeader(stakers.size());
    for (Credential staker : stakers) {
      writeCredential(w, staker);
      writeCredential(w, pointers.get(staker));
    }
  }

  private static Map<Credential, Credential> readDrepPointers(CborReader r) {
    long count = requireMap(r, "drep account pointers");
    Map<Credential, Credential> pointers = new HashMap<>();
    for (long i = 0; i < count; i++) {
      Credential staker = readCredential(r);
      pointers.put(staker, readCredential(r));
    }
    return pointers;
  }

  /**
   * DRep delegators, sorted by credential: {@code {drep => [staker, ...]}}. Both the map keys and
   * each member array use {@link #CRED_ORDER}.
   */
  private static void writeDrepDelegators(CborWriter w, Map<Credential, Set<Credential>> m) {
    List<Credential> keys = new ArrayList<>(m.keySet());
    keys.sort(CRED_ORDER);
    w.writeMapHeader(keys.size());
    for (Credential drep : keys) {
      writeCredential(w, drep);
      List<Credential> members = new ArrayList<>(m.get(drep));
      members.sort(CRED_ORDER);
      w.writeArrayHeader(members.size());
      for (Credential staker : members) {
        writeCredential(w, staker);
      }
    }
  }

  private static Map<Credential, Set<Credential>> readDrepDelegators(CborReader r) {
    long n = requireMap(r, "drep delegators");
    Map<Credential, Set<Credential>> out = new HashMap<>();
    for (long i = 0; i < n; i++) {
      Credential drep = readCredential(r);
      long m = requireArrayNonNeg(r, "drep delegator set");
      Set<Credential> members = new HashSet<>();
      for (long j = 0; j < m; j++) {
        members.add(readCredential(r));
      }
      out.put(drep, members);
    }
    return out;
  }

  private static Map<String, List<Long>> readRegistrationEpochs(CborReader r) {
    long n = requireMap(r, "pool registration epochs");
    Map<String, List<Long>> out = new HashMap<>();
    for (long i = 0; i < n; i++) {
      String poolIdHex = r.readTextString();
      long m = requireArrayNonNeg(r, "registration epochs");
      List<Long> epochs = new ArrayList<>();
      for (long j = 0; j < m; j++) {
        epochs.add(r.readUInt());
      }
      out.put(poolIdHex, epochs);
    }
    return out;
  }

  private static Map<String, LedgerState.LeiosKeyState> readLeiosKeys(CborReader r) {
    long n = requireMap(r, "leios key state");
    Map<String, LedgerState.LeiosKeyState> out = new HashMap<>();
    for (long i = 0; i < n; i++) {
      String poolIdHex = r.readTextString();
      requireArray(r, 3, "leios key state");
      byte[] pubKey = CborSegments.bytes(r.readByteString());
      byte[] pop = CborSegments.bytes(r.readByteString());
      long epoch = r.readInt();
      out.put(poolIdHex, new LedgerState.LeiosKeyState(pubKey, pop, epoch));
    }
    return out;
  }

  private static Optional<LedgerState.Snapshot.Snapshots> readSnapshots(
      CborReader r, Map<Credential, Credential> in) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    requireArray(r, 4, "stake snapshots");
    StakeSnapshot mark = readStakeSnapshot(r, in);
    StakeSnapshot set = readStakeSnapshot(r, in);
    StakeSnapshot go = readStakeSnapshot(r, in);
    long currentEpoch = r.readUInt();
    return Optional.of(new LedgerState.Snapshot.Snapshots(mark, set, go, currentEpoch));
  }

  /**
   * One stake snapshot, <b>self-describing</b> in its own element count, the same way a
   * pool-parameters entry has been since v4:
   *
   * <ul>
   *   <li>2 — v2: {@code [stake, delegations]}, no frozen pool set;
   *   <li>3 — v3-v6 (WP12): {@code + poolVrfs/null};
   *   <li>4 — v7 (L-PPFREEZE): {@code + poolParams/null}.
   * </ul>
   *
   * <p>Reading the declared arity rather than deriving it from the top-level version is safe here
   * and is NOT the laxity the top-level version/arity pairing guards against: a definite-length
   * nested array is self-delimiting, so a count that does not match the version cannot misalign the
   * fields after it — whereas a wrong TOP-LEVEL arity would silently shift every payload field.
   * What an absent element means is fixed by its position, not by who wrote it: no frozen pool set,
   * or no frozen parameters, each falling back to the live map as it always did.
   */
  private static StakeSnapshot readStakeSnapshot(CborReader r, Map<Credential, Credential> in) {
    long fields = r.readArrayHeader();
    if (fields < 2 || fields > 4) {
      throw new IllegalStateException("stake snapshot has " + fields + " fields, expected 2-4");
    }
    Map<Credential, Long> stake = readStakeMap(r, in);
    Map<Credential, byte[]> delegations = readCredBytesMap(r, in);
    Map<String, byte[]> poolVrfs = fields >= 3 && !readNullIfPresent(r) ? readStrBytesMap(r) : null;
    Map<String, PoolParameters> poolParams =
        fields >= 4 && !readNullIfPresent(r) ? readPoolParamsMap(r) : null;
    return new StakeSnapshot(stake, delegations, poolVrfs, poolParams);
  }

  /** The pots entry: the pots, and the frozen fee snapshot a v8 writer carries beside them. */
  private record PotsEntry(Optional<Pots> pots, OptionalLong feeSnapshot) {}

  /**
   * Self-describing in its element count, not gated on the version word: 3 elements carry no frozen
   * fee snapshot (every pre-v8 writer), 4 carry it. The same discipline as {@link
   * #readStakeSnapshot}.
   */
  private static PotsEntry readOptionalPots(CborReader r) {
    if (readNullIfPresent(r)) {
      return new PotsEntry(Optional.empty(), OptionalLong.empty());
    }
    long fields = r.readArrayHeader();
    if (fields != 3 && fields != 4) {
      throw new IllegalStateException("pots has " + fields + " fields, expected 3 or 4");
    }
    Pots pots = new Pots(r.readUInt(), r.readUInt(), r.readUInt());
    OptionalLong feeSnapshot = fields == 4 ? OptionalLong.of(r.readUInt()) : OptionalLong.empty();
    return new PotsEntry(Optional.of(pots), feeSnapshot);
  }

  /**
   * Read the reward-params entry; {@code staged} is non-null only for a v8+ stream, which alone may
   * carry elements past the base five — a pre-v8 stream claiming one is malformed. LED18-1/EP10:
   * the optional elements are told apart by shape — a two-entry array is the current leverage
   * ratio, a three-entry array the major-12 reward floors, a map (last) the staged map — so an
   * unleveled, unfloored v8 stream keeps its exact old shape.
   */
  private static Optional<RewardParams> readOptionalRewardParams(
      CborReader r, Map<Long, RewardParams> staged) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    long n = r.readArrayHeader();
    if (staged == null) {
      if (n != 5) {
        throw new IllegalStateException("reward params: expected 5 elements, got " + n);
      }
    } else if (n < 5 || n > 8) {
      throw new IllegalStateException("reward params: expected 5 to 8 elements, got " + n);
    }
    RewardParams current = readRewardParamFields(r);
    long rest = n - 5;
    // LED18-1/EP10: the optional leverage and floors come first, each an array; the staged map, a
    // map, comes last.
    int tail = 0;
    while (rest > 0 && r.peekMajorType() == 4) {
      if (tail == 2) {
        throw new IllegalStateException("reward params: more than two optional elements");
      }
      current = readOptionalTailElement(r, current);
      tail++;
      rest--;
    }
    if (rest == 1) {
      readStagedRewardParamsMap(r, staged);
    } else if (rest != 0) {
      throw new IllegalStateException("reward params: " + rest + " unexpected trailing elements");
    }
    return Optional.of(current);
  }

  /**
   * LED18-1/EP10: one optional element after the base five — a two-entry array is the leverage
   * ratio, a three-entry array {@code [minPoolCost, num, den]} the major-12 reward floors. The
   * leverage precedes the floors and each appears at most once.
   */
  private static RewardParams readOptionalTailElement(CborReader r, RewardParams p) {
    long len = r.readArrayHeader();
    if (len == 2) {
      if (p.maxPledgeLeverage() != null || p.hasRewardFloors()) {
        throw new IllegalStateException("reward params: leverage repeated or after the floors");
      }
      Ratio leverage = new Ratio(r.readBigInteger(), r.readBigInteger());
      return new RewardParams(p.rho(), p.tau(), p.a0(), p.nOpt(), p.d(), leverage);
    }
    if (len == 3) {
      if (p.hasRewardFloors()) {
        throw new IllegalStateException("reward params: reward floors repeated");
      }
      long minPoolCost = r.readUInt();
      return p.withRewardFloors(minPoolCost, new Ratio(r.readBigInteger(), r.readBigInteger()));
    }
    throw new IllegalStateException("reward params: optional element of " + len + " entries");
  }

  /**
   * LED18-1: read the staged reward-params map; each entry carries its own optional leverage ratio
   * and (EP10) its own optional reward floors.
   */
  private static void readStagedRewardParamsMap(CborReader r, Map<Long, RewardParams> staged) {
    long m = requireMap(r, "staged reward params");
    for (long i = 0; i < m; i++) {
      long epoch = r.readUInt();
      long entryLen = r.readArrayHeader();
      if (entryLen < 5 || entryLen > 7) {
        throw new IllegalStateException(
            "staged reward params entry: expected 5 to 7 elements, got " + entryLen);
      }
      RewardParams entry = readRewardParamFields(r);
      for (long t = 5; t < entryLen; t++) {
        entry = readOptionalTailElement(r, entry);
      }
      staged.put(epoch, entry);
    }
  }

  private static RewardParams readRewardParamFields(CborReader r) {
    Ratio rho = readRatio(r);
    Ratio tau = readRatio(r);
    Ratio a0 = readRatio(r);
    long nOpt = r.readUInt();
    Ratio d = readRatio(r);
    return new RewardParams(rho, tau, a0, nOpt, d);
  }

  private static Ratio readRatio(CborReader r) {
    requireArray(r, 2, "ratio");
    return new Ratio(r.readBigInteger(), r.readBigInteger());
  }

  private static Map<String, PoolParameters> readPoolParamsMap(CborReader r) {
    long n = requireMap(r, "pool params map");
    Map<String, PoolParameters> out = new HashMap<>((int) Math.min(Math.max(16L, n * 2L), 65_536L));
    for (long i = 0; i < n; i++) {
      String key = r.readTextString();
      out.put(key, readPoolParameters(r));
    }
    return out;
  }

  private static PoolParameters readPoolParameters(CborReader r) {
    // 8 without the optional w30 leios_key, 9 with it — the arity is the discriminant, so v2/v3
    // checkpoints (always 8) decode unchanged.
    long arity = r.readArrayHeader();
    if (arity != 8 && arity != 9) {
      throw new IllegalStateException("pool parameters expected 8 or 9 entries but found " + arity);
    }
    long pledge = r.readUInt();
    long cost = r.readUInt();
    Ratio margin = readRatio(r);
    Credential rewardAccount = readCredential(r);
    List<Credential> owners = new ArrayList<>();
    long nOwners = requireArrayNonNeg(r, "pool owners");
    for (long i = 0; i < nOwners; i++) {
      owners.add(readCredential(r));
    }
    List<Relay> relays = new ArrayList<>();
    long nRelays = requireArrayNonNeg(r, "pool relays");
    for (long i = 0; i < nRelays; i++) {
      relays.add(readRelay(r));
    }
    Optional<byte[]> rawRelays = readOptionalBytes(r);
    Optional<byte[]> rawMetadata = readOptionalBytes(r);
    Optional<byte[]> rawLeiosKey = arity == 9 ? Optional.of(readBytes(r)) : Optional.empty();
    return new PoolParameters(
        pledge, cost, margin, rewardAccount, owners, relays, rawRelays, rawMetadata, rawLeiosKey);
  }

  private static Relay readRelay(CborReader r) {
    long len = requireArrayNonNeg(r, "relay");
    long tag = r.readUInt();
    if (tag < 0 || tag > 2) {
      throw new IllegalStateException("unknown relay tag: " + tag);
    }
    // T110: the array must hold every field the tag reads — a short array would otherwise read
    // past the relay into surrounding checkpoint bytes.
    if ((tag == 0 || tag == 1) && len < 3) {
      throw new IllegalStateException("relay array too short: " + len);
    }
    if (tag == 2 && len < 2) {
      throw new IllegalStateException("relay array too short: " + len);
    }
    int consumed = 1;
    Relay relay;
    switch ((int) tag) {
      case 0 -> {
        byte[] ip = readBytes(r);
        int port = readRelayPort(r);
        consumed += 2;
        relay = new Relay.Address(ip, port);
      }
      case 1 -> {
        String dns = r.readTextString();
        int port = readRelayPort(r);
        consumed += 2;
        relay = new Relay.Host(dns, port);
      }
      case 2 -> {
        String dns = r.readTextString();
        consumed += 1;
        relay = new Relay.Srv(dns);
      }
      default -> throw new IllegalStateException("unknown relay tag: " + tag);
    }
    for (long i = consumed; i < len; i++) {
      r.skipValue();
    }
    return relay;
  }

  /**
   * T110: a relay {@code port} is genuinely {@code uint .size 2} — cardano-ledger's {@code Port} is
   * a {@code Word16}. A wider value crashes {@code PeerSelectionStage} at boot with {@code
   * IllegalArgumentException("port out of word16 range [0, 65535]")}, so the checkpoint refuses it
   * here instead of decoding a snapshot that can never start.
   */
  private static int readRelayPort(CborReader r) {
    long rawPort = r.readUInt();
    if (rawPort < 0 || rawPort > 0xFFFFL) {
      throw new IllegalArgumentException("relay port out of word16 range [0, 65535]: " + rawPort);
    }
    return (int) rawPort;
  }

  public static Credential readCredential(CborReader r) {
    requireArray(r, 2, "credential");
    boolean isScript = r.readBool();
    return new Credential(isScript, readBytes(r));
  }

  private static Map<Governance.GovActionId, LedgerState.ProposalDeposit> readProposalDeposits(
      CborReader r) {
    long n = requireMap(r, "proposal deposits map");
    Map<Governance.GovActionId, LedgerState.ProposalDeposit> out =
        new HashMap<>((int) Math.min(Math.max(16L, n * 2L), 65_536L));
    for (long i = 0; i < n; i++) {
      Governance.GovActionId id = readGovActionId(r);
      requireArray(r, 3, "proposal deposit");
      long deposit = r.readUInt();
      Credential returnCredential = readCredential(r);
      long expiresAfter = r.readUInt();
      out.put(id, new LedgerState.ProposalDeposit(deposit, returnCredential, expiresAfter));
    }
    return out;
  }

  public static Governance.GovActionId readGovActionId(CborReader r) {
    requireArray(r, 2, "gov action id");
    byte[] txId = readBytes(r);
    if (txId.length != 32) {
      throw new IllegalArgumentException("gov action txId must be 32 bytes, got " + txId.length);
    }
    long rawIx = r.readUInt();
    if (rawIx < 0 || rawIx > 0xFFFFL) {
      throw new IllegalArgumentException(
          "gov action index out of Word16 range: " + Long.toUnsignedString(rawIx));
    }
    return new Governance.GovActionId(txId, (int) rawIx);
  }

  /** A credential read from the stream, as the one instance shared by every map of this decode. */
  private static Credential readInterned(CborReader r, Map<Credential, Credential> in) {
    Credential c = readCredential(r);
    Credential seen = in.putIfAbsent(c, c);
    return seen != null ? seen : c;
  }

  private static Map<Credential, Long> readCredLongMap(CborReader r, Map<Credential, Credential> in) {
    long n = requireMap(r, "credential->long map");
    Map<Credential, Long> out = new HashMap<>((int) Math.min(Math.max(16L, n * 2L), 65_536L));
    for (long i = 0; i < n; i++) {
      Credential c = readInterned(r, in);
      out.put(c, r.readUInt());
    }
    return out;
  }

  /** A stake snapshot's credential→stake map, read straight into primitive arrays (no boxes). */
  private static Map<Credential, Long> readStakeMap(CborReader r, Map<Credential, Credential> in) {
    long n = requireMap(r, "credential->long map");
    CredentialLongMap out = new CredentialLongMap((int) Math.min(n, 4_194_304L));
    for (long i = 0; i < n; i++) {
      Credential c = readInterned(r, in);
      out.put(c, r.readUInt());
    }
    return out.asMapView();
  }

  private static Map<Credential, byte[]> readCredBytesMap(
      CborReader r, Map<Credential, Credential> in) {
    long n = requireMap(r, "credential->bytes map");
    Map<Credential, byte[]> out = new HashMap<>((int) Math.min(Math.max(16L, n * 2L), 65_536L));
    for (long i = 0; i < n; i++) {
      Credential c = readInterned(r, in);
      out.put(c, readBytes(r));
    }
    return out;
  }

  private static Set<Credential> readCredSet(CborReader r, Map<Credential, Credential> in) {
    long n = requireArrayNonNeg(r, "credential set");
    Set<Credential> out = new HashSet<>((int) Math.min(Math.max(16L, n * 2L), 65_536L));
    for (long i = 0; i < n; i++) {
      out.add(readInterned(r, in));
    }
    return out;
  }

  private static Map<String, Long> readStrLongMap(CborReader r) {
    long n = requireMap(r, "string->long map");
    Map<String, Long> out = new HashMap<>((int) Math.min(Math.max(16L, n * 2L), 65_536L));
    for (long i = 0; i < n; i++) {
      String key = r.readTextString();
      out.put(key, r.readUInt());
    }
    return out;
  }

  private static Map<String, byte[]> readStrBytesMap(CborReader r) {
    long n = requireMap(r, "string->bytes map");
    Map<String, byte[]> out = new HashMap<>((int) Math.min(Math.max(16L, n * 2L), 65_536L));
    for (long i = 0; i < n; i++) {
      String key = r.readTextString();
      out.put(key, readBytes(r));
    }
    return out;
  }

  private static Optional<byte[]> readOptionalBytes(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    return Optional.of(readBytes(r));
  }

  public static byte[] readBytes(CborReader r) {
    return CborSegments.bytes(r.readByteString());
  }

  public static boolean readNullIfPresent(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return true;
    }
    return false;
  }

  public static long requireArray(CborReader r, long expected, String what) {
    long n = r.readArrayHeader();
    if (n != expected) {
      throw new IllegalStateException(what + " expected " + expected + " entries but found " + n);
    }
    return n;
  }

  public static long requireArrayNonNeg(CborReader r, String what) {
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new IllegalStateException(what + " must be definite-length");
    }
    return n;
  }

  public static long requireMap(CborReader r, String what) {
    long n = r.readMapHeader();
    if (n < 0) {
      throw new IllegalStateException(what + " must be definite-length");
    }
    return n;
  }

  private static void requireConsumed(CborReader r) {
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing data after ledger checkpoint");
    }
  }
}
