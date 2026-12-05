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

import com.zw3rk.bean.cbor.CborSegments;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The NonMyopic likelihood computation (cardano-ledger {@code a8202cd7f3} {@code
 * PoolRank.hs:88-125, :126-200} and {@code PulsingReward.hs:175-194, :277, :308-330}).
 *
 * <p>Per pool and epoch the pulser builds a 100-point log-likelihood history over the pool's
 * block performance ({@code makeLikelihoods} at {@code PulsingReward.hs:175}: zero blocks uses
 * just the leader probability, block producers use their block count and relative stake); the
 * boundary then folds it into the running history with a 0.9 decay ({@code updateNonMyopic}).
 * All inputs are held by the fold: per-pool blocks made and relative stake (the reward inputs),
 * the active slot coefficient, the decentralisation parameter and the epoch size.
 *
 * <p>Floating-point note: Haskell {@code Float}/{@code Double} and Java {@code float}/{@code
 * double} are both IEEE 754 with round-to-nearest, so every op matches bit-for-bit except the
 * transcendental {@code log}, where the two libms may differ by 1 ulp on adversarial inputs. The
 * same-point oracle (§B-REPORT) decides whether that ever flips an output float32.
 */
public final class NonMyopicLikelihoods {

  /** The 100 sample positions {@code (i + 0.5) / 100} (PoolRank.hs: samplePositions). */
  public static final int SAMPLES = 100;

  /** The history decay ({@code PulsingReward.hs:308-309}). */
  public static final float DECAY = 0.9f;

  private NonMyopicLikelihoods() {}

  /**
   * The per-slot leader probability ({@code PoolRank.hs:126-132}): {@code (1 - (1 - f)^s) * (1 -
   * d)} with the active slot coefficient, the pool's relative stake and decentralisation.
   */
  public static double leaderProbability(double activeSlotCoeff, double relativeStake, double decentralisation) {
    return (1.0 - Math.pow(1.0 - activeSlotCoeff, relativeStake)) * (1.0 - decentralisation);
  }

  /**
   * One pool's 100-point log-likelihood ({@code PoolRank.hs:138-177}): {@code n * log(x) + m *
   * log(1 - t*x)} at each sample position, stored as float32.
   *
   * @param blocks blocks the pool produced this epoch
   * @param chancePerSlot the pool's {@link #leaderProbability} for the epoch
   * @param slotsPerEpoch the epoch size in slots
   */
  public static List<Float> likelihood(long blocks, double chancePerSlot, long slotsPerEpoch) {
    double n = (double) blocks;
    double m = (double) (slotsPerEpoch - blocks);
    List<Float> weights = new ArrayList<>(SAMPLES);
    for (int i = 0; i < SAMPLES; i++) {
      double x = (i + 0.5) / 100.0;
      weights.add((float) (n * Math.log(x) + m * Math.log(1.0 - chancePerSlot * x)));
    }
    return weights;
  }

  /**
   * One pool's fresh likelihood for the epoch ({@code PulsingReward.hs:175-194}): block producers
   * use their block count and relative stake, pools without blocks just the leader probability.
   */
  public static List<Float> makeLikelihood(
      long blocksMade,
      double relativeStake,
      double activeSlotCoeff,
      double decentralisation,
      long slotsPerEpoch) {
    double t = leaderProbability(activeSlotCoeff, relativeStake, decentralisation);
    return likelihood(blocksMade, t, slotsPerEpoch);
  }

  /**
   * Folds fresh epoch likelihoods into the running histories ({@code PulsingReward.hs:311-330}
   * {@code updateNonMyopic}): a pool seen before keeps {@code normalize(0.9 * history +
   * fresh)}; a new pool starts at {@code normalize(fresh)} (the monoid identity is 100 zero
   * weights, {@code PoolRank.hs:113-114}).
   *
   * @param history the previous per-pool histories (empty at genesis), in any order
   * @param fresh the finished per-pool likelihoods for the epoch
   */
  public static Map<byte[], List<Float>> updateHistories(
      Map<byte[], List<Float>> history, Map<byte[], List<Float>> fresh) {
    Map<byte[], List<Float>> updated = new LinkedHashMap<>();
    List<Float> zeros = zeroHistory();
    for (Map.Entry<byte[], List<Float>> e : fresh.entrySet()) {
      List<Float> old = history.getOrDefault(e.getKey(), zeros);
      updated.put(e.getKey(), combine(old, e.getValue()));
    }
    return updated;
  }

  /** The monoid identity: 100 zero weights. */
  public static List<Float> zeroHistory() {
    List<Float> zeros = new ArrayList<>(SAMPLES);
    for (int i = 0; i < SAMPLES; i++) {
      zeros.add(0.0f);
    }
    return zeros;
  }

  /** A decoded {@code NonMyopic} item: per-pool histories plus the reward pot. */
  public record Decoded(Map<byte[], List<Float>> likelihoods, long rewardPot) {}

  /**
   * Decodes a {@code NonMyopic = [likelihoods, rewardPot]} item (the {@link
   * com.zw3rk.bean.node.localclient.DebugEpochStateEncoder#encodeNonMyopic} shape): the seed the
   * fold's histories start from. Float32 words parse manually ({@code 0xFA} + 4 big-endian
   * bytes); any other float width refuses.
   */
  public static Decoded decodeItem(byte[] item) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(MemorySegment.ofArray(item));
    if (r.readArrayHeader() != 2) {
      throw new IllegalArgumentException("NonMyopic must be a 2-list");
    }
    long entries = r.readMapHeader();
    Map<byte[], List<Float>> likelihoods = new LinkedHashMap<>();
    if (entries < 0) {
      // R4/B3: the snapshot writer emits large maps indefinite (0xBF … 0xFF) — the live
      // mainnet seed hit this arm, skipped the map, and failed the pot read against the
      // first pool key. Iterate to the break instead.
      while (!r.atBreak()) {
        readLikelihoodEntry(r, likelihoods);
      }
      if (!r.tryReadBreak()) {
        throw new IllegalArgumentException("unterminated likelihood map");
      }
    } else {
      for (long i = 0; i < entries; i++) {
        readLikelihoodEntry(r, likelihoods);
      }
    }
    return new Decoded(likelihoods, r.readUInt());
  }

  private static void readLikelihoodEntry(
      com.zw3rk.bean.cbor.CborReader r, Map<byte[], List<Float>> likelihoods) {
    byte[] pool = CborSegments.bytes(r.readByteString());
    if (pool.length != 28) {
      throw new IllegalArgumentException("likelihood pool id must be 28 bytes");
    }
    long weights = r.readArrayHeader();
    List<Float> history = new ArrayList<>(SAMPLES);
    if (weights < 0) {
      // Snapshot weight histories are indefinite arrays of 100 float32 words.
      while (!r.atBreak()) {
        history.add(readFloat32(r));
      }
      if (!r.tryReadBreak()) {
        throw new IllegalArgumentException("unterminated likelihood weights");
      }
    } else {
      for (long k = 0; k < weights; k++) {
        history.add(readFloat32(r));
      }
    }
    likelihoods.put(pool, history);
  }

  private static float readFloat32(com.zw3rk.bean.cbor.CborReader r) {
    byte[] raw = CborSegments.bytes(r.readRawItem());
    if (raw.length != 5 || raw[0] != (byte) 0xFA) {
      throw new IllegalArgumentException("likelihood weights are float32 words");
    }
    int bits =
        ((raw[1] & 0xFF) << 24) | ((raw[2] & 0xFF) << 16) | ((raw[3] & 0xFF) << 8) | (raw[4] & 0xFF);
    return Float.intBitsToFloat(bits);
  }

  private static List<Float> combine(List<Float> old, List<Float> fresh) {
    if (old.size() != SAMPLES || fresh.size() != SAMPLES) {
      throw new IllegalArgumentException("likelihood histories hold 100 weights");
    }
    List<Float> sum = new ArrayList<>(SAMPLES);
    for (int i = 0; i < SAMPLES; i++) {
      sum.add(DECAY * old.get(i) + fresh.get(i));
    }
    return normalize(sum);
  }

  /** Shifts the weights so the minimum is zero ({@code PoolRank.hs:121-125}). */
  static List<Float> normalize(List<Float> weights) {
    float min = Float.POSITIVE_INFINITY;
    for (float w : weights) {
      min = Math.min(min, w);
    }
    List<Float> out = new ArrayList<>(weights.size());
    for (float w : weights) {
      out.add(w - min);
    }
    return out;
  }
}
