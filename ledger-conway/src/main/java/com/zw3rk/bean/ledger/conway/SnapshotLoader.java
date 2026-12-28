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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.StrictCborReader;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Reads a Cardano ledger-state snapshot (the UTxO-HD {@code state} file: v1/v2 {@code [ver,
 * [ledgerState, headerState]]}, v3 {@code [3, [ledgerState, headerState, third]]}) and extracts
 * the Conway protocol parameters. The path is navigated with a generic
 * CBOR skip — large interior structures (the certificate state, governance proposals, the DRep
 * pulser) are length-skipped, not interpreted. See lode/research/ledger/snapshot-format.md.
 *
 * <p>Walk (released Conway, UTxO-HD):
 *
 * <pre>
 *   state[1] -&gt; ledgerState (telescope) -&gt; last arm (Conway current era)
 *            -&gt; [bound, [2, shelleyLedgerState]] (v1/v2) or [bound, shelleyLedgerState] (v3)
 *   shelleyLedgerState[1] -&gt; NewEpochState[3] -&gt; EpochState[1]
 *            -&gt; LedgerState[1] -&gt; UTxOState[3] -&gt; ConwayGovState[3] -&gt; PParams[0,1]
 * </pre>
 */
public final class SnapshotLoader {

  private static final System.Logger LOG = System.getLogger(SnapshotLoader.class.getName());

  /**
   * Conway's index in the HFC {@code ns8} telescope (Byron 0 … Conway 6). Kept local because {@code
   * ledger-conway} does not depend on {@code network-protocols}, where the {@code Era}
   * wire-identity registry (M7.0) lives; the value is the same as {@code
   * Era.CONWAY.telescopeIndex()}.
   */
  private static final long CONWAY_ERA_INDEX = 6;

  private SnapshotLoader() {}

  /**
   * Navigate the {@code ledgerState} telescope's Conway arm down to the {@code NewEpochState},
   * leaving the reader positioned to read its array. The shared prefix for every ledger-state field
   * (PParams, stake distribution, …). Returns {@code true} for snapshot encoding v3, whose {@code
   * NewEpochState} carries an extra leading slot field: every NES-relative index shifts by one
   * (epoch at 1, EpochState at 4, nesPd at 6).
   */
  private static boolean walkToNewEpochState(CborReader r) {
    r.readArrayHeader(); // [snapshotVersion, payload]
    long snapshotVersion = r.readUInt(); // snapshot encoding version (1/2, or 3 on node 12.0.0)
    long payloadFields = r.readArrayHeader(); // v1/v2: [ledger, header]; v3 adds a third element
    if (payloadFields < 1) {
      throw new CborException("snapshot payload without ledgerState: " + payloadFields);
    }

    // ledgerState is a HardForkState telescope; the current era (Conway) is its
    // last arm.
    long arms = r.readArrayHeader();
    for (long i = 0; i < arms - 1; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // current era = [bound, versionedState]
    r.skipValue(); // bound
    enterShelleyLedgerState(r, snapshotVersion); // -> NewEpochState (skip the ledger tip)
    return snapshotVersion >= 3;
  }

  /**
   * Enter {@code shelleyLedgerState}, leaving the reader positioned at {@code NewEpochState}.
   * Encoding v1/v2 wraps it as {@code [2, shelleyLedgerState]}; encoding v3 (cardano-node 12.0.0)
   * carries it bare as {@code [tip, newEpochState, transition]} with no wrapper.
   */
  private static void enterShelleyLedgerState(CborReader r, long snapshotVersion) {
    if (snapshotVersion < 3) {
      r.readArrayHeader(); // versionedState = [2, shelleyLedgerState]
      r.readUInt(); // shelley encoding version (2)
    }
    enterAndSkipTo(r, 1); // shelleyLedgerState -> NewEpochState (skip the ledger tip)
  }

  /** Enter {@code NewEpochState} and skip to its {@code EpochState} (index 3, or 4 in v3). */
  private static void enterEpochState(CborReader r, boolean v3) {
    enterAndSkipTo(r, v3 ? 4 : 3);
  }

  /**
   * Enter a stored stake {@code SnapShot} (ssStakeMark = 0, ssStakeSet = 1, ssStakeGo = 2): walk
   * NewEpochState -&gt; EpochState -&gt; Snapshots[snapshotIndex] and read that SnapShot's array
   * header, leaving the reader at its first field. Shared by {@link #loadStakeSnapshot} and {@link
   * #loadPoolParameters} (which then read field 0 / field 1).
   */
  private static void walkToSnapshot(CborReader r, int snapshotIndex) {
    boolean v3 = walkToNewEpochState(r);
    r.readArrayHeader(); // NewEpochState
    if (v3) r.skipValue(); // v3 NES[0] = slot (epoch/nES indices shift by one)
    r.skipValue(); // nesEL
    r.skipValue(); // nesBprev
    r.skipValue(); // nesBcur
    r.readArrayHeader(); // EpochState
    r.skipValue(); // AccountState
    r.skipValue(); // LedgerState
    r.readArrayHeader(); // Snapshots = [mark, set, go, fee]
    for (int i = 0; i < snapshotIndex; i++) {
      r.skipValue(); // skip the snapshots before the chosen one
    }
    enterSnapshot(r); // the chosen SnapShot, bare or Mark/Set/Go-wrapped
  }

  /**
   * Enter the chosen stake {@code SnapShot}, leaving the reader at its first field (SNAP30-1). A
   * bare {@code SnapShot} is the 2-field {@code [stakeAndDelegation, poolParams]} the UTxO-HD
   * snapshot file carries (verified bit-exact against real Preview snapshots). Pinned
   * cardano-ledger ({@code 505fa722} {@code State/SnapShots.hs:414-536, 576-583}) additionally
   * wraps them: {@code MarkSnapShot = [SnapShot, epochNo, committeeSize, maxKeyAge]} (arity 4),
   * {@code SetSnapShot = [SnapShot, leiosCommittee]} (arity 2), {@code GoSnapShot = [SnapShot]}
   * (arity 1). The discriminator is the wrapper arity plus the first element's major type: a nested
   * {@code SnapShot} is a CBOR array (major 4), while a bare {@code SnapShot}'s element 0 is the
   * combined stake+delegation map (major 5).
   */
  static void enterSnapshot(CborReader r) {
    long n = r.readArrayHeader();
    if (n == 1 || n == 4) {
      // GoSnapShot = [SnapShot], MarkSnapShot = [SnapShot, epochNo, committeeSize, maxKeyAge].
      r.readArrayHeader(); // the nested SnapShot = [stakeAndDelegation, poolParams]
      return;
    }
    if (n == 2 && r.peekMajorType() == 4) {
      // SetSnapShot = [SnapShot, leiosCommittee]: element 0 is the nested SnapShot array.
      r.readArrayHeader(); // the nested SnapShot
    }
    // Else a bare SnapShot = [stakeAndDelegation, poolParams] — already at field 0.
  }

  /** Position the reader at the Conway {@code PParams} array within the snapshot {@code state}. */
  private static void walkToPParams(CborReader r) {
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState  -> EpochState (skip epoch + block counts)
    enterAndSkipTo(r, 1); // EpochState     -> LedgerState (skip account state)
    enterAndSkipTo(r, 1); // LedgerState    -> UTxOState (skip the certificate state)
    enterAndSkipTo(r, 3); // UTxOState      -> ConwayGovState (skip utxo/deposited/fees)
    enterAndSkipTo(r, 3); // ConwayGovState -> PParams (skip proposals/committee/constitution)
  }

  /**
   * The raw CBOR of the Conway {@code PParams} array, verbatim — for re-serving over N2C {@code
   * GetCurrentPParams} byte-for-byte (the snapshot's pparams are exactly the form a client
   * expects). {@link #loadProtocolParams} decodes the subset we validate with; this keeps the whole
   * item.
   */
  public static byte[] rawProtocolParams(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    walkToPParams(r);
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }

  /**
   * The raw CBOR of the Conway {@code ConwayGovState} array (UTxOState[3]) — the snapshot's
   * governance state: {@code [proposals, committee, constitution, curPParams, prevPParams,
   * futurePParams, dRepPulsingState]}. Used to seed the live governance/enactment engine (the
   * tabled proposals, committee, and prev-action chain that predate the bootstrap snapshot).
   */
  public static byte[] rawConwayGovState(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState -> EpochState
    enterAndSkipTo(r, 1); // EpochState     -> LedgerState
    enterAndSkipTo(r, 1); // LedgerState    -> UTxOState
    enterAndSkipTo(r, 3); // UTxOState       -> ConwayGovState (positioned at it)
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }

  /**
   * The raw CBOR of the Conway {@code VState} — {@code CertState} index 0 ({@code CertState =
   * [VState, PState, DState]}, {@code LedgerState[0]}). Carries the registered DReps and, in {@code
   * vsCommitteeState}, the constitutional-committee cold→hot credential authorisations ({@link
   * SnapshotGovStateLoader#decodeCommitteeAuthorizations}). Navigated with the same sequential walk
   * as {@link #loadAccounts}.
   */
  public static byte[] rawVState(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState -> EpochState
    enterAndSkipTo(r, 1); // EpochState    -> LedgerState
    r.readArrayHeader(); // LedgerState = [CertState, UTxOState]
    r.readArrayHeader(); // CertState   = [VState, PState, DState]
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // VState (index 0)
  }

  /**
   * The raw CBOR of the snapshot's {@code esNonMyopic} ({@code EpochState} index 3 = {@code
   * [likelihoods, rewardPot]}): the seed of the live NonMyopic fold ({@link NonMyopicFold}) via
   * {@link NonMyopicLikelihoods#decodeItem}. {@code EpochState = [acnt, ls, ss, nm]}
   * (cardano-ledger {@code a8202cd7f3} {@code Shelley/LedgerState/Types.hs}, {@code EpochState}
   * record order).
   */
  public static byte[] rawEsNonMyopic(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState -> EpochState (skip nesEL/nesBprev/nesBcur)
    // EpochState is [acnt, ls, ss, nm] in every Shelley-derived era: a short array is a
    // malformed snapshot, and skipping blindly would return a neighbour's bytes (the next
    // NewEpochState field) as the seed — refuse instead.
    if (r.readArrayHeader() != 4) {
      throw new CborException("EpochState without esNonMyopic");
    }
    r.skipValue(); // acnt
    r.skipValue(); // ls
    r.skipValue(); // ss
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // esNonMyopic (index 3)
  }

  /**
   * The snapshot's {@code esNonMyopic} when it carries one: empty for a 3-field {@code EpochState}
   * (synthetic boot fixtures stop at {@code ss}; their folds stay unseeded and tag 8 refuses).
   * A present-but-undecodable arm still fails in {@link NonMyopicLikelihoods#decodeItem}, never
   * silently.
   */
  public static java.util.Optional<byte[]> rawEsNonMyopicIfPresent(byte[] stateBytes) {
    CborReader probe = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(probe);
    enterEpochState(probe, v3); // NewEpochState -> EpochState
    if (probe.readArrayHeader() != 4) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(rawEsNonMyopic(stateBytes));
  }

  /**
   * The epoch the snapshot is in ({@code nesEL}, NewEpochState index 0) — the bootstrap epoch.
   * Anchors the epoch-boundary detector that drives governance enactment (and lets it self-check
   * its slot→epoch arithmetic against the snapshot's chain point).
   */
  public static long loadEpoch(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    r.readArrayHeader(); // NewEpochState
    if (v3) r.skipValue(); // v3 NES[0] = slot (epoch/nES indices shift by one)
    return r.readUInt(); // nesEL
  }

  /**
   * The {@code committee_min_size} protocol parameter (Conway PParams positional array index 24) —
   * the minimum number of <em>active</em> committee members for the committee to be able to act
   * (governance "health"). Defaults to 0 for a pre-Conway-fee snapshot whose array stops short.
   *
   * <p>P32: the value is a {@code Word16} ({@code cppCommitteeMinSize}, cardano-ledger {@code
   * a8202cd7f3} {@code Conway/PParams.hs:696}), which {@code DecCBOR (PParams era)} reads with
   * {@code decodeWord16} ({@code Core/PParams.hs:210-217}, {@code
   * Binary/Decoding/Decoder.hs:1664}), so a parameter array with a larger one is no Conway state.
   * Its callers compare the result signed against a member count, where a uint at or above 2^63
   * reads negative and is met by every committee; it is refused here instead.
   *
   * @throws IllegalArgumentException when index 24 is past the {@code Word16} range
   */
  public static long loadCommitteeMinSize(byte[] pparamsArray) {
    // AD92: an indefinite PParams header (-1) carries no count; count it (ZD135 idiom) rather
    // than reading it as a short array and returning 0 (which passes the health gate vacuously).
    MemorySegment raw = new CborReader(MemorySegment.ofArray(pparamsArray)).readRawItem();
    CborReader r = new CborReader(raw);
    r.readArrayHeader();
    if (pparamsElementCount(raw) <= 24) {
      return 0;
    }
    for (int i = 0; i < 24; i++) {
      r.skipValue();
    }
    long minSize = r.readUInt(); // idx 24: committeeMinSize
    if (minSize < 0 || minSize > MAX_WORD16) {
      throw new IllegalArgumentException(
          "committeeMinSize " + Long.toUnsignedString(minSize) + " is not a Word16");
    }
    return minSize;
  }

  /** AD92/AD93: element count of a PParams array item, definite or indefinite (ZD135 idiom). */
  private static long pparamsElementCount(MemorySegment raw) {
    CborReader c = new CborReader(raw);
    long n = c.readArrayHeader();
    if (n >= 0) {
      return n;
    }
    n = 0;
    while (!c.tryReadBreak()) {
      c.skipValue();
      n++;
    }
    return n;
  }

  /** The largest {@code Word16}. */
  private static final long MAX_WORD16 = 0xFFFFL;

  /**
   * The Leios governed parameters (update keys 40-48) as the served array holds them, in the
   * array's own units. {@code quorum} is the {@code UnitInterval}; the execution units are the two
   * fields of {@code maxEndorserBlockExecutionUnits}.
   */
  public record LeiosArrayParams(
      long announcementPeriodMs,
      long votePeriodMs,
      long diffusionPeriodMs,
      long committeeSize,
      Ratio quorumThreshold,
      long maxEndorserBlockReferencesSize,
      long maxEndorserBlockTxsSize,
      long maxEndorserBlockExecutionUnitsMemory,
      long maxEndorserBlockExecutionUnitsSteps,
      long maxRefScriptSizePerEndorserBlock) {}

  /**
   * PARAM-RESTORE: the raw {@code PParams} array of the previous epoch ({@code cgsPrevPParams},
   * {@code ConwayGovState} field 4), or empty when the state has none (a short {@code
   * ConwayGovState}, or a null there). Its Leios keys answer for the epochs before the snapshot's.
   */
  public static Optional<byte[]> rawPreviousProtocolParams(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState  -> EpochState
    enterAndSkipTo(r, 1); // EpochState     -> LedgerState
    enterAndSkipTo(r, 1); // LedgerState    -> UTxOState
    enterAndSkipTo(r, 3); // UTxOState      -> ConwayGovState
    long govFields = r.readArrayHeader();
    if (govFields >= 0 && govFields <= 4) {
      return Optional.empty();
    }
    for (int i = 0; i < 3; i++) {
      if (govFields < 0 && r.tryReadBreak()) {
        return Optional.empty();
      }
      r.skipValue(); // proposals, committee, constitution
    }
    r.skipValue(); // cgsCurPParams (field 3)
    if ((govFields < 0 && r.tryReadBreak()) || r.peekMajorType() == 7) {
      return Optional.empty();
    }
    return Optional.of(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  /** The first array index of the Leios keys: update key 40 sits at index 37 (key - 3). */
  private static final int LEIOS_FIRST_INDEX = 37;

  /** The Leios keys end at index 45 (update key 48), so a carrying array has 46 entries or more. */
  private static final int LEIOS_ARRAY_LENGTH = 46;

  /**
   * PARAM-RESTORE: the Leios parameters of a served {@code PParams} array: update keys 40-48 at
   * indices 37-45 (an update key {@code k >= 34} is at index {@code k - 3}; {@code
   * Enact.arrayIndexForUpdateKey}). Empty when the array is too short to carry them (a
   * Conway-length array of 31 entries, or a Dijkstra array that stops before key 48): the
   * parameters were not governed in that state, and the caller keeps the genesis file's values.
   *
   * @throws RuntimeException when the array is long enough but an entry is not the type its key has
   *     (a corrupt array must not become a silent genesis fallback)
   */
  public static Optional<LeiosArrayParams> leiosParamsOf(byte[] pparamsArray) {
    CborReader r = new CborReader(MemorySegment.ofArray(pparamsArray));
    long fieldCount = r.readArrayHeader();
    if (fieldCount >= 0 && fieldCount < LEIOS_ARRAY_LENGTH) {
      return Optional.empty();
    }
    for (int i = 0; i < LEIOS_FIRST_INDEX; i++) {
      r.skipValue();
    }
    long announce = r.readUInt(); // 37 key 40 leiosAnnouncementPeriod
    long vote = r.readUInt(); // 38 key 41 leiosVotePeriod
    long diffusion = r.readUInt(); // 39 key 42 leiosDiffusionPeriod
    long committee = r.readUInt(); // 40 key 43 leiosCommitteeSize
    Ratio quorum = readBoundedRatio(r); // 41 key 44 leiosQuorumStakeThreshold
    long refs = r.readUInt(); // 42 key 45 maxEndorserBlockReferencesSize
    long txs = r.readUInt(); // 43 key 46 maxEndorserBlockTxsSize
    if (r.readArrayHeader() != 2) { // 44 key 47 maxEndorserBlockExecutionUnits = [mem, steps]
      throw new IllegalStateException("maxEndorserBlockExecutionUnits must be [mem, steps]");
    }
    long mem = r.readUInt();
    long steps = r.readUInt();
    long refScripts = r.readUInt(); // 45 key 48 maxRefScriptSizePerEndorserBlock
    return Optional.of(
        new LeiosArrayParams(
            announce, vote, diffusion, committee, quorum, refs, txs, mem, steps, refScripts));
  }

  /**
   * The {@code govActionLifetime} protocol parameter (Conway PParams positional array index 26) —
   * the number of epochs a tabled governance action stays active before it expires (and its deposit
   * is returned). #158: {@code LedgerState} uses it to schedule the deposit return of a proposal
   * tabled by the followed chain. Defaults to a conservative 30 for an array that stops short (a
   * minimal/test pparams), matching the genesis-replay loader.
   */
  public static long loadGovActionLifetime(byte[] pparamsArray) {
    // AD93: count an indefinite PParams header (ZD135 idiom) instead of defaulting to 30.
    MemorySegment raw = new CborReader(MemorySegment.ofArray(pparamsArray)).readRawItem();
    CborReader r = new CborReader(raw);
    r.readArrayHeader();
    if (pparamsElementCount(raw) <= 26) {
      return 30L;
    }
    for (int i = 0; i < 26; i++) {
      r.skipValue();
    }
    return r.readUInt(); // idx 26: govActionLifetime
  }

  /** Extract the Conway protocol parameters from the snapshot {@code state} bytes. */
  public static ProtocolParams loadProtocolParams(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    walkToPParams(r);
    return decodePParamsArray(r);
  }

  /**
   * Decode a {@link ProtocolParams} from a raw Conway PParams positional-array CBOR — the form the
   * governance enactor produces ({@code RatifyLoop.Outcome.pparams()} / {@link #rawProtocolParams})
   * and that is applied to the served and validation pparams when a {@code ParameterChange} is
   * enacted. Shares the array decode with {@link #loadProtocolParams} (which first walks the
   * snapshot state to the array). This is what keeps {@code govActionDeposit} (and every other
   * validated pparam) live across a governance change rather than frozen at the snapshot's value.
   */
  public static ProtocolParams protocolParamsFromArray(byte[] pparamsArrayCbor) {
    return decodePParamsArray(new CborReader(MemorySegment.ofArray(pparamsArrayCbor)));
  }

  private static ProtocolParams decodePParamsArray(CborReader outer) {
    // ZD135: the positional gates below (`fieldCount > 30`, ...) need the element count, and an
    // indefinite header carries none (readArrayHeader returns -1), which silently decoded as a
    // 15-entry array with no caps or cost models. Upstream decodes the list with
    // decodeListLenOrIndef (cardano-ledger 9df9f98c, Binary/Decoding/Decoder.hs:691-699), so an
    // indefinite PParams is legal: take the item whole and count its elements.
    MemorySegment raw = outer.readRawItem();
    CborReader r = new CborReader(raw);
    long fieldCount = r.readArrayHeader(); // PParams positional array
    if (fieldCount < 0) {
      CborReader counter = new CborReader(raw);
      counter.readArrayHeader();
      fieldCount = 0;
      while (!counter.tryReadBreak()) {
        counter.skipValue();
        fieldCount++;
      }
    }
    long minFeeA = r.readUInt(); // idx 0
    long minFeeB = r.readUInt(); // idx 1
    long maxBlockBodySize = r.readUInt(); // 2 maxBlockBodySize
    long maxTxSize = r.readUInt(); // 3
    long maxBlockHeaderSize = r.readUInt(); // 4 maxBlockHeaderSize (HDR27-1: no longer skipped)
    long keyDeposit = r.readUInt(); // 5
    long poolDeposit = r.readUInt(); // 6
    // L-PRET: idx 7 is EMax — the POOL rule's retirement horizon (cardano-ledger ppEMaxL). It was
    // skipped with the rest of 7..13, which left bean with no bound to check a pool_retirement
    // certificate's declared epoch against. NOT idx 8, which is nOpt (see loadRewardParams).
    long eMax = r.readUInt(); // 7 EMax
    for (int i = 8; i <= 12; i++) {
      r.skipValue(); // 8 nOpt .. 12 protocolVersion
    }
    // NDC-4 POOL: idx 13 is minPoolCost (Conway positional; update key 16 -> slot 13,
    // Enact.arrayIndexForUpdateKey). StakePoolCostTooLowPOOL compares a pool registration's cost to
    // it (cardano-ledger a8202cd7f3 Shelley/Rules/Pool.hs:252-261). A coin is an unsigned integer;
    // anything else at this slot is not a Conway array's minPoolCost (a pre-Babbage layout carries
    // a different field here), so it is skipped and the rule stays unset rather than failing the
    // decode of every other parameter.
    long minPoolCost = ProtocolParams.MIN_POOL_COST_UNSET;
    if (r.peekMajorType() == 0) {
      minPoolCost = r.readUInt(); // 13 minPoolCost
    } else {
      r.skipValue();
    }
    long coinsPerUtxoByte = r.readUInt(); // 14 coinsPerUTxOByte (CoinPerByte)
    // The TX-8 limits sit between coinsPerUTxOByte (14) and the last Conway field (30
    // minFeeRefScriptCostPerByte): 17 maxTxExUnits, 19 maxValSize, 20 collateralPercentage, 21
    // maxCollateralInputs (positional order — verified consistent with the validated 14/20/30
    // indices, distinct from the sparse protocol_param_update map keys). Older (pre-Conway-fee)
    // snapshots stop before idx 30 — default everything past 14 to zero (no check).
    long collateralPercentage = 0;
    long maxValSize = 0;
    long maxCollateralInputs = 0;
    long maxTxExUnitsMem = 0;
    long maxTxExUnitsSteps = 0;
    long maxBlockExUnitsMem = 0;
    long maxBlockExUnitsSteps = 0;
    long govActionDeposit = 0;
    long drepDeposit = 0; // AR4-01: served pparams index 28
    Ratio refScriptCostPerByte = Ratio.ZERO;
    Ratio priceMem = Ratio.ZERO;
    Ratio priceSteps = Ratio.ZERO;
    CostModels costModels = CostModels.EMPTY;
    if (fieldCount > 30) {
      costModels = CostModels.decode(r); // 15 costModels (deployed per-PV Plutus cost models)
      // 16 prices = ex_unit_prices = [mem_price, step_price], each a tag-30 nonnegative_interval
      // (task #59: the cardanoscan priceMem/priceSteps — previously skipped, leaving them stubbed).
      r.readArrayHeader(); // [mem_price, step_price]
      priceMem = readBoundedRatio(r);
      priceSteps = readBoundedRatio(r);
      r.readArrayHeader(); // 17 maxTxExUnits = [mem, steps]
      maxTxExUnitsMem = r.readUInt();
      maxTxExUnitsSteps = r.readUInt();
      r.readArrayHeader(); // 18 maxBlockExUnits = [mem, steps]
      maxBlockExUnitsMem = r.readUInt();
      maxBlockExUnitsSteps = r.readUInt();
      maxValSize = r.readUInt(); // 19 maxValSize
      collateralPercentage = r.readUInt(); // 20 collateralPercentage
      maxCollateralInputs = r.readUInt(); // 21 maxCollateralInputs
      for (int i = 22; i <= 26; i++) {
        r.skipValue(); // 22 poolVotingThresholds .. 26 govActionLifetime
      }
      govActionDeposit = r.readUInt(); // 27 govActionDeposit (GOV proposal deposit)
      drepDeposit =
          r.readUInt(); // 28 dRepDeposit (AR4-01: needed to validate reg/unreg_drep certs)
      r.skipValue(); // 29 dRepActivity
      refScriptCostPerByte = readBoundedRatio(r); // 30
    }
    // RUL-81: a Dijkstra array continues past Conway's 31 fields in eraPParams order (cardano-
    // ledger 9edd1c66 Dijkstra/PParams.hs eraPParams; positional per Core/PParams.hs:198-203): 31
    // maxRefScriptSizePerBlock (key 34), 32 maxRefScriptSizePerTx (key 35) — the index
    // Enact.arrayIndexForUpdateKey(35) writes an enacted change to. A Conway array stops at 30.
    long maxRefScriptSizePerTx = ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_TX_UNSET;
    long maxRefScriptSizePerBlock = ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_BLOCK_UNSET;
    if (fieldCount > 32) {
      maxRefScriptSizePerBlock = r.readUInt(); // 31 maxRefScriptSizePerBlock (Word32)
      maxRefScriptSizePerTx = r.readUInt(); // 32 maxRefScriptSizePerTx (Word32)
    }
    // LED40-1: a Dijkstra array continues past index 32 with the governed reference-script fee
    // tiers (cardano-ledger Dijkstra/PParams.hs eraPParams): 33 refScriptCostStride (update key
    // 36), 34 refScriptCostMultiplier (update key 37, a bounded rational). A Conway array stops
    // at 32 and keeps the hardcoded Conway constants.
    long refScriptCostStride = ProtocolParams.REF_SCRIPT_COST_STRIDE;
    Ratio refScriptCostMultiplier = ProtocolParams.REF_SCRIPT_COST_MULTIPLIER;
    if (fieldCount > 34) {
      refScriptCostStride = r.readUInt(); // 33 refScriptCostStride
      refScriptCostMultiplier = readBoundedRatio(r); // 34 refScriptCostMultiplier
    }
    return new ProtocolParams(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        refScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit, // AR4-01
        eMax, // L-PRET
        maxRefScriptSizePerTx, // RUL-81
        maxRefScriptSizePerBlock, // FORGE-REFSCRIPT-BUDGET
        maxBlockHeaderSize, // HDR27-1
        minPoolCost, // NDC-4 POOL
        // LED36-1: fieldCount > 30 means the served array carries maxTxExUnits (index 17) —
        // governed, even when it is 0.
        fieldCount > 30,
        refScriptCostStride, // LED40-1
        refScriptCostMultiplier, // LED40-1
        // T25: a full 31+ Conway/Dijkstra served array carries governed maxTxSize (idx 3) and
        // maxValSize (idx 19), even when governed to 0; short 15-field test arrays stay false
        // when 0.
        fieldCount > 30,
        fieldCount > 30,
        // S4-R6-C1: a full 31+ served array carries all four deposits (key/pool idx 5/6,
        // govAction/drep idx 27/28) — including governed 0s, which then price as 0 instead of
        // leaving value conservation unjudged. Shorter arrays stay value-derived (any positive
        // deposit marks the set present; an all-zero set stays unpriced, as before).
        fieldCount > 30,
        // ZD34: the same width carries drepDeposit/govActionDeposit, so a governed 0 is enforced.
        fieldCount > 30);
  }

  /**
   * Load the reward-relevant protocol parameters: ρ (monetary expansion, idx 10), τ (treasury cut,
   * idx 11), a0 (pledge influence, idx 9) and nOpt (k, idx 8) — positional fields of the Conway
   * protocol-parameter array.
   */
  public static RewardParams loadRewardParams(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState  -> EpochState
    enterAndSkipTo(r, 1); // EpochState     -> LedgerState
    enterAndSkipTo(r, 1); // LedgerState    -> UTxOState
    enterAndSkipTo(r, 3); // UTxOState      -> ConwayGovState
    enterAndSkipTo(r, 3); // ConwayGovState -> PParams

    return decodeRewardParams(r);
  }

  /**
   * Load the previous-epoch reward-relevant protocol parameters: {@code cgsPrevPParams}
   * (ConwayGovState field 4, immediately after {@code cgsCurPParams} at field 3). Upstream's reward
   * update for epoch {@code E - 1}, computed at the {@code E -> E + 1} boundary, reads {@code
   * prevPParamsEpochStateL} ({@code PulsingReward.hs:120}), i.e. the parameters in force during the
   * epoch being rewarded — so a snapshot taken in epoch {@code E} must seed those, and stage field
   * 3 at {@code E} for the next boundary.
   *
   * @throws IllegalArgumentException when field 4 is absent, null or unreadable
   */
  public static RewardParams loadPreviousRewardParams(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState  -> EpochState
    enterAndSkipTo(r, 1); // EpochState     -> LedgerState
    enterAndSkipTo(r, 1); // LedgerState    -> UTxOState
    enterAndSkipTo(r, 3); // UTxOState      -> ConwayGovState
    long govFields = r.readArrayHeader(); // ConwayGovState
    if (govFields >= 0 && govFields <= 4) {
      throw new IllegalArgumentException(
          "ConwayGovState has no cgsPrevPParams (field 4): arity " + govFields);
    }
    for (int i = 0; i < 3; i++) {
      if (govFields < 0 && r.tryReadBreak()) {
        throw new IllegalArgumentException("ConwayGovState ended before cgsPrevPParams (field 4)");
      }
      r.skipValue(); // proposals, committee, constitution
    }
    r.skipValue(); // cgsCurPParams (field 3)
    if (govFields < 0 && r.tryReadBreak()) {
      throw new IllegalArgumentException("ConwayGovState has no cgsPrevPParams (field 4)");
    }
    if (r.peekMajorType() == 7) {
      throw new IllegalArgumentException("cgsPrevPParams (field 4) is null");
    }
    return decodeRewardParams(r);
  }

  /**
   * As {@link #loadPreviousRewardParams(byte[])}, falling back to {@code fallback} when field 4 is
   * null or unreadable (a synthetic pre-Conway/minimal fixture whose governance state carries no
   * previous parameters).
   */
  public static RewardParams loadPreviousRewardParams(byte[] stateBytes, RewardParams fallback) {
    try {
      return loadPreviousRewardParams(stateBytes);
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "cgsPrevPParams unavailable, falling back to cgsCurPParams: " + e.getMessage());
      return fallback;
    }
  }

  /**
   * L-RWPP: the reward-formula parameters (ρ idx 10, τ idx 11, a₀ idx 9, nOpt idx 8, plus the
   * Dijkstra CIP-50 {@code maxPledgeLeverage} tail when the array carries it) of a served PParams
   * positional array — the {@code protocolParamsFromArray} counterpart for the fields {@link
   * ProtocolParams} does not carry. The SAME decoder {@link #loadRewardParams} seeds the boot value
   * with, so an enacted array that leaves them alone decodes to an equal value.
   */
  public static RewardParams rewardParamsFromArray(byte[] pparamsArrayCbor) {
    return decodeRewardParams(new CborReader(MemorySegment.ofArray(pparamsArrayCbor)));
  }

  private static RewardParams decodeRewardParams(CborReader r) {
    long fieldCount = r.readArrayHeader();
    for (int i = 0; i < 8; i++) {
      r.skipValue(); // 0..7 (minFees, sizes, deposits, EMax, nOpt is next)
    }
    long nOpt = r.readUInt(); // 8 nOpt (k)
    Ratio a0 = readBoundedRatio(r); // 9  pledge influence (a0)
    Ratio rho = readBoundedRatio(r); // 10 monetary expansion (rho)
    Ratio tau = readBoundedRatio(r); // 11 treasury cut (tau)
    return readTail(r, fieldCount, new RewardParams(rho, tau, a0, nOpt));
  }

  /** The protocol major from which the reward floors apply (EP10, {@link RewardParams}). */
  static final long REWARD_FLOORS_MAJOR = 12;

  /**
   * Entries 12 onward of a served PParams positional array, read into {@code base}: the
   * protocol version (12), {@code minPoolCost} (13), the Dijkstra CIP-50 leverage ({@link
   * #readLeverageTail}) and, right after it, {@code minPoolMargin} ({@code
   * Enact.arrayIndexForUpdateKey(39)}). EP10: an array whose protocol major is 12 or later yields
   * the reward floors ({@link RewardParams#withRewardFloors}) — its {@code minPoolMargin}, or 0
   * when the array has no such slot; any other array leaves them unset, as upstream's {@code clamp
   * = const} below major 12. A slot 12 that is not a {@code [major, minor]} pair (a shape this
   * reader does not know) is skipped and also leaves the floors unset.
   */
  private static RewardParams readTail(CborReader r, long fieldCount, RewardParams base) {
    if (endsAt(r, fieldCount, 12)) {
      return base;
    }
    long major = readProtocolMajor(r);
    if (endsAt(r, fieldCount, 13)) {
      return base;
    }
    boolean floors = major >= REWARD_FLOORS_MAJOR;
    long minPoolCost = 0L;
    if (floors) {
      minPoolCost = r.readUInt(); // 13 minPoolCost
    } else {
      r.skipValue();
    }
    LeverageSlot leverage = readLeverageTail(r, fieldCount, 14);
    RewardParams withLeverage =
        new RewardParams(
            base.rho(), base.tau(), base.a0(), base.nOpt(), base.d(), leverage.value());
    if (!floors) {
      return withLeverage;
    }
    // At major 12 the floors apply whatever the array's width: upstream gates on the major alone.
    // A state that keeps a Conway-width array past the Dijkstra fork has no margin slot, and then
    // the margin floor is ppMinPoolMarginG's minBound, 0 (the cost floor still applies).
    int marginIdx = Enact.arrayIndexForUpdateKey(EnactedParamUpdate.MIN_POOL_MARGIN_KEY);
    int leverageIdx = Enact.arrayIndexForUpdateKey(EnactedParamUpdate.MAX_PLEDGE_LEVERAGE_KEY);
    boolean marginSlot =
        leverage.present() && marginIdx == leverageIdx + 1 && !endsAt(r, fieldCount, marginIdx);
    return withLeverage.withRewardFloors(
        minPoolCost, marginSlot ? readBoundedRatio(r) : Ratio.ZERO);
  }

  /**
   * Entry 12, the protocol version {@code [major, minor]}: its major, or {@code -1} for any other
   * shape (skipped whole, as this reader skipped entry 12 before EP10).
   */
  private static long readProtocolMajor(CborReader r) {
    if (r.peekMajorType() != 4) {
      r.skipValue();
      return -1;
    }
    long len = r.readArrayHeader();
    long major = -1;
    long read = 0;
    if (len != 0 && r.peekMajorType() == 0) {
      major = r.readUInt();
      read = 1;
    }
    if (len >= 0) {
      for (long i = read; i < len; i++) {
        r.skipValue();
      }
      return len == 2 ? major : -1;
    }
    long seen = read;
    while (!r.tryReadBreak()) {
      r.skipValue();
      seen++;
    }
    return seen == 2 ? major : -1;
  }

  /**
   * The leverage slot of an array: {@code present} when the array reaches it (its value then
   * {@code null} for an explicit CBOR null), absent when the array ends before it.
   */
  private record LeverageSlot(boolean present, Ratio value) {
    static final LeverageSlot ABSENT = new LeverageSlot(false, null);
  }

  /**
   * Whether the array holds no entry at {@code index}, the next one to read: a definite array of
   * {@code fieldCount <= index} entries, or an indefinite one whose break comes now (consumed).
   */
  private static boolean endsAt(CborReader r, long fieldCount, int index) {
    return fieldCount >= 0 ? fieldCount <= index : r.tryReadBreak();
  }

  /**
   * Dijkstra CIP-50 {@code maxPledgeLeverage} (update key 38) from the tail of a served PParams
   * positional array. A Conway array ends at entry 30, before the slot, so the leverage is unset
   * ({@code null}); a Dijkstra array carries it at {@code Enact.arrayIndexForUpdateKey(38)} — the
   * very slot {@link Enact#applyParameterChange} writes an enacted key-38 update to — either as a
   * CBOR null (explicitly unset) or as a tag-30 ratio. Anything else in that slot is a malformed
   * array.
   */
  private static LeverageSlot readLeverageTail(CborReader r, long fieldCount, int from) {
    int leverageIdx = Enact.arrayIndexForUpdateKey(EnactedParamUpdate.MAX_PLEDGE_LEVERAGE_KEY);
    if (fieldCount >= 0) {
      if (fieldCount <= leverageIdx) {
        return LeverageSlot.ABSENT; // Conway-length array: no leverage slot
      }
      for (int i = from; i < leverageIdx; i++) {
        r.skipValue();
      }
    } else {
      for (int i = from; i < leverageIdx; i++) {
        if (r.tryReadBreak()) {
          return LeverageSlot.ABSENT; // indefinite array ending early: no leverage slot
        }
        r.skipValue();
      }
      if (r.tryReadBreak()) {
        return LeverageSlot.ABSENT;
      }
    }
    if (r.peekMajorType() == 7) {
      r.readNull(); // StrictMaybe SNothing: explicitly unset
      return new LeverageSlot(true, null);
    }
    return new LeverageSlot(true, readBoundedRatio(r));
  }


  /**
   * Read one bounded ratio ({@code NonNegativeInterval} or {@code UnitInterval}) of a ledger
   * snapshot or of a protocol-parameter array: tag 30 over a list of exactly two terms.
   *
   * <p>A snapshot holds what the ledger's encoder wrote, tag 30 over the two {@code Word64} terms
   * of the reduced ratio ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:381-385}
   * at {@code a8202cd7f3}; {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/
   * Plain.hs:173-178}): each an unsigned integer up to {@code 2^64 - 1}, which a signed {@code
   * long} does not hold, so both are kept as exact integers (a pool margin of {@code 2^62 % (2^63 +
   * 1)} is a unit interval, {@code BaseTypes.hs:349-361, :559-561}).
   *
   * <p>A protocol-parameter array is either the snapshot's, or the served one after an enacted
   * {@code ParameterChange}, whose slot then holds the update's value byte for byte ({@link
   * Enact#applyParameterChange}). So the ratio is in whatever spelling the ledger's decoder took:
   * below decoder version 12 that is {@code Plain.decodeRationalWithTag} then {@code boundRational}
   * ({@code BaseTypes.hs:396-403, :419-428}), which asserts tag 30, takes the list in either length
   * form, reads each term with {@code decodeInteger} (either sign, or a bignum), fails a zero
   * denominator and builds {@code n % d} ({@code Plain.hs:159-168, :180-188}); the reduced terms
   * must then each fit {@code Word64} ({@code BaseTypes.hs:349-361}). {@code 30([-1, -2])}, a pair
   * of bignums and {@code 30([_ 1, 2])} are all one half. {@code cardano-ledger-conway-1.22.1.0}
   * writes and reads so at every decoder version ({@code BaseTypes.hs:365-369, :380-387, :389-393,
   * :333-345}); the pin narrows the terms it reads to {@code Word64} from version 12 ({@code
   * :419-428}), a subset. This is a re-reader of a value a verdict has already taken, so it reads
   * the superset: {@link ConwayCbor#readRationalOfSignedTerms}, with the tag required as the
   * decoder of this type requires it at every version.
   *
   * <p>The reader this replaces took unsigned 64-bit terms in a definite list only, narrowed to a
   * signed {@code long}, under any tag and with the length of the list unread.
   */
  private static Ratio readBoundedRatio(CborReader r) {
    if (r.peekMajorType() != 6) {
      throw new IllegalStateException("a bounded ratio must carry tag 30");
    }
    return ConwayCbor.readRationalOfSignedTerms(r);
  }

  /**
   * Load the epoch money pots: {@code treasury} and {@code reserves} from the AccountState
   * (EpochState[0] = {@code [treasury, reserves]}) and the accumulated {@code fees} from {@code
   * ssFee} (Snapshots[3]). These feed the reward pot (reserves for monetary expansion, fees added
   * on top).
   */
  public static Pots loadPots(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    r.readArrayHeader(); // NewEpochState
    if (v3) r.skipValue(); // v3 NES[0] = slot (epoch/nES indices shift by one)
    r.skipValue(); // nesEL
    r.skipValue(); // nesBprev
    r.skipValue(); // nesBcur
    r.readArrayHeader(); // EpochState
    r.readArrayHeader(); // AccountState = [treasury, reserves]
    long treasury = nonNegative(r.readUInt(), "treasury");
    long reserves = nonNegative(r.readUInt(), "reserves");
    r.skipValue(); // LedgerState (EpochState[1])
    r.readArrayHeader(); // Snapshots = [mark, set, go, fee]
    r.skipValue(); // mark
    r.skipValue(); // set
    r.skipValue(); // go
    long fees = nonNegative(r.readUInt(), "ssFee");
    return new Pots(treasury, reserves, fees);
  }

  /**
   * The live fee pot ({@code utxosFees}, UTxOState index 2). Distinct from {@link #loadPots}'s
   * {@code ssFee}: mid-epoch the live pot is the frozen snapshot plus every fee since the boundary.
   */
  public static long loadUtxosFees(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    r.readArrayHeader(); // NewEpochState
    if (v3) r.skipValue(); // v3 NES[0] = slot (epoch/nES indices shift by one)
    r.skipValue(); // nesEL
    r.skipValue(); // nesBprev
    r.skipValue(); // nesBcur
    r.readArrayHeader(); // EpochState
    r.skipValue(); // AccountState
    r.readArrayHeader(); // LedgerState = [CertState, UTxOState]
    r.skipValue(); // CertState
    r.readArrayHeader(); // UTxOState
    r.skipValue(); // utxo
    r.skipValue(); // deposited
    return nonNegative(r.readUInt(), "utxosFees");
  }

  /**
   * {@link CborReader#readUInt} returns a CBOR uint at or above 2^63 as a negative {@code long}. No
   * pot can be that large (the maximum supply is 4.5e16), so refuse it rather than seed a negative
   * pot (L-SNAP).
   */
  private static long nonNegative(long value, String label) {
    if (value < 0) {
      throw new IllegalStateException(
          label + " " + Long.toUnsignedString(value) + " exceeds the signed 64-bit range");
    }
    return value;
  }

  /**
   * Load a {@code BlocksMade} map ({@code {poolId => blockCount}}). {@code nesBprev} (NewEpochState
   * index 1) holds the previous epoch's blocks, {@code nesBcur} (index 2) the current epoch's; the
   * reward calculation counts the blocks of the epoch whose stake distribution it rewards.
   */
  public static Map<String, Long> loadBlocks(byte[] stateBytes, boolean previousEpoch) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    r.readArrayHeader(); // NewEpochState
    if (v3) r.skipValue(); // v3 NES[0] = slot (epoch/nES indices shift by one)
    r.skipValue(); // nesEL
    if (!previousEpoch) {
      r.skipValue(); // skip nesBprev to land on nesBcur
    }
    return readBlocksMade(r);
  }

  /** Decode {@code {poolId => blockCount}}, keyed by the pool id's 28-byte hex. */
  private static Map<String, Long> readBlocksMade(CborReader r) {
    HexFormat hex = HexFormat.of();
    Map<String, Long> blocks = new HashMap<>();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      byte[] poolId = CborSegments.bytes(r.readByteString());
      blocks.put(hex.formatHex(poolId), r.readUInt());
    }
    return blocks;
  }

  /**
   * Extract the Praos chain nonces from the snapshot's <em>headerState</em> (the second element of
   * {@code [ledgerState, headerState]}). Walk (verified against ouroboros-consensus serialisation):
   *
   * <pre>
   *   state[1] -&gt; [ledgerState, headerState] -&gt; headerState
   *   headerState = [tip, chainDep]               -&gt; chainDep
   *   chainDep    = [Past.., Current] (telescope) -&gt; Current (last arm)
   *   Current     = [bound, praosState]           -&gt; praosState
   *   praosState  = [version, [ lastSlot, ocertCounters, evolving, candidate,
   *                             epoch, prevEpoch, lab, lastEpochBlock ]]
   * </pre>
   *
   * Each nonce is {@code [0]} (neutral) or {@code [1, bstr32]} (a value) — cardano-ledger {@code
   * BaseTypes.hs} {@code ToCBOR Nonce}.
   */
  public static PraosNonces loadNonces(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    r.readArrayHeader(); // [snapshotVersion, payload]
    long snapshotVersion = r.readUInt(); // 1/2/3; payload[1] is headerState in all
    r.readArrayHeader(); // [ledgerState, headerState(, third in v3)]
    r.skipValue(); // ledgerState

    r.readArrayHeader(); // headerState = [tip, chainDep]
    r.skipValue(); // tip (annTip)

    long arms = r.readArrayHeader(); // chainDep telescope: Past* then Current
    for (long i = 0; i < arms - 1; i++) {
      r.skipValue(); // an elapsed era (Past)
    }
    r.readArrayHeader(); // Current = [bound, praosState]
    r.skipValue(); // bound

    if (snapshotVersion < 3) {
      r.readArrayHeader(); // praosState = [version, fields]
      r.readUInt(); // PraosState encoding version (0)
    }
    r.readArrayHeader(); // the 8-field array (bare in snapshot v3)
    r.skipValue(); // 1 lastSlot
    r.skipValue(); // 2 operational-cert counters
    Nonce evolving = Nonce.decode(r); // 3
    Nonce candidate = Nonce.decode(r); // 4
    Nonce epoch = Nonce.decode(r); // 5
    r.skipValue(); // 6 previousEpochNonce (Peras only)
    Nonce lab = Nonce.decode(r); // 7
    Nonce lastEpochBlock = Nonce.decode(r); // 8
    return new PraosNonces(epoch, evolving, candidate, lab, lastEpochBlock);
  }

  /**
   * Load the per-pool <b>operational-certificate counters</b> from the snapshot's {@code
   * PraosState} (field 2 of the praosState array — see {@link #loadNonces}). The map is {@code
   * KeyHash 'BlockIssuer' => Word64}: the issuer's cold-key hash (= the pool id, {@code
   * Blake2b-224(cold vkey)}) to the highest opcert counter it has issued. The OCERT rule (CONS-5)
   * requires a new header's counter {@code n} to satisfy {@code m ≤ n ≤ m+1} against this stored
   * {@code m} and rejects an unknown issuer ({@code NoCounterForKeyHashOCERT}); the counter
   * advances to {@code n} as blocks are applied. Hex-keyed so it composes with the same {@code
   * Blake2b-224(issuer)} key the header monitor derives.
   */
  public static Map<String, Long> loadOcertCounters(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    r.readArrayHeader(); // [snapshotVersion, payload]
    long snapshotVersion = r.readUInt(); // 1/2/3; payload[1] is headerState in all
    r.readArrayHeader(); // [ledgerState, headerState(, third in v3)]
    r.skipValue(); // ledgerState
    r.readArrayHeader(); // headerState = [tip, chainDep]
    r.skipValue(); // tip
    long arms = r.readArrayHeader(); // chainDep telescope: Past* then Current
    for (long i = 0; i < arms - 1; i++) {
      r.skipValue(); // an elapsed era (Past)
    }
    r.readArrayHeader(); // Current = [bound, praosState]
    r.skipValue(); // bound
    if (snapshotVersion < 3) {
      r.readArrayHeader(); // praosState = [version, fields]
      r.readUInt(); // PraosState encoding version (0)
    }
    r.readArrayHeader(); // the 8-field array (bare in snapshot v3)
    r.skipValue(); // 1 lastSlot
    Map<String, Long> counters = new HashMap<>();
    long entries = r.readMapHeader(); // 2 operational-cert counters { keyhash => counter }
    HexFormat hex = HexFormat.of();
    if (entries < 0) {
      while (!r.tryReadBreak()) {
        byte[] keyHash = CborSegments.bytes(r.readByteString());
        counters.put(hex.formatHex(keyHash), r.readUInt());
      }
    } else {
      for (long i = 0; i < entries; i++) {
        byte[] keyHash = CborSegments.bytes(r.readByteString());
        counters.put(hex.formatHex(keyHash), r.readUInt());
      }
    }
    return counters;
  }

  /**
   * Extract the snapshot's chain point — the {@code (slot, hash)} of the last applied block — from
   * the <em>headerState</em> tip, so a full node follows the network <b>from the snapshot</b>
   * rather than re-syncing from genesis. Walk (verified against a real Preview snapshot, where the
   * decoded slot equals the snapshot directory name):
   *
   * <pre>
   *   state[1] -&gt; [ledgerState, headerState] -&gt; headerState = [tip, chainDep] -&gt; tip
   *   tip = WithOrigin AnnTip:  []  = Origin (a genesis snapshot)
   *                             [ [eraIndex, [slot, hash, blockNo]] ]  = At (era index 6 = Conway)
   * </pre>
   *
   * @return the chain point, or {@code null} for an at-origin (empty) snapshot.
   */
  public static LedgerPoint loadChainPoint(byte[] stateBytes) {
    ChainTip tip = loadChainTip(stateBytes, false);
    return tip == null ? null : tip.point();
  }

  /**
   * The complete authoritative snapshot AnnTip. The block number is part of the signed snapshot
   * state and must be retained when a caller needs to validate the first child after the snapshot.
   */
  public record ChainTip(LedgerPoint point, long blockNo) {}

  /** Extract the complete {@code (slot, hash, blockNo)} AnnTip, or {@code null} at origin. */
  public static ChainTip loadChainTip(byte[] stateBytes) {
    return loadChainTip(stateBytes, true);
  }

  private static ChainTip loadChainTip(byte[] stateBytes, boolean includeBlockNo) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    r.readArrayHeader(); // [snapshotVersion, payload]
    r.readUInt(); // snapshot encoding version (1/2/3; payload[1] is headerState in all)
    r.readArrayHeader(); // [ledgerState, headerState(, third in v3)]
    r.skipValue(); // ledgerState
    r.readArrayHeader(); // headerState = [tip, chainDep]
    long withOrigin = r.readArrayHeader(); // WithOrigin AnnTip: 0 = Origin, 1 = At
    if (withOrigin <= 0) {
      return null; // at-origin (empty array) — or an indefinite array (-1); no chain point to
      // follow
    }
    r.readArrayHeader(); // [eraIndex, annTip]
    long eraIndex = r.readUInt(); // ns8 telescope index
    if (eraIndex != CONWAY_ERA_INDEX) {
      // We only decode Conway snapshots, and an unexpected era must fail loudly rather than be
      // guessed at: a future-era (e.g. Dijkstra, telescope index 7) AnnTip would otherwise
      // mis-parse silently as Conway.
      throw new IllegalStateException(
          "snapshot headerState AnnTip is era index "
              + eraIndex
              + ", expected Conway ("
              + CONWAY_ERA_INDEX
              + ")");
    }
    r.readArrayHeader(); // annTip = [slot, hash, blockNo]
    long slot = r.readUInt();
    byte[] hash = CborSegments.bytes(r.readByteString());
    long blockNo = includeBlockNo ? r.readUInt() : Long.MIN_VALUE;
    return new ChainTip(new LedgerPoint(slot, hash), blockNo);
  }

  /**
   * Load the stake-pool distribution ({@code nesPd}, NewEpochState index 5) — the per-pool relative
   * active stake used for VRF leader election, pre-computed in the snapshot. {@code PoolDistr = [
   * {poolId => [relativeStake, totalStake, vrf]}, totalActiveStake ]} (Conway layout).
   */
  public static PoolDistribution loadPoolDistr(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterAndSkipTo(r, v3 ? 6 : 5); // NewEpochState -> nesPd (skip EL, Bprev, Bcur, Es, Ru)

    // SNAP29-1: pinned cardano-ledger (505fa722) writes a 6-field NewEpochState whose
    // stashedAVVMAddresses field (index 5) is () — CBOR null (major type 7) — instead of the
    // PoolDistr. Derive the distribution from the SetSnapShot then, as
    // State/SnapShots.hs:501-505 does.
    if (r.peekMajorType() == 7) {
      StakeSnapshot set = loadStakeSnapshot(stateBytes, 1);
      return StakeSnapshots.distributionOf(
          set, set.poolVrfs() != null ? Map.of() : loadStakePoolVrfKeys(stateBytes));
    }

    r.readArrayHeader(); // PoolDistr = [poolMap, totalActiveStake]
    List<PoolDistribution.PoolStake> pools = new ArrayList<>();
    long entries = r.readMapHeader();
    if (entries < 0) {
      while (!r.tryReadBreak()) {
        pools.add(readPoolStake(r));
      }
    } else {
      for (long i = 0; i < entries; i++) {
        pools.add(readPoolStake(r));
      }
    }
    long totalActiveStake = r.readUInt();
    return new PoolDistribution(pools, totalActiveStake);
  }

  /**
   * Load the stake accounts ({@code DState.dsAccounts}) — each staking credential's reward balance
   * and delegated pool. Walks the NewEpochState sequentially (as the cardano-node snapshot is laid
   * out, mirroring Amaru's importer): NES = [epoch, blocksPrev, blocksCur, EpochState, …];
   * EpochState = [AccountState, LedgerState, …]; LedgerState = [CertState, …]; CertState = [VState,
   * PState, DState]; DState[0] = the accounts map {@code {credential => [rewards, deposit, pool,
   * drep]}}.
   */
  public static Map<Credential, StakeAccount> loadAccounts(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    r.readArrayHeader(); // NewEpochState
    if (v3) r.skipValue(); // v3 NES[0] = slot (epoch/nES indices shift by one)
    r.readUInt(); // nesEL (epoch)
    r.skipValue(); // nesBprev (previous blocks made)
    r.skipValue(); // nesBcur (current blocks made)
    r.readArrayHeader(); // EpochState
    r.skipValue(); // AccountState (treasury, reserves)
    r.readArrayHeader(); // LedgerState
    r.readArrayHeader(); // CertState
    r.skipValue(); // VState (dreps / committee / dormant)
    r.skipValue(); // PState (pools)
    r.readArrayHeader(); // DState
    return readAccounts(r); // DState[0]: dsAccounts
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): load the genesis delegations ({@code DState.dsGenDelegs}) — the
   * genesis-key hash (hex) to its {@code (delegate key hash, VRF key hash)} pair. Walks the same
   * NewEpochState path as {@link #loadAccounts}: DState index 2, after the accounts map (0) and
   * the future genesis delegations (1). Upstream the value only ever changes through pre-Conway
   * genesis-delegation certificates (no such certificate exists from Conway on — {@code
   * Cert.GenesisDelegCert} is removed there), so the snapshot's value is the tip's value while the
   * tip is in the snapshot's epoch.
   */
  public static java.util.Map<String, GenesisDelegations.Delegate> loadGenDelegs(
      byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    r.readArrayHeader(); // NewEpochState
    if (v3) r.skipValue(); // v3 NES[0] = slot (epoch/nES indices shift by one)
    r.readUInt(); // nesEL (epoch)
    r.skipValue(); // nesBprev (previous blocks made)
    r.skipValue(); // nesBcur (current blocks made)
    r.readArrayHeader(); // EpochState
    r.skipValue(); // AccountState (treasury, reserves)
    r.readArrayHeader(); // LedgerState
    r.readArrayHeader(); // CertState
    r.skipValue(); // VState (dreps / committee / dormant)
    r.skipValue(); // PState (pools)
    if (r.readArrayHeader() < 3) {
      throw new CborException("DState without dsGenDelegs");
    }
    r.skipValue(); // DState[0]: dsAccounts
    r.skipValue(); // DState[1]: dsFutureGenDelegs
    // DState[2]: dsGenDelegs = {genesisKeyHash => [delegateKeyHash, vrfKeyHash]}.
    java.util.Map<String, GenesisDelegations.Delegate> out = new java.util.LinkedHashMap<>();
    HexFormat hex = HexFormat.of();
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          String genesis = hex.formatHex(CborSegments.bytes(r.readByteString()));
          long n = r.readArrayHeader();
          if (n != 2) {
            throw new CborException("dsGenDelegs value is not a pair: " + n);
          }
          String delegate = hex.formatHex(CborSegments.bytes(r.readByteString()));
          String vrf = hex.formatHex(CborSegments.bytes(r.readByteString()));
          out.put(genesis, new GenesisDelegations.Delegate(delegate, vrf));
        });
    return out;
  }

  /**
   * Load the epoch reward update ({@code nesRu}, NewEpochState index 4). When the pulser is
   * complete it yields the per-credential reward totals (the oracle for a recomputed reward
   * calculation); otherwise {@link RewardUpdate#EMPTY}. {@code nesRu = StrictMaybe (Sum: [1,
   * [deltaT, deltaR, rs, deltaF, nonMyopic]])} where {@code rs = {credential => set<[kind, pool,
   * amount]>}}.
   */
  public static RewardUpdate loadRewardUpdate(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    r.readArrayHeader(); // NewEpochState
    if (v3) r.skipValue(); // v3 NES[0] = slot (epoch/nES indices shift by one)
    r.skipValue(); // 0 nesEL
    r.skipValue(); // 1 nesBprev
    r.skipValue(); // 2 nesBcur
    r.skipValue(); // 3 nesEs (the whole EpochState)

    long strictMaybe = r.readArrayHeader(); // StrictMaybe: 0 = SNothing, 1 = SJust
    if (strictMaybe == 0) {
      return RewardUpdate.EMPTY;
    }
    r.readArrayHeader(); // PulsingRewUpdate Sum array
    long tag = r.readUInt(); // 0 = pulsing, 1 = complete
    if (tag != 1) {
      return RewardUpdate.EMPTY; // still pulsing — no computed rewards stored
    }
    r.readArrayHeader(); // RewardUpdate = [deltaT, deltaR, rs, deltaF, nonMyopic]
    long deltaTreasury = r.readInt();
    long deltaReserves = r.readInt();
    Map<Credential, Long> rewards = readRewardsMap(r);
    long deltaFees = r.readInt();
    return new RewardUpdate(true, deltaTreasury, deltaReserves, deltaFees, rewards);
  }

  /** Decode {@code {credential => set<[kind, pool, amount]>}}, summing amounts per credential. */
  private static Map<Credential, Long> readRewardsMap(CborReader r) {
    Map<Credential, Long> rewards = new HashMap<>();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      Credential cred = readCredential(r);
      if (r.peekMajorType() == 6) {
        ConwayCbor.requireSetTag258(r); // a present set tag must be 258 (T107/ZD132)
      }
      long count = r.readArrayHeader();
      long total = 0;
      boolean indef = count < 0;
      for (long j = 0; indef ? !r.tryReadBreak() : j < count; j++) {
        r.readArrayHeader(); // Reward = [kind, pool, amount]
        r.readUInt(); // kind (0 member / 1 leader)
        r.skipValue(); // pool id
        total += r.readUInt(); // amount
      }
      rewards.put(cred, total);
    }
    return rewards;
  }

  /**
   * Load each staking credential's <b>vote (DRep) delegation</b> from the snapshot's {@code DState}
   * accounts — the byte-exact source for the N2C {@code GetFilteredVoteDelegatees} (28) reply,
   * which a stock node serves from {@code accountsMap}'s {@code dRepDelegation}
   * (ouroboros-consensus {@code getFilteredVoteDelegatees}). The account is {@code [rewards,
   * deposit, pool?, drep?]}; the {@code drep} field (index 3) holds the DRep inline ({@code [0,kh]}
   * key / {@code [1,sh]} script / {@code [2]} always-abstain / {@code [3]} always-no-confidence),
   * or {@code null}/{@code []} for no delegation. Only credentials that <em>have</em> a delegation
   * are returned (the map a node serves for the empty filter). Same sequential walk as {@link
   * #loadAccounts}.
   */
  public static Map<Credential, DelegationCerts.DRep> loadVoteDelegations(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    r.readArrayHeader(); // NewEpochState
    if (v3) r.skipValue(); // v3 NES[0] = slot (epoch/nES indices shift by one)
    r.readUInt(); // nesEL (epoch)
    r.skipValue(); // nesBprev
    r.skipValue(); // nesBcur
    r.readArrayHeader(); // EpochState
    r.skipValue(); // AccountState
    r.readArrayHeader(); // LedgerState
    r.readArrayHeader(); // CertState
    r.skipValue(); // VState
    r.skipValue(); // PState
    r.readArrayHeader(); // DState
    Map<Credential, DelegationCerts.DRep> out = new HashMap<>();
    long n = r.readMapHeader(); // DState[0]: dsAccounts
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      Credential cred = readCredential(r);
      long an = r.readArrayHeader(); // [rewards, deposit, pool, drep]
      r.skipValue(); // 0 rewards
      r.skipValue(); // 1 deposit
      r.skipValue(); // 2 pool delegation
      DelegationCerts.DRep drep = readAccountDRep(r); // 3 drep delegation (inline DRep / null / [])
      for (long k = 4; k < an; k++) {
        r.skipValue();
      }
      if (drep != null) {
        out.put(cred, drep);
      }
    }
    return out;
  }

  /**
   * Decode the account's inline {@code drep} field: {@code null} / {@code []} → no delegation
   * ({@code null}); {@code [0, kh]} key-DRep, {@code [1, sh]} script-DRep, {@code [2]}
   * always-abstain, {@code [3]} always-no-confidence. Mirrors {@code DelegationCerts.decodeDRep}.
   */
  private static DelegationCerts.DRep readAccountDRep(CborReader r) {
    if (r.peekMajorType() == 7) { // CBOR null/undefined → no delegation
      r.readNull();
      return null;
    }
    long n = r.readArrayHeader();
    if (n == 0) {
      return null; // [] → no delegation (StrictMaybe SNothing wire form)
    }
    // Checked uint32, not a narrowing cast (review finding L-W35). `DRep` is a closed 0..3 sum —
    // upstream's decodeRecordSum fails on anything else (invalidKey) — so a value outside the
    // 32-bit domain is malformed. `(int) readUInt()` kept only the low 32 bits, so 0x1_0000_0000
    // aliased tag 0 and a corrupt snapshot silently seeded a key-DRep delegation read out of the
    // bytes that followed, skewing the DRep stake distribution the RATIFY rule consumes.
    int tag = new StrictCborReader(r).readWord32();
    DelegationCerts.DRep drep =
        switch (tag) {
          case 0 ->
              new DelegationCerts.DRep.Credentialed(
                  Credential.keyHash(CborSegments.bytes(r.readByteString())));
          case 1 ->
              new DelegationCerts.DRep.Credentialed(
                  Credential.scriptHash(CborSegments.bytes(r.readByteString())));
          case 2 -> new DelegationCerts.DRep.Abstain();
          case 3 -> new DelegationCerts.DRep.NoConfidence();
          default -> throw new IllegalStateException("unknown account drep tag " + tag);
        };
    // CN95: upstream's decodeRecordSum enforces consumed == declared (matchSize), so a trailing
    // item ([0, keyHash, 0]) is a decode failure, not skipped.
    long readSoFar = (tag == 0 || tag == 1) ? 2 : 1;
    if (n >= 0 && n != readSoFar) {
      throw new CborException(
          "account DRep tag " + tag + " declares " + n + " items, expected " + readSoFar);
    }
    if (n < 0 && !r.tryReadBreak()) {
      throw new CborException("account DRep tag " + tag + " has trailing items");
    }
    return drep;
  }

  /** Decode the {@code {credential => [rewards, deposit, pool?, drep?]}} accounts map. */
  private static Map<Credential, StakeAccount> readAccounts(CborReader r) {
    Map<Credential, StakeAccount> accounts = new HashMap<>();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      Credential cred = readCredential(r);
      r.readArrayHeader(); // [rewards, deposit, pool, drep]
      long rewards = r.readUInt();
      r.readUInt(); // deposit (unused here)
      byte[] pool = r.peekMajorType() == 7 ? skipNull(r) : CborSegments.bytes(r.readByteString());
      r.skipValue(); // drep delegation (unused here)
      accounts.put(cred, new StakeAccount(rewards, pool));
    }
    return accounts;
  }

  private static byte[] skipNull(CborReader r) {
    r.skipValue(); // null / undefined: no delegation
    return null;
  }

  /**
   * Load each stake credential's <b>actual registration deposit</b> from the bootstrap snapshot's
   * {@code DState} accounts — the byte-exact source for the N2C {@code GetStakeDelegDeposits} (22)
   * reply for a credential registered <em>before</em> the snapshot point (whose reg cert bean never
   * folded). Conway's unified {@code DState} ({@code dsUnified}, cardano-ledger {@code UMap})
   * carries each credential's reward + <b>compact deposit</b> as an {@code RDPair} ({@code
   * rdReward}, {@code rdDeposit}); the snapshot flattens the per-credential entry to {@code
   * [rewards, deposit, pool, drep]} (the same map {@link #loadAccounts} reads — verified against
   * the real Preview snapshot, snapshot-format.md). This reads the {@code deposit} at array index
   * 1, keyed by credential. Same sequential walk as {@link #loadAccounts}.
   */
  public static Map<Credential, Long> loadAccountDeposits(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    r.readArrayHeader(); // NewEpochState
    if (v3) r.skipValue(); // v3 NES[0] = slot (epoch/nES indices shift by one)
    r.readUInt(); // nesEL (epoch)
    r.skipValue(); // nesBprev (previous blocks made)
    r.skipValue(); // nesBcur (current blocks made)
    r.readArrayHeader(); // EpochState
    r.skipValue(); // AccountState (treasury, reserves)
    r.readArrayHeader(); // LedgerState
    r.readArrayHeader(); // CertState
    r.skipValue(); // VState (dreps / committee / dormant)
    r.skipValue(); // PState (pools)
    r.readArrayHeader(); // DState
    return readAccountDeposits(r); // DState[0]: dsAccounts
  }

  /**
   * Decode the {@code {credential => [rewards, deposit, pool?, drep?]}} accounts map, keeping each
   * credential's {@code deposit} (array index 1). Mirrors {@link #readAccounts} but retains the
   * deposit field instead of the rewards/pool.
   */
  private static Map<Credential, Long> readAccountDeposits(CborReader r) {
    Map<Credential, Long> deposits = new HashMap<>();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      Credential cred = readCredential(r);
      r.readArrayHeader(); // [rewards, deposit, pool, drep]
      r.readUInt(); // 0 rewards (unused here)
      long deposit = r.readUInt(); // 1 deposit
      r.skipValue(); // 2 pool delegation
      r.skipValue(); // 3 drep delegation
      deposits.put(cred, deposit);
    }
    return deposits;
  }

  /**
   * Load the live <b>incremental stake</b> ({@code utxosStakeDistr}, UTxOState index 4) — the
   * per-credential UTxO stake the ledger maintains as it folds blocks ({@code IStake credMap
   * ptrMap}). This is the basis for {@code GetStakeDistribution2}'s {@code
   * poolsByTotalStakeFraction} (cardano-ledger {@code Shelley/API/Wallet.hs}), which aggregates the
   * active (delegated) creds' incremental stake + reward balances per pool over the
   * <em>current</em> ledger state, not a frozen snapshot.
   *
   * <p>In the utxohd-mem {@code state} layout the {@code IncrementalStake} is serialised <b>not</b>
   * as a 2-field {@code [credMap, ptrMap]} record but as the {@code credMap} map directly (Conway
   * forgoes pointer-address resolution, so the ptr map is irrelevant to the distribution). This
   * reads that {@code {credential => coin}} map. Walk: NewEpochState[3] ->
   * EpochState[1](LedgerState) -> [1](UTxOState) -> [4](utxosStakeDistr).
   */
  public static Map<Credential, Long> loadIncrementalStakeCredMap(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState  -> EpochState (skip epoch + block counts)
    enterAndSkipTo(r, 1); // EpochState     -> LedgerState (skip account state)
    enterAndSkipTo(r, 1); // LedgerState    -> UTxOState (skip the certificate state)
    enterAndSkipTo(r, 4); // UTxOState      -> utxosStakeDistr (skip utxo/deposited/fees/govState)
    Map<Credential, Long> credStake = new HashMap<>();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      Credential cred = readCredential(r);
      long coin = r.readUInt();
      credStake.put(cred, coin);
    }
    return credStake;
  }

  /**
   * Load a stored stake snapshot ({@code ssStakeGo} by default — the distribution the current
   * epoch's rewards/leadership use). Walk: NewEpochState[3] -> EpochState[2](Snapshots) ->
   * [2](ssStakeGo). The Conway {@code SnapShot} has two fields: a combined {@code {credential =>
   * [coin, poolId]}} map (stake and delegation together) and the snapshot's own frozen pool set
   * ({@code ssStakePoolsSnapShot}), both of which are read here.
   *
   * <p><b>σ-7 / WP12 — the frozen pool set travels with the snapshot.</b> The second field is
   * loaded into {@link StakeSnapshot#poolVrfs()} so {@link StakeSnapshots#distributionOf} filters
   * by the set of pools registered <em>at the freeze</em>, exactly as cardano-ledger's {@code
   * calculatePoolDistr'} does. Leaving it {@code null} made {@code distributionOf} fall back to the
   * <em>live</em> registration map, which drops any pool that retired between the freeze and the
   * snapshot's slot — while its delegators' stake still counts toward the denominator ({@code
   * StakeSnapshots.distributionOf} sums before it filters). Such a pool therefore gets {@code σ =
   * 0} and <b>every header it issues is false-rejected</b>. Measured on the mainnet bootstrap
   * snapshot at slot 192 838 212: 155 of {@code nesPd}'s 2851 pools were dropped, 4 of them
   * carrying real stake (up to 215 000 573 476 lovelace) — see {@code
   * Regression_156_sigma7_selffrozen_vs_certified_distribution}.
   *
   * <p>{@code ssStakeMark} = 0, {@code ssStakeSet} = 1, {@code ssStakeGo} = 2.
   */
  public static StakeSnapshot loadStakeSnapshot(byte[] stateBytes, int snapshotIndex) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    walkToSnapshot(r, snapshotIndex); // -> the SnapShot = [stakeAndDelegation, poolParams]

    Map<Credential, Long> stake = new HashMap<>();
    Map<Credential, byte[]> delegations = new HashMap<>();
    long n = r.readMapHeader(); // {credential => [coin, poolId]}
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      Credential cred = readCredential(r);
      r.readArrayHeader(); // [coin, poolId]
      stake.put(cred, r.readUInt());
      if (r.peekMajorType() == 7) {
        r.skipValue(); // no delegation
      } else {
        delegations.put(cred, CborSegments.bytes(r.readByteString()));
      }
    }
    // The reader is now positioned at field 1, the snapshot's own {poolId => PoolParams}. Read it
    // in the same pass, taking BOTH views of each row: the frozen pool set (WP12) and the frozen
    // reward parameters (L-PPFREEZE). Best-effort: an unreadable row set degrades to the legacy
    // fallbacks — the live registration map for the pool set, the live parameter map for the
    // rewards — rather than failing the whole bootstrap.
    Map<String, byte[]> poolVrfs;
    Map<String, PoolParameters> frozenParams;
    try {
      SnapshotPoolRows rows = readSnapshotPoolRows(r);
      poolVrfs = rows.vrfs();
      frozenParams = rows.params();
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "snapshot["
              + snapshotIndex
              + "] frozen pool rows unreadable — falling back to the live registration map and"
              + " the live pool parameters; a pool retired since the freeze will have σ=0, and a"
              + " pool re-registered since the freeze is rewarded under its NEW parameters: "
              + e);
      poolVrfs = null;
      frozenParams = null;
    }
    return new StakeSnapshot(stake, delegations, poolVrfs, frozenParams);
  }

  /** Both frozen views of a snapshot's {@code {poolId => PoolParams}} field, read in one pass. */
  private record SnapshotPoolRows(Map<String, byte[]> vrfs, Map<String, PoolParameters> params) {}

  /**
   * The snapshot's own frozen pool rows, {@code poolId(hex) => PoolParams} — cardano-ledger's
   * {@code ssStakePoolsSnapShot} and {@code ssPoolParams}, which are two projections of ONE stored
   * map. The reader must be positioned at the {@code SnapShot}'s second field. Each row is decoded
   * once by {@link #readSnapshotPoolRow}: the VRF key hash feeds the frozen pool set {@code nesPd}
   * filters by (WP12), the reward-relevant fields feed the parameters the reward calculation must
   * pay from (L-PPFREEZE).
   */
  private static SnapshotPoolRows readSnapshotPoolRows(CborReader r) {
    HexFormat hex = HexFormat.of();
    Map<String, byte[]> vrfs = new HashMap<>();
    Map<String, PoolParameters> params = new HashMap<>();
    boolean everyRowCarriedParams = true;
    long n = r.readMapHeader(); // {poolId => PoolParams}
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      String poolId = hex.formatHex(CborSegments.bytes(r.readByteString()));
      SnapshotPoolRow row = readSnapshotPoolRow(r);
      vrfs.put(poolId, row.vrfKeyHash());
      if (row.params() == null) {
        everyRowCarriedParams = false;
      } else {
        params.put(poolId, row.params());
      }
    }
    // All or nothing on the parameters. A PARTIAL frozen map is worse than none: a pool missing
    // from it earns no reward at all, silently, where the live-map fallback at least pays it under
    // its current parameters. The frozen pool SET is unaffected either way — index 4 is present in
    // every row shape — so a short row never costs a pool its σ (WP12).
    return new SnapshotPoolRows(vrfs, everyRowCarriedParams ? params : null);
  }

  /**
   * Load the frozen stake-pool parameters from a stored snapshot's second field ({@code
   * ssPoolParams}) — the parameters the reward calculation uses for the epoch it rewards. The map
   * is {@code {poolId => PoolParams}}, the PoolParams group being {@code [operator, vrf, pledge,
   * cost, margin, rewardAccount, owners, relays, metadata]}. Keyed by the pool id's 28-byte hex.
   */
  public static Map<String, PoolParameters> loadPoolParameters(
      byte[] stateBytes, int snapshotIndex) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    walkToSnapshot(r, snapshotIndex); // -> the SnapShot = [combinedStakeDelegation, poolParams]
    r.skipValue(); // field 0: the combined stake+delegation map

    HexFormat hex = HexFormat.of();
    Map<String, PoolParameters> params = new HashMap<>();
    long n = r.readMapHeader(); // {poolId => PoolParams}
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      byte[] poolId = CborSegments.bytes(r.readByteString());
      params.put(hex.formatHex(poolId), readPoolParams(r));
    }
    return params;
  }

  /**
   * Load each <b>currently-registered</b> pool's relays for P2P ledger-peer discovery — the right
   * set (unlike {@link #loadPoolParameters}, whose frozen reward-state row has no relays).
   * Navigates the cert state's refactored {@code PState} (verified against the real snapshot,
   * cardano-ledger {@code State/StakePool.hs}): {@code NewEpochState → EpochState →
   * LedgerState[0]=CertState → [1]=PState → [1]=psStakePools = {poolId => StakePoolState}}
   * (PState[0] is {@code psVRFKeyHashes}, skipped). {@code StakePoolState} rows come in three
   * layouts: the classic 8 fields ({@code [spsVrf(0), spsPledge(1), spsCost(2), spsMargin(3),
   * spsAccountId(4), spsOwners(5), spsRelays(6), spsMetadata(7)]}), the 10-field Dijkstra row (plus
   * the {@code spsDeposit} uint and a trailing field), and the 11-field row (which inserts the
   * {@code spsBlsKey} byte string at index 1 — {@link #skipSpsBlsKeyIfPresent} skips it, so {@code
   * spsRelays} reads at index 6, or 7 past the key, as the {@code [* relay]} list the cert-relay
   * decoder reads). Peer-discovery only — a mis-decode yields unreachable peers (dropped), never a
   * consensus effect. Keyed by the pool id's hex.
   */
  public static Map<String, List<Relay>> loadStakePoolParams(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState -> EpochState
    enterAndSkipTo(r, 1); // EpochState    -> LedgerState
    r.readArrayHeader(); // LedgerState = [CertState, UTxOState]
    r.readArrayHeader(); // CertState   = [VState, PState, DState]
    r.skipValue(); // VState (index 0)
    r.readArrayHeader(); // PState = [psVRFKeyHashes, psStakePools, psFutureStakePoolParams, …]
    r.skipValue(); // psVRFKeyHashes (index 0)
    // psStakePools (index 1) = {poolId => StakePoolState}
    HexFormat hex = HexFormat.of();
    Map<String, List<Relay>> relays = new HashMap<>();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      byte[] poolId = CborSegments.bytes(r.readByteString());
      relays.put(hex.formatHex(poolId), stakePoolStateRelays(r));
    }
    return relays;
  }

  /**
   * The VRF key hash of <b>every</b> currently-registered stake pool — {@code PState → psStakePools
   * → {poolId => StakePoolState}}, reading {@code spsVrf} (index 0). Unlike {@link #loadPoolDistr}
   * (the {@code nesPd}, which the snapshot lists only for pools with <em>active stake</em>), this
   * is the FULL registered set, so it carries the VRF key of a pool registered with zero active
   * stake at the snapshot epoch — the σ-drift #35 fix: without it such a pool's VRF key is unseeded
   * and the pool is dropped from the leader distribution the moment it gains delegated stake, until
   * a followed re-registration adds it (which the multi-peer follow can miss). Keyed by pool-id
   * hex.
   */
  public static Map<String, byte[]> loadStakePoolVrfKeys(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState -> EpochState
    enterAndSkipTo(r, 1); // EpochState    -> LedgerState
    r.readArrayHeader(); // LedgerState = [CertState, UTxOState]
    r.readArrayHeader(); // CertState   = [VState, PState, DState]
    r.skipValue(); // VState (index 0)
    r.readArrayHeader(); // PState = [psVRFKeyHashes, psStakePools, …]
    r.skipValue(); // psVRFKeyHashes (index 0)
    HexFormat hex = HexFormat.of();
    Map<String, byte[]> vrf = new HashMap<>();
    long n = r.readMapHeader(); // psStakePools = {poolId => StakePoolState}
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      byte[] poolId = CborSegments.bytes(r.readByteString());
      vrf.put(hex.formatHex(poolId), stakePoolStateVrf(r));
    }
    return vrf;
  }

  /**
   * The {@code spsVrf} (index 0) of one {@code StakePoolState}; the remaining fields are skipped.
   */
  static byte[] stakePoolStateVrf(CborReader r) {
    long len = r.readArrayHeader();
    byte[] vrf = CborSegments.bytes(r.readByteString()); // index 0 spsVrf
    skipRowTail(r, len, 1);
    return vrf;
  }

  /**
   * Each <b>currently-registered</b> pool's on-chain metadata anchor (the {@code pool_metadata =
   * [url, hash]} from its registration), keyed by pool-id hex — the same verified {@code PState →
   * psStakePools} walk as {@link #loadStakePoolParams}, reading {@code spsMetadata} (index 7, a
   * {@code StrictMaybe PoolMetadata}). Pools registered without metadata are omitted. This seeds a
   * downstream anchor archive (Workstream E) with pre-snapshot pools' SMASH metadata — otherwise
   * invisible until a pool happens to re-register after the snapshot point.
   */
  public static Map<String, Cert.PoolRegister.MetadataRef> loadStakePoolMetadata(
      byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState -> EpochState
    enterAndSkipTo(r, 1); // EpochState    -> LedgerState
    r.readArrayHeader(); // LedgerState = [CertState, UTxOState]
    r.readArrayHeader(); // CertState   = [VState, PState, DState]
    r.skipValue(); // VState (index 0)
    r.readArrayHeader(); // PState = [psVRFKeyHashes, psStakePools, …]
    r.skipValue(); // psVRFKeyHashes (index 0)
    HexFormat hex = HexFormat.of();
    Map<String, Cert.PoolRegister.MetadataRef> meta = new HashMap<>();
    long n = r.readMapHeader(); // psStakePools = {poolId => StakePoolState}
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      byte[] poolId = CborSegments.bytes(r.readByteString());
      Cert.PoolRegister.MetadataRef m = stakePoolStateMetadata(r);
      if (m != null) {
        meta.put(hex.formatHex(poolId), m);
      }
    }
    return meta;
  }

  /**
   * The {@code spsMetadata} (index 7) of one {@code StakePoolState = [spsVrf, spsPledge, spsCost,
   * spsMargin, spsAccountId, spsOwners, spsRelays, spsMetadata]} — a {@code StrictMaybe
   * PoolMetadata} — as a {@code [url, hash]} anchor, or {@code null} if the pool registered with
   * none. Fields 0-6 are skipped by structure. Package-visible for the unit test.
   */
  static Cert.PoolRegister.MetadataRef stakePoolStateMetadata(CborReader r) {
    long len = r.readArrayHeader();
    r.skipValue(); // 0 vrf
    boolean bls = skipSpsBlsKeyIfPresent(r, len); // SNAP38-1: 1 spsBlsKey when 11-field
    for (int i = 0; i < 6; i++) {
      r.skipValue(); // pledge, cost, margin, accountId, owners, relays
    }
    Cert.PoolRegister.MetadataRef m = readStrictMaybePoolMetadata(r); // 7 spsMetadata (8 w/ bls)
    skipRowTail(r, len, bls ? 9 : 8);
    return m;
  }

  /**
   * Decode a {@code StrictMaybe PoolMetadata}, tolerant of how the snapshot encodes it: a CBOR
   * {@code null} (block-style SNothing), an empty array {@code []} (SNothing), an inline {@code
   * [url, hash]} (SJust as the PoolMetadata directly), or a one-element wrapper {@code [[url,
   * hash]]} (SJust). Returns {@code null} for SNothing. The real encoding is pinned by
   * SnapshotLoaderIT.
   */
  private static Cert.PoolRegister.MetadataRef readStrictMaybePoolMetadata(CborReader r) {
    if (r.peekMajorType() == 7) { // CBOR null → SNothing
      r.readNull();
      return null;
    }
    long len = r.readArrayHeader();
    if (len == 0) {
      return null; // SNothing as []
    }
    if (r.peekMajorType() == 3) { // inline PoolMetadata: [url(text), hash(bytes)]
      String url = r.readTextString();
      byte[] hash = CborSegments.bytes(r.readByteString());
      for (long i = 2; i < len; i++) {
        r.skipValue();
      }
      return new Cert.PoolRegister.MetadataRef(url, hash);
    }
    r.readArrayHeader(); // wrapper [[url, hash]] → the inner PoolMetadata
    String url = r.readTextString();
    byte[] hash = CborSegments.bytes(r.readByteString());
    for (long i = 1; i < len; i++) {
      r.skipValue();
    }
    return new Cert.PoolRegister.MetadataRef(url, hash);
  }

  /**
   * The relays of one {@code StakePoolState = [spsVrf, spsPledge, spsCost, spsMargin, spsAccountId,
   * spsOwners, spsRelays, spsMetadata]} (index 6, a {@code [* relay]}). Fields 0-5 + the trailing
   * metadata are skipped by structure. Package-visible for the unit test.
   */
  static List<Relay> stakePoolStateRelays(CborReader r) {
    long len = r.readArrayHeader();
    r.skipValue(); // 0 vrf
    boolean bls = skipSpsBlsKeyIfPresent(r, len); // SNAP38-1: 1 spsBlsKey when 11-field
    for (int i = 0; i < 5; i++) {
      r.skipValue(); // pledge, cost, margin, accountId, owners
    }
    List<Relay> relays = Relay.decodeList(r); // 6 spsRelays = [* relay] (7 w/ bls)
    skipRowTail(r, len, bls ? 8 : 7); // metadata (+ any future fields)
    return relays;
  }

  /**
   * The verbatim {@code relays} + {@code metadata} wire CBOR for each currently-registered pool —
   * so the N2C {@code GetStakePoolParams}/{@code GetPoolState} replies re-emit those two fields
   * <b>byte-identically</b> to a stock cardano-node for the pools the snapshot seeded (not just for
   * pools that re-register after the snapshot point, which the cert path covers). Same verified
   * {@code PState → psStakePools → {poolId => StakePoolState}} walk as {@link
   * #loadStakePoolParams}, reading {@code spsRelays} (index 6, captured raw) and {@code
   * spsMetadata} (index 7, a {@code StrictMaybe PoolMetadata} normalised to the {@code
   * encodeNullStrictMaybe} wire form: {@code null} for SNothing, the inline {@code [url, hash]} for
   * SJust). Keyed by pool-id hex; each value is the pair {@code (rawRelays, rawMetadata)} carried
   * on a {@link PoolParameters} via {@link PoolParameters#withRawWire}. Best-effort like the relay
   * seed — a decode hiccup degrades only the (otherwise still-correct-but-re-encoded) reply, never
   * consensus.
   */
  public static Map<String, byte[][]> loadStakePoolRawWire(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState -> EpochState
    enterAndSkipTo(r, 1); // EpochState    -> LedgerState
    r.readArrayHeader(); // LedgerState = [CertState, UTxOState]
    r.readArrayHeader(); // CertState   = [VState, PState, DState]
    r.skipValue(); // VState (index 0)
    r.readArrayHeader(); // PState = [psVRFKeyHashes, psStakePools, …]
    r.skipValue(); // psVRFKeyHashes (index 0)
    HexFormat hex = HexFormat.of();
    Map<String, byte[][]> out = new HashMap<>();
    long n = r.readMapHeader(); // psStakePools = {poolId => StakePoolState}
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      byte[] poolId = CborSegments.bytes(r.readByteString());
      out.put(hex.formatHex(poolId), stakePoolStateRawWire(r));
    }
    return out;
  }

  /**
   * The {@code (rawRelays, rawMetadata)} pair of one {@code StakePoolState}: {@code spsRelays}
   * (index 6) captured verbatim, and {@code spsMetadata} (index 7) normalised to the {@code
   * encodeNullStrictMaybe} wire form (CBOR {@code null} for SNothing, inline {@code [url, hash]}
   * for SJust — stripping the snapshot's optional one-element SJust wrapper). Package-visible for
   * the unit test.
   */
  static byte[][] stakePoolStateRawWire(CborReader r) {
    long len = r.readArrayHeader();
    r.skipValue(); // 0 vrf
    boolean bls = skipSpsBlsKeyIfPresent(r, len); // SNAP38-1: 1 spsBlsKey when 11-field
    for (int i = 0; i < 5; i++) {
      r.skipValue(); // pledge, cost, margin, accountId, owners
    }
    byte[] rawRelays = r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // 6 spsRelays (7 w/ bls)
    byte[] rawMetadata = readStrictMaybePoolMetadataWire(r); // 7 spsMetadata (8 w/ bls) → wire
    skipRowTail(r, len, bls ? 9 : 8);
    return new byte[][] {rawRelays, rawMetadata};
  }

  /**
   * Decode the snapshot's {@code spsMetadata} ({@code StrictMaybe PoolMetadata}) and re-encode it
   * to the {@code encodeNullStrictMaybe} wire form the {@code StakePoolParams} field uses: CBOR
   * {@code null} ({@code f6}) for SNothing, or the inline {@code [url, hash]} 2-array for SJust.
   * Tolerant of the same snapshot encodings as {@link #readStrictMaybePoolMetadata} (null / {@code
   * []} / inline / one-element wrapper) so the byte form is canonical regardless of how the
   * snapshot wrapped it.
   */
  private static byte[] readStrictMaybePoolMetadataWire(CborReader r) {
    Cert.PoolRegister.MetadataRef m = readStrictMaybePoolMetadata(r);
    if (m == null) {
      return new CborWriter().writeNull().toByteArray(); // SNothing → null (f6)
    }
    return new CborWriter()
        .writeArrayHeader(2) // PoolMetadata = [url, hash]
        .writeText(m.url())
        .writeBytes(m.hash())
        .toByteArray();
  }

  /**
   * Pools already scheduled to retire: {@code PState.psRetiring} (field 3), pool-id hex to the
   * epoch at which POOLREAP drops the pool and refunds its deposit. cardano-ledger {@code
   * a8202cd7f3} encodes {@code PState} as four fields ({@code CertState.hs}: {@code
   * psVRFKeyHashes}, {@code psStakePools}, {@code psFutureStakePoolParams}, {@code psRetiring}). A
   * shorter array — synthetic fixtures that predate the field — has nothing to seed and yields an
   * empty map.
   *
   * <p>A retirement certified before the snapshot is not in the blocks the node replays. {@code
   * reapRetiredPools} refunds only pools already in {@code pendingRetirements}. Dropping this map
   * leaves the reward account at its snapshot balance, so the exact-drain withdrawal of the refund
   * fails {@code IncompleteWithdrawals}.
   */
  public static Map<String, Long> loadPendingRetirements(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState -> EpochState
    enterAndSkipTo(r, 1); // EpochState    -> LedgerState
    r.readArrayHeader(); // LedgerState = [CertState, UTxOState]
    r.readArrayHeader(); // CertState   = [VState, PState, DState]
    r.skipValue(); // VState
    long arity = r.readArrayHeader(); // PState
    if (arity >= 0 && arity < 4) {
      return Map.of();
    }
    if (arity < 0) {
      int seen = 0;
      while (!r.atBreak()) {
        if (seen == 3) {
          return readRetiringMap(r);
        }
        r.skipValue();
        seen++;
      }
      return Map.of();
    }
    r.skipValue(); // 0 psVRFKeyHashes
    r.skipValue(); // 1 psStakePools
    r.skipValue(); // 2 psFutureStakePoolParams
    return readRetiringMap(r);
  }

  /**
   * Re-registrations waiting for the epoch boundary: {@code PState.psFutureStakePoolParams} (field
   * 2), pool-id hex to the {@link FutureStakePool} POOLREAP copies onto the live pool.
   * cardano-ledger {@code a8202cd7f3} ({@code StakePool.hs} {@code EncCBOR StakePoolParams})
   * encodes each value as {@code [id, vrf, (leios key when the encoding version is at least 12),
   * pledge, cost, margin, reward account, owners, relays, metadata]}. A {@code PState} shorter than
   * three fields — synthetic fixtures that predate the field — has nothing to seed.
   *
   * <p>The reward update pays the {@code go} snapshot. SNAP freezes the pre-activation parameters,
   * and Conway runs that SNAP before POOLREAP. Dropping field 2 leaves every later freeze, and
   * therefore every later reward, on the parameters the pool had before the re-registration.
   */
  public static Map<String, FutureStakePool> loadFutureStakePoolParams(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState -> EpochState
    enterAndSkipTo(r, 1); // EpochState    -> LedgerState
    r.readArrayHeader(); // LedgerState = [CertState, UTxOState]
    r.readArrayHeader(); // CertState   = [VState, PState, DState]
    r.skipValue(); // VState
    long arity = r.readArrayHeader(); // PState
    if (arity >= 0 && arity < 3) {
      return Map.of();
    }
    if (arity < 0) {
      int seen = 0;
      while (!r.atBreak()) {
        if (seen == 2) {
          return readFutureParamsMap(r);
        }
        r.skipValue();
        seen++;
      }
      return Map.of();
    }
    r.skipValue(); // 0 psVRFKeyHashes
    r.skipValue(); // 1 psStakePools
    return readFutureParamsMap(r);
  }

  /** {@code psFutureStakePoolParams = {poolId => StakePoolParams}}. */
  private static Map<String, FutureStakePool> readFutureParamsMap(CborReader r) {
    HexFormat hex = HexFormat.of();
    Map<String, FutureStakePool> future = new HashMap<>();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      byte[] poolId = CborSegments.bytes(r.readByteString());
      future.put(hex.formatHex(poolId), readFutureStakePool(r));
    }
    return future;
  }

  /**
   * One {@code StakePoolParams} value. The map key is the pool id; the embedded id (index 0) is the
   * same hash and is not a second identity. An optional Leios key sits between the VRF and the
   * pledge only when the next token is an array or null ({@link
   * PoolParameters#readOptionalLeiosKey}), which is encoding version ≥ 12. The mainnet epoch-652
   * snapshot has no such slot: pledge is an unsigned integer. The reward account is the 29-byte
   * stake address; a credential pair is accepted so a fixture can use either form.
   */
  private static FutureStakePool readFutureStakePool(CborReader r) {
    long len = r.readArrayHeader();
    if (len >= 0 && len < 9) {
      throw new IllegalStateException(
          "StakePoolParams expected at least 9 fields but found " + len);
    }
    int seen = 0;
    r.skipValue(); // 0 pool id (the map key)
    seen++;
    byte[] vrf = CborSegments.bytes(r.readByteString()); // 1
    seen++;
    PoolParameters.LeiosKeySlot leios = PoolParameters.readOptionalLeiosKey(r);
    seen += leios.consumed();
    long pledge = r.readUInt();
    seen++;
    long cost = r.readUInt();
    seen++;
    Ratio margin = readBoundedRatio(r);
    seen++;
    Credential rewardAccount = readFutureRewardAccount(r);
    seen++;
    List<Credential> owners = readOwners(r);
    seen++;
    byte[] rawRelays = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    seen++;
    List<Relay> relays = Relay.decodeList(new CborReader(MemorySegment.ofArray(rawRelays)));
    byte[] rawMetadata = readStrictMaybePoolMetadataWire(r);
    seen++;
    if (len < 0) {
      while (!r.tryReadBreak()) {
        r.skipValue();
      }
    } else {
      for (long i = seen; i < len; i++) {
        r.skipValue();
      }
    }
    PoolParameters params =
        new PoolParameters(pledge, cost, margin, rewardAccount, owners, relays)
            .withRawWire(Optional.of(rawRelays), Optional.of(rawMetadata))
            .withLeiosKey(leios.rawKey());
    return new FutureStakePool(vrf, params);
  }

  /** Reward account of a future-params row: a stake address, or a credential pair. */
  private static Credential readFutureRewardAccount(CborReader r) {
    int major = r.peekMajorType();
    if (major == 2) {
      Credential credential =
          Addresses.rewardAccountCredential(CborSegments.bytes(r.readByteString()));
      if (credential == null) {
        throw new IllegalStateException(
            "psFutureStakePoolParams reward account is not a stake address");
      }
      return credential;
    }
    if (major == 4) {
      return readCredential(r);
    }
    throw new IllegalStateException(
        "psFutureStakePoolParams reward account has major type " + major);
  }

  /**
   * The deposit each pool locked, when this era's {@code StakePoolState} carries it. cardano-ledger
   * {@code a8202cd7f3} refunds {@code spsDeposit} ({@code PoolReap.hs} {@code poolReapTransition}),
   * not the {@code poolDeposit} protocol parameter in force at the boundary.
   *
   * <p>{@code StakePoolState} rows come in three layouts. The mainnet epoch-652 snapshot encodes
   * them as ten fields with no BLS slot: index 1 is the pledge, and {@code spsDeposit} is the uint
   * at index 8, after the eight-field prefix. An eleven-field row inserts the {@code spsBlsKey}
   * byte string at index 1 ({@link #skipSpsBlsKeyIfPresent} skips it only there, told apart from
   * the pledge by its byte-string major type), shifting {@code spsDeposit} to index 9. A shorter
   * array does not carry a deposit (the reap then uses the protocol parameter). Index 1 is not read
   * as a BLS key on a ten-field row: on these bytes it is an unsigned integer, and treating it as a
   * key would shift the pledge. A row whose deposit slot is not a uint contributes no deposit here.
   */
  public static Map<String, Long> loadPoolDeposits(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState -> EpochState
    enterAndSkipTo(r, 1); // EpochState    -> LedgerState
    r.readArrayHeader(); // LedgerState = [CertState, UTxOState]
    r.readArrayHeader(); // CertState   = [VState, PState, DState]
    r.skipValue(); // VState
    long arity = r.readArrayHeader(); // PState
    if (arity >= 0 && arity < 2) {
      return Map.of();
    }
    if (arity < 0) {
      int seen = 0;
      while (!r.atBreak()) {
        if (seen == 1) {
          return readPoolDepositMap(r);
        }
        r.skipValue();
        seen++;
      }
      return Map.of();
    }
    r.skipValue(); // 0 psVRFKeyHashes
    return readPoolDepositMap(r);
  }

  /** {@code psStakePools}, keeping only a pool whose state carries an {@code spsDeposit} uint. */
  private static Map<String, Long> readPoolDepositMap(CborReader r) {
    HexFormat hex = HexFormat.of();
    Map<String, Long> deposits = new HashMap<>();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      byte[] poolId = CborSegments.bytes(r.readByteString());
      Long deposit = readStakePoolDeposit(r);
      if (deposit != null) {
        deposits.put(hex.formatHex(poolId), deposit);
      }
    }
    return deposits;
  }

  /**
   * The uint at index 8 (index 9 when the 11-field row carries {@code spsBlsKey} — SNAP38-1), or
   * {@code null} when this array has no stored deposit. Present zero is stored: the pool locked
   * nothing, and the reap must not substitute today's parameter. Package-visible for the unit test.
   */
  static Long readStakePoolDeposit(CborReader r) {
    long len = r.readArrayHeader();
    if (len >= 0 && len < 9) {
      for (long i = 0; i < len; i++) {
        r.skipValue();
      }
      return null;
    }
    if (len < 0) {
      if (!r.atBreak()) {
        r.skipValue(); // 0 spsVrf
      }
      skipSpsBlsKeyIfPresent(r, len);
      int skipped = 0;
      while (skipped < 7 && !r.atBreak()) {
        r.skipValue(); // pledge..metadata
        skipped++;
      }
      Long deposit = null;
      if (!r.atBreak() && r.peekMajorType() == 0) {
        deposit = r.readUInt();
      }
      while (!r.tryReadBreak()) {
        r.skipValue();
      }
      return deposit;
    }
    r.skipValue(); // 0 spsVrf
    boolean bls = skipSpsBlsKeyIfPresent(r, len);
    for (int i = 0; i < 7; i++) {
      r.skipValue(); // pledge..metadata
    }
    Long deposit = null;
    int seen = bls ? 9 : 8;
    if (r.peekMajorType() == 0) {
      deposit = r.readUInt();
      seen++;
    }
    for (long i = seen; i < len; i++) {
      r.skipValue();
    }
    return deposit;
  }

  /** {@code psRetiring = {poolId => epoch}}. */
  private static Map<String, Long> readRetiringMap(CborReader r) {
    HexFormat hex = HexFormat.of();
    Map<String, Long> retiring = new HashMap<>();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      byte[] poolId = CborSegments.bytes(r.readByteString());
      retiring.put(hex.formatHex(poolId), r.readUInt());
    }
    return retiring;
  }

  /**
   * The <b>current</b> registered pool parameters for every pool — {@code PState → psStakePools →
   * {poolId => StakePoolState}}, the byte-exact source for the N2C {@code GetStakePoolParams} (17)
   * / {@code GetPoolState} (19) replies (cardano-ledger {@code getPoolParameters}/{@code
   * queryPoolState} read {@code psStakePoolParams}, NOT a snapshot). This is what a stock node
   * serves, so it is current — a pool that changed its owners / pledge / metadata after the last
   * epoch boundary is reflected here, whereas the frozen go-snapshot reward-state row ({@link
   * #readPoolParams}) is up to ~2 epochs stale (the #98 owners divergence: pool {@code 00e562b4…}
   * gained an owner the go-snapshot had not yet frozen).
   *
   * <p>Each {@code StakePoolState} is {@code [spsVrf(0), spsPledge(1), spsCost(2), spsMargin(3),
   * spsRewardAccount(4) = Credential [credKind, hash], spsOwners(5) = 258(set<keyhash>),
   * spsRelays(6), spsMetadata(7), …]} — or the same with the {@code spsBlsKey} byte string inserted
   * at index 1 on an eleven-field row ({@link #skipSpsBlsKeyIfPresent}), so {@code spsRelays} reads
   * at index 6 or 7 and {@code spsMetadata} at index 7 or 8. The trailing fields past {@code
   * spsMetadata} — the {@code spsDeposit} uint at index 8 (9 past the key) plus a future-params set
   * — are skipped. The verbatim {@code spsRelays}/{@code spsMetadata} sub-CBOR is attached via
   * {@link PoolParameters#withRawWire} so the relays + metadata reply fields are byte-identical
   * too. Keyed by pool-id hex.
   */
  public static Map<String, PoolParameters> loadCurrentPoolParameters(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    boolean v3 = walkToNewEpochState(r);
    enterEpochState(r, v3); // NewEpochState -> EpochState
    enterAndSkipTo(r, 1); // EpochState    -> LedgerState
    r.readArrayHeader(); // LedgerState = [CertState, UTxOState]
    r.readArrayHeader(); // CertState   = [VState, PState, DState]
    r.skipValue(); // VState (index 0)
    r.readArrayHeader(); // PState = [psVRFKeyHashes, psStakePools, …]
    r.skipValue(); // psVRFKeyHashes (index 0)
    HexFormat hex = HexFormat.of();
    Map<String, PoolParameters> out = new HashMap<>();
    long n = r.readMapHeader(); // psStakePools = {poolId => StakePoolState}
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      byte[] poolId = CborSegments.bytes(r.readByteString());
      out.put(hex.formatHex(poolId), readStakePoolStateParams(r));
    }
    return out;
  }

  /**
   * ZD133: skip the remaining fields of a {@code StakePoolState} row whose first {@code consumed}
   * fields were read. A definite row skips up to its declared {@code len}; an indefinite one
   * ({@code len < 0}, the array-header sentinel) runs to its break. A definite-only loop left the
   * reader inside the row, so the caller's map walk read the next field as the next pool id.
   */
  private static void skipRowTail(CborReader r, long len, long consumed) {
    if (len < 0) {
      while (!r.tryReadBreak()) {
        r.skipValue();
      }
      return;
    }
    for (long i = consumed; i < len; i++) {
      r.skipValue();
    }
  }

  /**
   * SNAP38-1: skip the {@code spsBlsKey} slot ({@code StrictMaybe BlsKeyState}, {@code []} or
   * {@code [blsKeyState]}, major type 4) at index 1 when the 11-field {@code StakePoolState}
   * encoding carries it. The pinned {@code cardano-ledger} {@code StakePoolState} is {@code
   * [spsVrf, spsBlsKey, spsPledge, spsCost, spsMargin, spsRewardAccount, spsOwners, spsRelays,
   * spsMetadata, spsDeposit, ...]}; the 10-field Conway row has no slot 1 array (index 1 is the
   * {@code spsPledge} uint), and short rows behave the same. Indefinite rows are judged by the
   * slot's type alone. Returns whether a slot was skipped.
   */
  private static boolean skipSpsBlsKeyIfPresent(CborReader r, long len) {
    if ((len >= 11 || len < 0) && !r.atBreak() && r.peekMajorType() == 4) {
      r.skipValue(); // 1 spsBlsKey
      return true;
    }
    return false;
  }

  /**
   * Decode one current {@code StakePoolState} into a byte-exact {@link PoolParameters}: pledge,
   * cost, margin, reward-account credential, owners, and the verbatim relays + metadata sub-CBOR
   * (so the N2C reply re-emits fields 8/9 unchanged). The leading {@code spsVrf} (index 0) and any
   * trailing fields past {@code spsMetadata} (a deposit + future-params set) are skipped.
   */
  static PoolParameters readStakePoolStateParams(CborReader r) {
    long len = r.readArrayHeader();
    r.skipValue(); // 0 spsVrf
    boolean bls = skipSpsBlsKeyIfPresent(r, len);
    long pledge = r.readUInt(); // 1 (2 when spsBlsKey is present)
    long cost = r.readUInt(); // 2
    Ratio margin = readBoundedRatio(r); // 3 margin (UnitInterval, tag 30)
    Credential rewardAccount = readCredential(r); // 4 spsRewardAccount = [credKind, hash]
    List<Credential> owners = readOwners(r); // 5 spsOwners = 258(set<keyhash>)
    byte[] rawRelays = r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // 6 spsRelays (verbatim)
    byte[] rawMetadata = readStrictMaybePoolMetadataWire(r); // 7 spsMetadata → wire form
    // SNAP38-1: the trailing loop counts from the 10-field deposit index; with spsBlsKey every
    // index shifts by one, so it starts one later (the array bound `len` is unchanged).
    skipRowTail(r, len, bls ? 9 : 8); // trailing deposit / future-params set
    return new PoolParameters(pledge, cost, margin, rewardAccount, owners, List.of())
        .withRawWire(java.util.Optional.of(rawRelays), java.util.Optional.of(rawMetadata));
  }

  /**
   * Decode the snapshot's per-pool reward-state row. Two shapes exist, selected ONLY by the row's
   * own declared arity (never guessed from a value's type) — see {@link #readSnapshotPoolRow}: the
   * live-network (mainnet/preview/preprod) Conway shape, 10 fields, {@code [stake, relativeStake,
   * owners, otherStake, vrf, pledge, cost, margin, _, rewardAccount]}; and the Leios prototype
   * shape (cardano-ledger {@code d93c6546}, {@code w38a}), 11 fields, with {@code spssBlsKey}
   * inserted before {@code pledge}. Only the reward-relevant fields are kept; the pre-computed
   * stake and relative-stake are recomputed from the combined stake map, so they are skipped.
   */
  private static PoolParameters readPoolParams(CborReader r) {
    PoolParameters params = readSnapshotPoolRow(r).params();
    if (params == null) {
      // Short of the reward-relevant tail. This loader's contract is the full row, so fail as the
      // decode always did rather than hand back a null the caller would store in its map.
      throw new IllegalStateException("snapshot pool row carries no reward parameters");
    }
    return params;
  }

  /** One snapshot reward-state row: its VRF key hash and its reward-relevant parameters. */
  private record SnapshotPoolRow(byte[] vrfKeyHash, PoolParameters params) {}

  /** The field count a snapshot reward-state row needs before it carries reward parameters. */
  private static final int POOL_ROW_REWARD_FIELDS = 10;

  /**
   * The field count of cardano-ledger {@code d93c6546}'s {@code StakePoolSnapShot} — the Leios
   * {@code prototype-2026w38a} ledger pin (WS69 / WS61 decision 2). {@code SnapShots.hs:260-291}
   * (record) and {@code :280-291} ({@code instance EncCBOR}, {@code encodeListLen 11}) insert
   * {@code spssBlsKey :: StrictMaybe BlsKeyState} between {@code spssVrf} (4) and {@code
   * spssPledge}, shifting every field from {@code pledge} on by one and renaming the index-9/10
   * tail from {@code [_, rewardAccount]} to {@code [numDelegators, accountId]}: {@code [stake,
   * stakeRatio, selfDelegatedOwners, selfDelegatedOwnersStake, vrf, blsKey, pledge, cost, margin,
   * numDelegators, accountId]}.
   */
  private static final int W38A_POOL_ROW_FIELDS = 11;

  /**
   * Decode one snapshot reward-state row, keeping BOTH projections its callers need — the VRF key
   * hash (index 4, the frozen pool set) and the reward-relevant parameters. A single decoder, so
   * the two cannot drift apart; {@link #readPoolParams} documents the field layout.
   *
   * <p>A row declaring fewer than {@value #POOL_ROW_REWARD_FIELDS} fields yields its VRF key hash
   * and {@code null} parameters. The real snapshot's row always carries at least ten (this is the
   * decoder {@link #loadPoolParameters} has always run over the stored bytes), but the reward tail
   * must not be able to cost the caller the pool SET that sits before it.
   *
   * <p>Past that short-row allowance, the row's arity — the array-header count, not a peek at any
   * field's CBOR type — picks exactly one of the two known shapes {@link #readPoolParams}
   * documents. {@value #W38A_POOL_ROW_FIELDS} fields decodes the Leios {@code w38a} shape and
   * carries the frozen {@code spssBlsKey} into the returned {@link PoolParameters} via {@link
   * PoolParameters#withLeiosKey} — the same field node-app's {@code
   * LeiosLedgerCertVerifier.frozenKeyLookup} already reads off a frozen row to key the Leios
   * committee (C2), so a w38a bootstrap snapshot now reaches that path instead of nulling the whole
   * frozen pool map (WS61 finding 2). Any OTHER arity is a shape this loader does not know; it
   * fails loudly, naming the offset and the arity found, rather than silently misreading a field
   * under either known layout — the caller ({@link #readSnapshotPoolRows}) already logs that
   * exception's message when it degrades to the live-registration fallback.
   */
  private static SnapshotPoolRow readSnapshotPoolRow(CborReader r) {
    long rowOffset = r.position();
    long len = r.readArrayHeader();
    r.skipValue(); // 0 pool stake (recomputed from the combined stake map)
    r.skipValue(); // 1 relative stake (rational over active stake)
    List<Credential> owners = readOwners(r); // 2 owners (set of stake key hashes)
    r.skipValue(); // 3 other stake measure
    byte[] vrfKeyHash = CborSegments.bytes(r.readByteString()); // 4 vrf key hash
    if (len >= 0 && len < POOL_ROW_REWARD_FIELDS) {
      for (long i = 5; i < len; i++) {
        r.skipValue();
      }
      return new SnapshotPoolRow(vrfKeyHash, null);
    }
    if (len == W38A_POOL_ROW_FIELDS) {
      Optional<byte[]> leiosKey = readSnapshotBlsKeySlot(r); // 5 spssBlsKey
      long pledge = r.readUInt(); // 6
      long cost = r.readUInt(); // 7
      Ratio margin = readBoundedRatio(r); // 8 margin (UnitInterval, tag 30)
      r.skipValue(); // 9 numDelegators
      Credential accountId = readCredential(r); // 10 accountId [tag, hash]
      return new SnapshotPoolRow(
          vrfKeyHash,
          new PoolParameters(pledge, cost, margin, accountId, owners).withLeiosKey(leiosKey));
    }
    if (len != POOL_ROW_REWARD_FIELDS) {
      throw new IllegalStateException(
          "snapshot pool row has unrecognised arity "
              + len
              + " at offset "
              + rowOffset
              + " (known shapes: "
              + POOL_ROW_REWARD_FIELDS
              + "-field live-network, "
              + W38A_POOL_ROW_FIELDS
              + "-field Leios w38a)");
    }
    long pledge = r.readUInt(); // 5
    long cost = r.readUInt(); // 6
    Ratio margin = readBoundedRatio(r); // 7 margin (UnitInterval, tag 30)
    r.skipValue(); // 8
    Credential rewardAccount = readCredential(r); // 9 reward account [tag, hash]
    return new SnapshotPoolRow(
        vrfKeyHash, new PoolParameters(pledge, cost, margin, rewardAccount, owners));
  }

  /**
   * Decode the w38a {@code spssBlsKey} slot into the verbatim {@code [bstr96, bstr48]} bytes bean
   * already models as {@link PoolParameters#rawLeiosKey()}.
   *
   * <p>Verified at cardano-ledger {@code d93c6546}. The generic {@code StrictMaybe} instance
   * ({@code libs/cardano-ledger-binary/.../Encoding/Encoder.hs:331-334}, {@code encodeStrictMaybe})
   * encodes {@code SNothing} as {@code encodeListLen 0} and {@code SJust x} as {@code encodeListLen
   * 1 <> encCBOR x} — never the CBOR-null form a {@code Maybe} would use. {@code BlsKeyState}
   * ({@code libs/cardano-ledger-core/.../State/StakePool.hs:532-556}) is the 2-field record {@code
   * [bksKey :: BlsKey, bksRegisteredIn :: EpochNo]}; {@code BlsKey} ({@code :461-465}) is {@code
   * encodeListLen 2 <> encodeFixedSized blsPubKey <> encodeFixedSized blsPossessionProof} —
   * byte-identical to the {@code [bstr96, bstr48]} shape {@link
   * PoolParameters#readOptionalLeiosKey} already captures off a registration cert, so the inner
   * array is captured verbatim with {@link CborReader#readRawItem} and validated the same way
   * ({@link PoolParameters#requireWellFormedLeiosKey}).
   *
   * <p>{@code bksRegisteredIn} is read and discarded: a bootstrap-loaded state has no live-folded
   * registration history for the committee builder's key-age check to compare against, and that
   * check already treats an unknown stamp as not-expired (node-app's {@code
   * LeiosLedgerCertVerifier.frozenKeyLookup}) — the key only needs to be present for the frozen
   * committee to see it.
   */
  private static Optional<byte[]> readSnapshotBlsKeySlot(CborReader r) {
    long offset = r.position();
    long n = r.readArrayHeader(); // StrictMaybe: 0 = SNothing, 1 = SJust
    if (n == 0) {
      return Optional.empty();
    }
    if (n != 1) {
      throw new IllegalStateException(
          "w38a spssBlsKey slot must be a 0- or 1-element array (StrictMaybe), got "
              + n
              + " at offset "
              + offset);
    }
    long bksLen = r.readArrayHeader(); // BlsKeyState = [bksKey, bksRegisteredIn]
    if (bksLen != 2) {
      throw new IllegalStateException(
          "w38a BlsKeyState must be a 2-element array, got " + bksLen + " at offset " + offset);
    }
    byte[] blsKey =
        r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // bksKey = BlsKey = [bstr96, bstr48]
    PoolParameters.requireWellFormedLeiosKeyForActiveGeneration(blsKey);
    r.skipValue(); // bksRegisteredIn (EpochNo)
    return Optional.of(blsKey);
  }

  /** Owners: a set (tag 258 or a plain array) of 28-byte stake key hashes. */
  private static List<Credential> readOwners(CborReader r) {
    if (r.peekMajorType() == 6) {
      ConwayCbor.requireSetTag258(r); // a present set tag must be 258 (T107/ZD132)
    }
    List<Credential> owners = new ArrayList<>();
    long n = r.readArrayHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      owners.add(new Credential(false, CborSegments.bytes(r.readByteString())));
    }
    return owners;
  }

  /**
   * Read one {@code poolId => IndividualPoolStake} map entry.
   *
   * <p><b>Forward compatible by construction.</b> {@code IndividualPoolStake} is {@code
   * [relativeStake, totalStake, vrf]} today, but cardano-ledger's Leios work adds a 4th field
   * {@code individualPoolStakeBls :: StrictMaybe LeiosKey} (encoder switches to {@code
   * encodeListLen 4}; see ouroboros-leios#1010 / cardano-ledger#5988). Read the declared length and
   * <b>drain whatever we do not model</b>: without it the extra item is left on the stream, the
   * next map entry misreads, and the whole {@code nesPd} decode corrupts silently — a
   * consensus-critical σ input. Same idiom as {@link #readPoolParams} (which already drains its
   * optional tail); the trailing fields carry no data bean uses today.
   *
   * <p>Handles the indefinite-length encoding too ({@code readArrayHeader} returns a negative
   * length), in which case the drain runs to the break marker.
   */
  private static PoolDistribution.PoolStake readPoolStake(CborReader r) {
    byte[] poolId = CborSegments.bytes(r.readByteString());
    long len = r.readArrayHeader(); // [relativeStake, totalStake, vrf, (bls)?]
    r.readTag(); // 30 (Rational)
    r.readArrayHeader(); // [numerator, denominator]
    long numerator = r.readUInt();
    long denominator = r.readUInt();
    if (denominator == 0) {
      throw new IllegalStateException("pool stake rational has zero denominator");
    }
    // ZD134: readUInt returns a uint64 at or above 2^63 as a NEGATIVE long. Ratio would then negate
    // both terms and flip the sigma's sign, so a pool would be false-rejected by the leader check.
    // Lovelace tops out near 2^55, so no real snapshot gets here: refuse, never wrap.
    if (numerator < 0 || denominator < 0) {
      throw new IllegalStateException(
          "pool stake rational term "
              + Long.toUnsignedString(numerator < 0 ? numerator : denominator)
              + " exceeds the signed 64-bit range");
    }
    long totalStake = r.readUInt();
    byte[] vrf = CborSegments.bytes(r.readByteString());
    if (len < 0) {
      while (!r.tryReadBreak()) {
        r.skipValue();
      }
    } else {
      for (long i = 3; i < len; i++) {
        r.skipValue();
      }
    }
    return new PoolDistribution.PoolStake(poolId, vrf, numerator, denominator, totalStake);
  }

  /** Enter the array the reader is positioned at and skip to element {@code index}. */
  private static void enterAndSkipTo(CborReader r, int index) {
    r.readArrayHeader();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
  }

  /**
   * Whether {@code tablesFile} belongs to a snapshot-encoding-v3 snapshot — the sibling {@code
   * state} file's version element is {@code >= 3} — and so carries cardano-node 12.0.0's
   * sequential {@code packMultiAssetM} CompactValue rep instead of the legacy flat rep (see
   * {@link MaryCompactValue}). A {@code tables} file with no sibling {@code state} (a spun-off
   * copy, a synthetic fixture) reads as legacy v1/v2, the safe default every two-argument
   * overload already had. A sibling {@code state} that exists but does not parse fails closed:
   * silently falling back to the legacy layout would misdecode every multi-asset output.
   */
  public static boolean tablesEncodingV3(Path tablesFile) {
    Path state = tablesFile.resolveSibling("state");
    if (!Files.isRegularFile(state)) {
      return false;
    }
    try (Arena arena = Arena.ofConfined();
        FileChannel channel = FileChannel.open(state, StandardOpenOption.READ)) {
      MemorySegment segment = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
      CborReader r = new CborReader(segment);
      r.readArrayHeader(); // [snapshotEncodingVersion, payload]
      return r.readUInt() >= 3;
    } catch (IOException | RuntimeException e) {
      throw new IllegalStateException(
          "reading snapshot encoding version from sibling state " + state + " failed", e);
    }
  }

  /** Load the snapshot UTxO with the testnet network id (Preview/Preprod); see the overload. */
  public static Map<Transaction.Input, UtxoEntry> loadUtxo(Path tvarFile) {
    return loadUtxo(tvarFile, 0);
  }

  /**
   * Load the snapshot UTxO into an on-heap {@code Map}. {@code networkId} (0 testnet / 1 mainnet)
   * fills the reconstructed base-address header for the compact ada-only TxOut forms (tags 2/3); it
   * does not affect the credential or the reference script. Each entry is the full {@link
   * UtxoEntry} — including the datum option and the tag-5 reference script — decoded the same way
   * the live block path does (see {@link MemPackTxOut#toUtxoEntry}).
   */
  public static Map<Transaction.Input, UtxoEntry> loadUtxo(Path tvarFile, int networkId) {
    boolean compactValueV3 = tablesEncodingV3(tvarFile);
    try (Arena arena = Arena.ofConfined();
        FileChannel channel = FileChannel.open(tvarFile, StandardOpenOption.READ)) {
      MemorySegment segment = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
      CborReader r = new CborReader(segment);
      r.readArrayHeader(); // array(1) wrapping the map
      long entries = r.readMapHeader();
      int capacity =
          entries >= 0
              ? (int) Math.min((long) (entries / 0.75) + 1, Integer.MAX_VALUE - 8)
              : 1 << 22;
      Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>(capacity);
      if (entries < 0) {
        while (!r.tryReadBreak()) {
          addEntry(r, utxo, networkId, compactValueV3);
        }
      } else {
        for (long i = 0; i < entries; i++) {
          addEntry(r, utxo, networkId, compactValueV3);
        }
      }
      return utxo;
    } catch (IOException e) {
      throw new IllegalStateException("reading UTxO table " + tvarFile + " failed", e);
    }
  }

  private static void addEntry(
      CborReader r, Map<Transaction.Input, UtxoEntry> utxo, int networkId, boolean compactValueV3) {
    byte[] key = CborSegments.bytes(r.readByteString()); // MemPack TxIn
    MemorySegment value = r.readByteString(); // MemPack TxOut (zero-copy slice)
    // The full TxOut decode (coin + credential + value + datum + reference script), identical to
    // the live block path — a pre-snapshot reference script is no longer dropped (TX-10).
    utxo.put(
        txIn(key),
        MemPackTxOut.toUtxoEntry(
            value, networkId, PlutusLanguageTag.SnapshotEra.CONWAY, compactValueV3));
  }

  /**
   * Decode a MemPack TxIn key to a {@link Transaction.Input}. The reference layout is
   * ouroboros-consensus {@code BigEndianTxIn}: the 32 raw tx-id bytes ({@code PackedBytes32}) then
   * the {@code Word16} {@code TxIx} byte-swapped to big-endian, so exactly 34 bytes. The table
   * codec unpacks it with {@code unpackMonadFail}, which fails on a short key and on leftover
   * bytes. A real preview snapshot (3,196,082 keys) has only 34-byte keys.
   *
   * <p>Any other length is refused (L-SNAP): a short key used to be zero-padded into a real-looking
   * tx id, and extra bytes were folded into the index.
   */
  private static Transaction.Input txIn(byte[] key) {
    if (key.length != REFERENCE_TXIN_BYTES) {
      throw new IllegalStateException(
          "MemPack TxIn key must be " + REFERENCE_TXIN_BYTES + " bytes, got " + key.length);
    }
    byte[] txId = Arrays.copyOf(key, TXID_BYTES);
    long index = 0;
    for (int i = TXID_BYTES; i < key.length; i++) {
      index = (index << 8) | (key[i] & 0xFF); // big-endian TxIx
    }
    return new Transaction.Input(txId, index);
  }

  private static final int TXID_BYTES = 32;

  /** {@code BigEndianTxIn}: a 32-byte tx id and a 2-byte big-endian {@code TxIx}. */
  private static final int REFERENCE_TXIN_BYTES = TXID_BYTES + 2;

  /**
   * A snapshot UTxO surfaced for indexing: its {@code input}, the raw CIP-19 {@code address} bytes,
   * and the fully-decoded {@code entry}. The address is the part {@link #loadUtxo}'s {@link
   * UtxoEntry} (payment/stake credentials) discards but a Kupo-style index stores verbatim.
   */
  @FunctionalInterface
  public interface UtxoVisitor {
    /**
     * {@code address}/the entry's arrays are caller-owned copies; the segment they came from is
     * gone after return.
     */
    void accept(Transaction.Input input, byte[] address, UtxoEntry entry);
  }

  /**
   * Stream every snapshot UTxO — {@code (input, raw CIP-19 address, full entry)} — from a UTxO-HD
   * {@code tables/tvar} file <b>without materialising the whole {@code Map}</b>, so an indexer can
   * fold millions of entries with a bounded heap. Same file layout and per-entry decode as {@link
   * #loadUtxo}, but also surfaces the raw address via {@link MemPackTxOut#addressOf} (lossless,
   * including Byron/bootstrap and pointer addresses, which credentials cannot reconstruct). The
   * memory-mapped segment is confined to this call; a visitor that retains the address must copy it
   * (it already receives a fresh array). Returns the number of entries visited.
   */
  public static long forEachUtxo(Path tvarFile, int networkId, UtxoVisitor visitor) {
    boolean compactValueV3 = tablesEncodingV3(tvarFile);
    try (Arena arena = Arena.ofConfined();
        FileChannel channel = FileChannel.open(tvarFile, StandardOpenOption.READ)) {
      MemorySegment segment = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
      CborReader r = new CborReader(segment);
      r.readArrayHeader(); // array(1) wrapping the map
      long entries = r.readMapHeader();
      long count = 0;
      if (entries < 0) { // indefinite-length map
        while (!r.tryReadBreak()) {
          visitOne(r, networkId, visitor, compactValueV3);
          count++;
        }
      } else {
        for (long i = 0; i < entries; i++) {
          visitOne(r, networkId, visitor, compactValueV3);
          count++;
        }
      }
      return count;
    } catch (IOException e) {
      throw new IllegalStateException("reading UTxO table " + tvarFile + " failed", e);
    }
  }

  private static void visitOne(
      CborReader r, int networkId, UtxoVisitor visitor, boolean compactValueV3) {
    byte[] key = CborSegments.bytes(r.readByteString()); // MemPack TxIn
    MemorySegment value = r.readByteString(); // MemPack TxOut (zero-copy slice)
    visitor.accept(
        txIn(key),
        MemPackTxOut.addressOf(value, networkId),
        MemPackTxOut.toUtxoEntry(
            value, networkId, PlutusLanguageTag.SnapshotEra.CONWAY, compactValueV3));
  }
}
