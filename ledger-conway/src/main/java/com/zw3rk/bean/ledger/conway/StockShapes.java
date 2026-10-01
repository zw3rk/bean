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
import com.zw3rk.bean.ledger.conway.StockCbor.Shape;
import java.lang.foreign.MemorySegment;
import java.util.Map;
import java.util.TreeMap;

/**
 * The stock node's encoding of the ledger values bean serves over N2C from held bytes (WS80):
 * governance proposals ({@code GetProposals}), protocol parameters ({@code GetCurrentPParams}) and
 * pool parameters ({@code GetStakePoolParams}, {@code GetPoolState}). Each is a {@link Shape} built
 * from the stock encoders, cited per type; {@link StockCbor} has the shared rules.
 *
 * <p>Citations are cardano-ledger {@code a8202cd7f3} unless marked {@code d93c6546} (the Leios pin,
 * for the Dijkstra-only parameters bean serves on magic-164).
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

  /** Whether {@code held} is a Conway (31) or Dijkstra (46) parameter array, by its header. */
  public static boolean isProtocolParameters(byte[] held) {
    if (held == null || held.length == 0) {
      return false;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(held));
    if (r.peekMajorType() != 4) {
      return false;
    }
    long n = r.readArrayHeader();
    return n == CONWAY_PPARAMS.length || n == DIJKSTRA_PPARAMS.length;
  }

  /**
   * {@code EncCBOR (PParams era)}: a definite array of every parameter in field order ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:203-209}). Conway has 31, Dijkstra
   * 46; any other length is refused.
   */
  public static byte[] protocolParameters(byte[] held) {
    long n = new CborReader(MemorySegment.ofArray(held)).readArrayHeader();
    Shape[] fields =
        n == CONWAY_PPARAMS.length
            ? CONWAY_PPARAMS
            : n == DIJKSTRA_PPARAMS.length ? DIJKSTRA_PPARAMS : null;
    if (fields == null) {
      throw new CborException("protocol parameters of " + n + " fields (Conway 31, Dijkstra 46)");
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
