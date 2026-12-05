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

import static com.zw3rk.bean.ledger.conway.StockCbor.BYTES;
import static com.zw3rk.bean.ledger.conway.StockCbor.BYTES_ORDER;
import static com.zw3rk.bean.ledger.conway.StockCbor.CREDENTIAL_ORDER;
import static com.zw3rk.bean.ledger.conway.StockCbor.INT;
import static com.zw3rk.bean.ledger.conway.StockCbor.RATIONAL;
import static com.zw3rk.bean.ledger.conway.StockCbor.TEXT;
import static com.zw3rk.bean.ledger.conway.StockCbor.UINT;
import static com.zw3rk.bean.ledger.conway.StockCbor.UINT_ORDER;
import static com.zw3rk.bean.ledger.conway.StockCbor.list;
import static com.zw3rk.bean.ledger.conway.StockCbor.map;
import static com.zw3rk.bean.ledger.conway.StockCbor.nullable;
import static com.zw3rk.bean.ledger.conway.StockCbor.rec;
import static com.zw3rk.bean.ledger.conway.StockCbor.set;
import static com.zw3rk.bean.ledger.conway.StockCbor.sum;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.ledger.conway.StockCbor.Shape;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;

/**
 * The stock node's encoding of the ledger values bean serves over N2C from held bytes (WS80):
 * governance proposals ({@code GetProposals}), protocol parameters ({@code GetCurrentPParams}) and
 * pool parameters ({@code GetStakePoolParams}, {@code GetPoolState}). Each is a {@link Shape} built
 * from the stock encoders, cited per type; {@link StockCbor} has the shared rules.
 *
 * <p>Citations are cardano-ledger {@code a8202cd7f3} unless marked {@code d93c6546} (the Leios pin,
 * for the Dijkstra-only parameters bean serves on magic-164) or {@code 505fa722} (rc-2026w41, whose
 * eight added parameters are served only under {@link LeiosPrototype#W42}).
 */
public final class StockShapes {

  private StockShapes() {}

  /** {@code GovActionId = [tx_id, index]} ({@code Conway/Governance/Procedures.hs:191-196}). */
  public static final Shape GOV_ACTION_ID = rec(BYTES, UINT);

  /**
   * {@code Anchor = [url, data_hash]} ({@code
   * libs/cardano-ledger-core/.../BaseTypes.hs:1013-1018}).
   */
  public static final Shape ANCHOR = rec(TEXT, BYTES);

  /**
   * {@code Credential = [0, keyhash] / [1, scripthash]} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:322-325}).
   */
  public static final Shape CREDENTIAL = sum(new Shape[] {BYTES}, new Shape[] {BYTES});

  /**
   * {@code ProtVer = [major, minor]} ({@code CBORGroup}, {@code BaseTypes.hs:214}, {@code :240}).
   */
  public static final Shape PROTOCOL_VERSION = rec(UINT, UINT);

  /**
   * {@code ExUnits = [mem, steps]} ({@code
   * libs/cardano-ledger-core/.../Plutus/ExUnits.hs:205-206}).
   */
  public static final Shape EX_UNITS = rec(UINT, UINT);

  /** {@code Prices = [mem, steps]}, two rationals ({@code ExUnits.hs:232-233}). */
  public static final Shape PRICES = rec(RATIONAL, RATIONAL);

  /**
   * {@code CostModels}: {@code Map Word8 [Int64]}, each list in the {@code encodeList} form —
   * indefinite above 23 parameters ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/
   * CostModels.hs:446-451}, {@code :470-471}; {@code EncCBOR [a]}, {@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/EncCBOR.hs:300-301}).
   */
  public static final Shape COST_MODELS = map(UINT, list(INT), UINT_ORDER);

  /** {@code PoolVotingThresholds}: five unit intervals ({@code Conway/PParams.hs:358-365}). */
  public static final Shape POOL_VOTING_THRESHOLDS =
      rec(RATIONAL, RATIONAL, RATIONAL, RATIONAL, RATIONAL);

  /** {@code DRepVotingThresholds}: ten unit intervals ({@code Conway/PParams.hs:507-519}). */
  public static final Shape DREP_VOTING_THRESHOLDS =
      rec(
          RATIONAL, RATIONAL, RATIONAL, RATIONAL, RATIONAL, RATIONAL, RATIONAL, RATIONAL, RATIONAL,
          RATIONAL);

  /**
   * The parameter types by update tag. Conway: {@code eras/shelley/.../Shelley/PParams.hs:340-498}
   * (0–11, 16), {@code Babbage/PParams.hs:406-412} (17), {@code Alonzo/PParams.hs:656-690} (18–24,
   * to {@code :716}), {@code Conway/PParams.hs:1267-1345} (25–33). Dijkstra adds 34–48 ({@code
   * d93c6546} {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:661-870}, types
   * {@code :1082-1142}: {@code MaxPledgeLeverage} is a nullable non-negative interval, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:369-379}).
   */
  private static final Map<Integer, Shape> PARAMETER_BY_TAG = parameters();

  private static Map<Integer, Shape> parameters() {
    Map<Integer, Shape> p = new TreeMap<>();
    for (int tag : new int[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 16, 17, 22, 23, 24, 27, 28, 29, 30, 31}) {
      p.put(tag, UINT); // Coin / CompactForm Coin / CoinPerByte / Word16 / Word32 / EpochInterval
    }
    p.put(32, UINT); // dRepActivity, EpochInterval
    for (int tag : new int[] {9, 10, 11, 33}) {
      p.put(tag, RATIONAL); // a0, rho, tau, minFeeRefScriptCostPerByte
    }
    p.put(18, COST_MODELS);
    p.put(19, PRICES);
    p.put(20, EX_UNITS);
    p.put(21, EX_UNITS);
    p.put(25, POOL_VOTING_THRESHOLDS);
    p.put(26, DREP_VOTING_THRESHOLDS);
    // Dijkstra (d93c6546)
    for (int tag : new int[] {34, 35, 36, 40, 41, 42, 43, 45, 46, 48}) {
      p.put(tag, UINT); // Word32 / NonZero Word32 / Milliseconds32 / Word16
    }
    p.put(37, RATIONAL); // refScriptCostMultiplier, PositiveInterval
    p.put(38, nullable(RATIONAL)); // maxPledgeLeverage
    p.put(39, RATIONAL); // minPoolMargin
    p.put(44, RATIONAL); // leiosQuorumStakeThreshold
    p.put(47, EX_UNITS); // maxEndorserBlockExUnits
    return p;
  }

  /**
   * {@code PParamsUpdate}: a definite map of the present parameters in field order ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:248-259}).
   */
  public static final Shape PPARAMS_UPDATE = StockCbor.keyed(PARAMETER_BY_TAG);

  /** {@code Constitution = [anchor, script_hash / null]} ({@code Procedures.hs:1048-1053}). */
  public static final Shape CONSTITUTION = rec(ANCHOR, nullable(BYTES));

  private static final Shape PREVIOUS = nullable(GOV_ACTION_ID); // encodeNullStrictMaybe

  /**
   * {@code GovAction} ({@code Procedures.hs:979-997}): ParameterChange 0, HardForkInitiation 1,
   * TreasuryWithdrawals 2 ({@code Map AccountAddress Coin}), NoConfidence 3, UpdateCommittee 4
   * ({@code Set} and {@code Map} keyed by cold credential, a unit interval), NewConstitution 5,
   * InfoAction 6.
   */
  public static final Shape GOV_ACTION =
      sum(
          new Shape[] {PREVIOUS, PPARAMS_UPDATE, nullable(BYTES)},
          new Shape[] {PREVIOUS, PROTOCOL_VERSION},
          new Shape[] {map(BYTES, UINT, StockCbor.ACCOUNT_ADDRESS_ORDER), nullable(BYTES)},
          new Shape[] {PREVIOUS},
          new Shape[] {
            PREVIOUS,
            set(CREDENTIAL, CREDENTIAL_ORDER),
            map(CREDENTIAL, UINT, CREDENTIAL_ORDER),
            RATIONAL
          },
          new Shape[] {PREVIOUS, CONSTITUTION},
          new Shape[] {});

  /**
   * {@code ProposalProcedure = [deposit, return_address, gov_action, anchor]} ({@code
   * Procedures.hs:574-581}).
   */
  public static final Shape PROPOSAL_PROCEDURE = rec(UINT, BYTES, GOV_ACTION, ANCHOR);

  /**
   * {@code OSet ProposalProcedure}: tag 258 (optional on input) over the sequence in insertion
   * order ({@code Procedures.hs:574-581}, {@code Data.OSet.Strict}).
   */
  public static final Shape PROPOSAL_PROCEDURES = StockCbor.oset(PROPOSAL_PROCEDURE);

  /**
   * {@code Voter} ({@code Conway/Governance/Procedures.hs:166-184}): {@code CommitteeHotCredential
   * 0/1}, {@code DRepCredential 2/3}, {@code StakePoolKeyHash 4}.
   */
  public static final Shape VOTER =
      sum(
          new Shape[] {BYTES},
          new Shape[] {BYTES},
          new Shape[] {BYTES},
          new Shape[] {BYTES},
          new Shape[] {BYTES});

  /**
   * {@code Voter} keys ({@code Procedures.hs:86-93}): derived {@code Ord} orders {@code
   * CommitteeVoter} before {@code DRepVoter} before {@code StakePoolVoter}, and within {@code
   * Credential} puts {@code ScriptHashObj} before {@code KeyHashObj}, so tags sort {@code 1, 0, 3,
   * 2, 4}, then the 28-byte hash.
   */
  public static final Comparator<byte[]> VOTER_ORDER =
      (a, b) -> {
        CborReader ra = new CborReader(MemorySegment.ofArray(a));
        CborReader rb = new CborReader(MemorySegment.ofArray(b));
        ra.readArrayHeader();
        rb.readArrayHeader();
        int byTag = Integer.compare(voterRank((int) ra.readUInt()), voterRank((int) rb.readUInt()));
        return byTag != 0
            ? byTag
            : Arrays.compareUnsigned(
                CborSegments.bytes(ra.readByteString()), CborSegments.bytes(rb.readByteString()));
      };

  private static int voterRank(int tag) {
    return switch (tag) {
      case 1 -> 0;
      case 0 -> 1;
      case 3 -> 2;
      case 2 -> 3;
      default -> 4;
    };
  }

  /**
   * {@code GovActionId} keys ({@code [tx_id, index]}): derived {@code Ord} orders by the 32-byte
   * transaction id, then the index ({@code Procedures.hs:111-116}).
   */
  public static final Comparator<byte[]> GOV_ACTION_ID_ORDER =
      (a, b) -> {
        CborReader ra = new CborReader(MemorySegment.ofArray(a));
        CborReader rb = new CborReader(MemorySegment.ofArray(b));
        ra.readArrayHeader();
        rb.readArrayHeader();
        int byTx =
            Arrays.compareUnsigned(
                CborSegments.bytes(ra.readByteString()), CborSegments.bytes(rb.readByteString()));
        return byTx != 0 ? byTx : Long.compareUnsigned(ra.readUInt(), rb.readUInt());
      };

  /** {@code VotingProcedure = [vote, anchor?]} ({@code Procedures.hs:500-505}). */
  public static final Shape VOTING_PROCEDURE = rec(UINT, nullable(ANCHOR));

  /**
   * {@code VotingProcedures = Map Voter (Map GovActionId VotingProcedure)} ({@code
   * Procedures.hs:527-534}).
   */
  public static final Shape VOTING_PROCEDURES =
      map(VOTER, map(GOV_ACTION_ID, VOTING_PROCEDURE, GOV_ACTION_ID_ORDER), VOTER_ORDER);

  /** {@code Withdrawals = Map AccountAddress Coin} ({@code Core/TxCert.hs}). */
  public static final Shape WITHDRAWALS = map(BYTES, UINT, StockCbor.ACCOUNT_ADDRESS_ORDER);

  /** {@code WitVKey = [vkey, signature]} ({@code Keys/WitVKey.hs:134-138}). */
  public static final Shape VKEYWITNESS = rec(BYTES, BYTES);

  /** {@code BootstrapWitness = [vkey, signature, chain_code, attributes]}. */
  public static final Shape BOOTSTRAP_WITNESS = rec(BYTES, BYTES, BYTES, BYTES);

  /**
   * {@code GovActionState = [id, committee_votes, drep_votes, pool_votes, procedure, proposed_in,
   * expires_after]} ({@code Procedures.hs:336-346}); votes are {@code encodeEnum} codes keyed by
   * credential (committee, DRep) and by pool key hash.
   */
  public static final Shape GOV_ACTION_STATE =
      rec(
          GOV_ACTION_ID,
          map(CREDENTIAL, UINT, CREDENTIAL_ORDER),
          map(CREDENTIAL, UINT, CREDENTIAL_ORDER),
          map(BYTES, UINT, BYTES_ORDER),
          PROPOSAL_PROCEDURE,
          UINT,
          UINT);

  /** The positional types of Conway's 31 parameters ({@code Conway/PParams.hs:863-895}). */
  private static final Shape[] CONWAY_PPARAMS = {
    UINT,
    UINT,
    UINT,
    UINT,
    UINT,
    UINT,
    UINT,
    UINT,
    UINT, // 0-8: fees, sizes, deposits, eMax, nOpt
    RATIONAL,
    RATIONAL,
    RATIONAL, // a0, rho, tau
    PROTOCOL_VERSION,
    UINT,
    UINT, // minPoolCost, coinsPerUTxOByte
    COST_MODELS,
    PRICES,
    EX_UNITS,
    EX_UNITS,
    UINT,
    UINT,
    UINT, // maxValSize, collateralPercentage, maxCollateralInputs
    POOL_VOTING_THRESHOLDS,
    DREP_VOTING_THRESHOLDS,
    UINT,
    UINT,
    UINT,
    UINT,
    UINT,
    UINT, // committee sizes/term, lifetime, deposits, dRepActivity
    RATIONAL // minFeeRefScriptCostPerByte
  };

  /**
   * Dijkstra appends tags 34–48 in tag order ({@code d93c6546} {@code
   * Dijkstra/PParams.hs:612-659}).
   */
  private static final Shape[] DIJKSTRA_PPARAMS = dijkstraPParams();

  private static Shape[] dijkstraPParams() {
    Shape[] all = new Shape[CONWAY_PPARAMS.length + 15];
    System.arraycopy(CONWAY_PPARAMS, 0, all, 0, CONWAY_PPARAMS.length);
    for (int tag = 34; tag <= 48; tag++) {
      all[CONWAY_PPARAMS.length + tag - 34] = PARAMETER_BY_TAG.get(tag);
    }
    return all;
  }

  /**
   * {@code EncCBOR (StrictMaybe a)}, {@code encodeStrictMaybe}: {@code []} or {@code [x]} ({@code
   * 505fa722} {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/EncCBOR.hs:
   * 315-316}, {@code Encoder.hs:331-334}), read in either list form as {@code decodeMaybeVarLen}
   * reads it ({@code Decoding/Decoder.hs:584-601}). Not the update map's {@link
   * StockCbor#nullable}.
   */
  private static Shape strictMaybe(Shape value) {
    return (in, out) -> {
      long n = in.readArrayHeader();
      if (n > 1) {
        throw new CborException("too many elements in length-style decoding of Maybe");
      }
      boolean present = n == 1 || (n < 0 && !in.tryReadBreak());
      byte[] item = present ? StockCbor.one(value, in) : null;
      if (present && n < 0 && !in.tryReadBreak()) {
        throw new CborException("too many elements in break-style decoding of Maybe");
      }
      out.writeArrayHeader(present ? 1 : 0);
      if (present) {
        out.writeEncoded(item);
      }
    };
  }

  /**
   * The update tags rc-2026w41 adds, in their update-map types ({@code 505fa722} {@code
   * Dijkstra/PParams.hs:1008-1121}): 49 {@code SlotInterval} ({@code Word32}), 50 {@code
   * PositiveInterval}, 51-52 {@code Word16}, 53 {@code StrictMaybe Word32} as {@code
   * encodeNullStrictMaybe} ({@code :1072-1079}), 54 {@code UnitInterval}, 55 {@code Coin}, 56
   * {@code CoinPerByte}.
   */
  private static final Map<Integer, Shape> W41_PARAMETER_BY_TAG = w41Parameters();

  private static Map<Integer, Shape> w41Parameters() {
    Map<Integer, Shape> p = new TreeMap<>(PARAMETER_BY_TAG);
    p.put(49, UINT); // perasMinCandidateBlockAge
    p.put(50, RATIONAL); // perasHealingFactor
    p.put(51, UINT); // perasCertBoost
    p.put(52, UINT); // perasTargetCommitteeSize
    p.put(53, nullable(UINT)); // perasBootstrapRound
    p.put(54, RATIONAL); // perasQuorumThresholdSafetyMargin
    p.put(
        55, UINT); // refInputsCostPerMultiAssetPolicy (W42) / refInputsCostPerMultiAssetByte (W49)
    p.put(56, UINT); // refInputsCostPerDatumByte
    return p;
  }

  private static final Shape PPARAMS_UPDATE_W41 = StockCbor.keyed(W41_PARAMETER_BY_TAG);

  /**
   * {@code PParamsUpdate} of the network's Leios generation: {@link #PPARAMS_UPDATE}, and on an
   * rc-2026w41 network also keys 49-56. The pin {@code a8202cd7f3} and the relays' {@code
   * cardano-ledger-conway-1.22.1.0} have no key past 48.
   */
  public static Shape pparamsUpdate(LeiosPrototype generation) {
    return generation.atLeast(LeiosPrototype.W42) ? PPARAMS_UPDATE_W41 : PPARAMS_UPDATE;
  }

  /**
   * {@code GovAction} of the network's Leios generation: {@link #GOV_ACTION}, except the
   * parameter-change arm reads the update map with {@link #pparamsUpdate(LeiosPrototype)}, so on an
   * rc-2026w41 network a proposal carrying the Leios tags 49-56 re-encodes instead of falling back
   * to raw wire bytes.
   */
  public static Shape govAction(LeiosPrototype generation) {
    Shape update = pparamsUpdate(generation);
    if (update == PPARAMS_UPDATE) {
      return GOV_ACTION;
    }
    return sum(
        new Shape[] {PREVIOUS, update, nullable(BYTES)},
        new Shape[] {PREVIOUS, PROTOCOL_VERSION},
        new Shape[] {map(BYTES, UINT, StockCbor.ACCOUNT_ADDRESS_ORDER), nullable(BYTES)},
        new Shape[] {PREVIOUS},
        new Shape[] {
          PREVIOUS,
          set(CREDENTIAL, CREDENTIAL_ORDER),
          map(CREDENTIAL, UINT, CREDENTIAL_ORDER),
          RATIONAL
        },
        new Shape[] {PREVIOUS, CONSTITUTION},
        new Shape[] {});
  }

  /**
   * {@code ProposalProcedure} of the network's Leios generation: {@link #PROPOSAL_PROCEDURE} with
   * the {@link #govAction(LeiosPrototype)} arm.
   */
  public static Shape proposalProcedure(LeiosPrototype generation) {
    Shape action = govAction(generation);
    if (action == GOV_ACTION) {
      return PROPOSAL_PROCEDURE;
    }
    return rec(UINT, BYTES, action, ANCHOR);
  }

  /**
   * {@code GovActionState} of the network's Leios generation: {@link #GOV_ACTION_STATE} with the
   * {@link #proposalProcedure(LeiosPrototype)} arm.
   */
  public static Shape govActionState(LeiosPrototype generation) {
    Shape procedure = proposalProcedure(generation);
    if (procedure == PROPOSAL_PROCEDURE) {
      return GOV_ACTION_STATE;
    }
    return rec(
        GOV_ACTION_ID,
        map(CREDENTIAL, UINT, CREDENTIAL_ORDER),
        map(CREDENTIAL, UINT, CREDENTIAL_ORDER),
        map(BYTES, UINT, BYTES_ORDER),
        procedure,
        UINT,
        UINT);
  }

  /**
   * rc-2026w41 appends its eight parameters to the w36 array in tag order, 46 to 54 entries ({@code
   * 505fa722} {@code Dijkstra/PParams.hs:741-795}); in the array {@code perasBootstrapRound} is
   * {@link #strictMaybe}, not the update's {@code null}.
   */
  private static final Shape[] DIJKSTRA_W41_PPARAMS = dijkstraW41PParams();

  private static Shape[] dijkstraW41PParams() {
    Shape[] all = Arrays.copyOf(DIJKSTRA_PPARAMS, DIJKSTRA_PPARAMS.length + 8);
    for (int tag = 49; tag <= 56; tag++) {
      all[DIJKSTRA_PPARAMS.length + tag - 49] =
          tag == 53 ? strictMaybe(UINT) : W41_PARAMETER_BY_TAG.get(tag);
    }
    return all;
  }

  /** The positional fields of an {@code n}-entry array at {@code generation}, else null. */
  private static Shape[] parameterFields(long n, LeiosPrototype generation) {
    if (n == CONWAY_PPARAMS.length) {
      return CONWAY_PPARAMS;
    }
    if (n == DIJKSTRA_PPARAMS.length) {
      return DIJKSTRA_PPARAMS;
    }
    if (n == DIJKSTRA_W41_PPARAMS.length && generation.atLeast(LeiosPrototype.W42)) {
      return DIJKSTRA_W41_PPARAMS;
    }
    return null;
  }

  /** Whether {@code held} is a Conway (31) or Dijkstra (46) parameter array, by its header. */
  public static boolean isProtocolParameters(byte[] held) {
    return isProtocolParameters(held, LeiosPrototype.NONE);
  }

  /**
   * Whether {@code held} is a parameter array of {@code generation}, by its header: Conway (31) and
   * Dijkstra (46) at every generation, and the rc-2026w41 Dijkstra array (54) from {@link
   * LeiosPrototype#W42}.
   */
  public static boolean isProtocolParameters(byte[] held, LeiosPrototype generation) {
    if (held == null || held.length == 0) {
      return false;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(held));
    if (r.peekMajorType() != 4) {
      return false;
    }
    return parameterFields(r.readArrayHeader(), generation) != null;
  }

  /**
   * {@code EncCBOR (PParams era)}: a definite array of every parameter in field order ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:203-209}). Conway has 31, Dijkstra
   * 46; any other length is refused.
   */
  public static byte[] protocolParameters(byte[] held) {
    return protocolParameters(held, LeiosPrototype.NONE);
  }

  /**
   * {@link #protocolParameters(byte[])} at {@code generation}: from {@link LeiosPrototype#W42} the
   * 54-entry rc-2026w41 array too ({@code 505fa722} {@code Core/PParams.hs:204-209}); any other
   * length is refused.
   */
  public static byte[] protocolParameters(byte[] held, LeiosPrototype generation) {
    long n = new CborReader(MemorySegment.ofArray(held)).readArrayHeader();
    Shape[] fields = parameterFields(n, generation);
    if (fields == null) {
      throw new CborException(
          "protocol parameters of "
              + n
              + " fields (Conway 31, Dijkstra 46"
              + (generation.atLeast(LeiosPrototype.W42) ? ", rc-2026w41 Dijkstra 54)" : ")"));
    }
    return StockCbor.reencode(rec(fields), held);
  }

  /**
   * {@code StakePoolRelay} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:
   * 418-433}): {@code [0, port?, ipv4?, ipv6?]}, {@code [1, port?, dns]}, {@code [2, dns]}.
   */
  public static final Shape RELAY =
      sum(
          new Shape[] {nullable(UINT), nullable(BYTES), nullable(BYTES)},
          new Shape[] {nullable(UINT), TEXT},
          new Shape[] {TEXT});

  /** {@code PoolMetadata = [url, hash]} ({@code StakePool.hs:625-629}). */
  public static final Shape POOL_METADATA = rec(TEXT, BYTES);

  /**
   * {@code BlsKey = [pub_key, possession_proof]} ({@code d93c6546} {@code StakePool.hs:517-521}).
   */
  public static final Shape BLS_KEY = rec(BYTES, BYTES);

  private static final Shape OWNERS = set(BYTES, BYTES_ORDER);
  private static final Shape RELAYS = list(RELAY);

  /**
   * {@code StakePoolParams} ({@code StakePool.hs:649-694}): {@code [id, vrf, ?bls_key, pledge,
   * cost, margin, account, owners, relays, metadata?]} — the BLS key only when the pool has one
   * (from protocol 12), so 9 or 10 fields; owners a set, relays a sequence.
   */
  public static final Shape STAKE_POOL_PARAMS =
      (in, out) -> {
        long n = in.readArrayHeader();
        if (n != 9 && n != 10) {
          throw new CborException("stake pool parameters of " + n + " fields");
        }
        out.writeArrayHeader(n);
        BYTES.copy(in, out); // pool id
        BYTES.copy(in, out); // VRF key hash
        if (n == 10) {
          BLS_KEY.copy(in, out);
        }
        UINT.copy(in, out); // pledge
        UINT.copy(in, out); // cost
        RATIONAL.copy(in, out); // margin
        BYTES.copy(in, out); // account address
        OWNERS.copy(in, out);
        RELAYS.copy(in, out);
        nullable(POOL_METADATA).copy(in, out);
      };
}
