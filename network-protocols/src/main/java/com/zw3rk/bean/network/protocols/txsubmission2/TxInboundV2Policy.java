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
package com.zw3rk.bean.network.protocols.txsubmission2;

/**
 * The decision policy of the tx-submission V2 inbound side: upstream's {@code TxDecisionPolicy}
 * (ouroboros-network {@code 2f1c154f}, {@code TxSubmission/Inbound/V2/Policy.hs:34-105}) with the
 * fields bean's V2 loop uses, plus the server's initial delay. Durations are nanoseconds.
 *
 * <p>Dropped fields: {@code maxOutstandingTxBatchesPerPeer} (bean has one body request in flight
 * per peer, below upstream's 4) and {@code bufferedTxsMinLifetime}'s sweep cadence (bean sweeps on
 * access, see {@link TxInboundV2Registry}).
 *
 * @param maxNumTxIdsToRequest txids asked for in one request ({@code Policy.hs:35}, default 10;
 *     rc-2026w43 had 6)
 * @param maxUnacknowledgedTxIds the unacknowledged-txid window ({@code :42}, 10)
 * @param txsSizeInflightPerPeer bytes of bodies in flight from one peer, soft by one tx ({@code
 *     :51}, {@code 6 × max_TX_SIZE})
 * @param txInflightMultiplicity from how many peers one tx may be fetched at once ({@code :58}, 2)
 * @param bufferedTxsMinLifetimeNanos how long an accepted txid stays resolved for later advertisers
 *     ({@code :61}, 2 s)
 * @param scoreRate rejections forgiven per second ({@code :65}, 0.001)
 * @param scoreMax the score ceiling ({@code :68}, 900)
 * @param scoreAcceptDecrement score forgiven per accepted body ({@code :71}, 3)
 * @param interTxSpaceNanos a claimant's sole lease on a tx ({@code :74}, 250 ms)
 * @param inflightTimeoutNanos after which a stuck lease lets one more peer in ({@code :78}, 600 ms)
 * @param maxPeerClaimDelayNanos the score's largest claim delay ({@code :82}, 250 ms)
 * @param txFastPeers inbound peers the salted order keeps fast ({@code :87}, 20)
 * @param txSlowCadenceNanos least time between two txid requests to a slow peer ({@code :91}, 500
 *     ms)
 * @param txSlowJitter the cadence's jitter fraction ({@code :94}, 0.2)
 * @param txTierRotationNanos how often a new salt reorders the fast tier ({@code :97}, 293 s)
 * @param txSourceRate novel accepted txs per second that make a source ({@code :100}, 1)
 * @param txSourceWindowNanos the window the rate is measured over ({@code :103}, 10 s)
 * @param txsSizePerBatch hard cap on the advertised bytes of one {@code MsgRequestTxs} batch, except
 *     that its first tx is always allowed (CN174; ouroboros-network {@code b3f7637}, {@code
 *     Policy.hs:73-80}); default {@code stTxsSizeLimit - 4}, less 2% (2,449,997)
 * @param initDelayNanos the server's wait before its first request ({@code
 *     defaultTxSubmissionInitDelay = 60}, {@code V2/Types.hs:1164-1165}; cardano-node's {@code
 *     TxSubmissionInitDelay} key, {@code POM.hs:438-441, 874})
 */
public record TxInboundV2Policy(
    int maxNumTxIdsToRequest,
    int maxUnacknowledgedTxIds,
    long txsSizeInflightPerPeer,
    int txInflightMultiplicity,
    long bufferedTxsMinLifetimeNanos,
    double scoreRate,
    double scoreMax,
    double scoreAcceptDecrement,
    long interTxSpaceNanos,
    long inflightTimeoutNanos,
    long maxPeerClaimDelayNanos,
    int txFastPeers,
    long txSlowCadenceNanos,
    double txSlowJitter,
    long txTierRotationNanos,
    double txSourceRate,
    long txSourceWindowNanos,
    long initDelayNanos,
    long txsSizePerBatch) {

  /** The reference default of {@code txsSizePerBatch} ({@code Policy.hs:142-145, 156-157}). */
  public static final long DEFAULT_TXS_SIZE_PER_BATCH = 2_449_997L;

  /** The pre-CN174 shape: every field but the batch cap, which takes its default. */
  public TxInboundV2Policy(
      int maxNumTxIdsToRequest,
      int maxUnacknowledgedTxIds,
      long txsSizeInflightPerPeer,
      int txInflightMultiplicity,
      long bufferedTxsMinLifetimeNanos,
      double scoreRate,
      double scoreMax,
      double scoreAcceptDecrement,
      long interTxSpaceNanos,
      long inflightTimeoutNanos,
      long maxPeerClaimDelayNanos,
      int txFastPeers,
      long txSlowCadenceNanos,
      double txSlowJitter,
      long txTierRotationNanos,
      double txSourceRate,
      long txSourceWindowNanos,
      long initDelayNanos) {
    this(
        maxNumTxIdsToRequest,
        maxUnacknowledgedTxIds,
        txsSizeInflightPerPeer,
        txInflightMultiplicity,
        bufferedTxsMinLifetimeNanos,
        scoreRate,
        scoreMax,
        scoreAcceptDecrement,
        interTxSpaceNanos,
        inflightTimeoutNanos,
        maxPeerClaimDelayNanos,
        txFastPeers,
        txSlowCadenceNanos,
        txSlowJitter,
        txTierRotationNanos,
        txSourceRate,
        txSourceWindowNanos,
        initDelayNanos,
        DEFAULT_TXS_SIZE_PER_BATCH);
  }

  /** {@code max_TX_SIZE} ({@code Policy.hs:28-29}). */
  public static final long MAX_TX_SIZE = 65_540L;

  private static final long MS = 1_000_000L;
  private static final long S = 1_000_000_000L;

  /**
   * Refuse a policy outside the range the decision logic assumes: upstream's {@code
   * saneTxDecisionPolicy} ({@code Policy.hs:148-168}), which its counters thread throws on at start
   * ({@code InvalidTxDecisionPolicy}, {@code :173-176}).
   */
  public TxInboundV2Policy {
    boolean sane =
        maxNumTxIdsToRequest >= 1
            && maxUnacknowledgedTxIds >= 1
            && txsSizeInflightPerPeer > 0
            && txInflightMultiplicity >= 1
            && bufferedTxsMinLifetimeNanos >= 0
            && scoreRate >= 0
            && scoreMax >= 0
            && scoreAcceptDecrement >= 0
            && interTxSpaceNanos >= 0
            && inflightTimeoutNanos >= interTxSpaceNanos
            && maxPeerClaimDelayNanos >= 0
            && txFastPeers >= 0
            && txSlowCadenceNanos >= 0
            && txSlowJitter >= 0
            && txSlowJitter < 1
            && txTierRotationNanos > 0
            && txSourceRate >= 0
            && txSourceWindowNanos > 0
            && initDelayNanos >= 0
            && txsSizePerBatch > 0;
    if (!sane) {
      throw new IllegalArgumentException("invalid tx-submission V2 decision policy");
    }
  }

  /** {@code defaultTxDecisionPolicy} ({@code Policy.hs:111-132}) and the 60 s initial delay. */
  public static TxInboundV2Policy defaults() {
    return new TxInboundV2Policy(
        10,
        10,
        MAX_TX_SIZE * 6,
        2,
        2 * S,
        0.001,
        15 * 60,
        3,
        250 * MS,
        600 * MS,
        250 * MS,
        20,
        500 * MS,
        0.2,
        293 * S,
        1,
        10 * S,
        60 * S,
        DEFAULT_TXS_SIZE_PER_BATCH);
  }

  /** This policy with another initial delay (cardano-node's {@code TxSubmissionInitDelay}). */
  public TxInboundV2Policy withInitDelayNanos(long nanos) {
    return new TxInboundV2Policy(
        maxNumTxIdsToRequest,
        maxUnacknowledgedTxIds,
        txsSizeInflightPerPeer,
        txInflightMultiplicity,
        bufferedTxsMinLifetimeNanos,
        scoreRate,
        scoreMax,
        scoreAcceptDecrement,
        interTxSpaceNanos,
        inflightTimeoutNanos,
        maxPeerClaimDelayNanos,
        txFastPeers,
        txSlowCadenceNanos,
        txSlowJitter,
        txTierRotationNanos,
        txSourceRate,
        txSourceWindowNanos,
        nanos,
        txsSizePerBatch);
  }

  /** The txids one request asks for: the per-request cap, inside the window. */
  public int txIdsPerRequest() {
    return Math.min(maxNumTxIdsToRequest, maxUnacknowledgedTxIds);
  }
}
