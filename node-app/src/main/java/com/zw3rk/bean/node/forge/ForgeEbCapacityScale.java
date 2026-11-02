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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.consensus.leios.EbForge;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.DoubleSupplier;
import java.util.function.LongUnaryOperator;

/**
 * The scale the forge applies to the endorser-block capacity, and the arithmetic that applies it
 * (rc-2026w44 adaptive endorsements, {@link LeiosAdaptiveEndorsements}).
 *
 * <p>Upstream scales EVERY component of the capacity before it cuts the mempool ({@code
 * ouroboros-consensus 2416493b}, {@code
 * ouroboros-consensus-diffusion/.../NodeKernel/Forge.hs:785-789}, {@code
 * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs} {@code
 * scaleDijkstraEbMeasure}): the transaction bytes ({@code maxEndorserBlockTxsSize}), both
 * execution-unit budgets ({@code maxEndorserBlockExUnits}), the reference-script bytes ({@code
 * maxRefScriptSizePerEndorserBlock}) and the references capacity ({@code leiosReferencesCapacity
 * maxEndorserBlockReferencesSize}, i.e. after the map framing is taken off). Each is {@code floor
 * (factor · n)} with the factor as the exact rational of the controller's {@code Double} ({@code
 * toRational}), which {@link #scale(double, long)} reproduces with {@link BigDecimal}.
 *
 * <p>The scale applies only to what this node FORGES. Validation of other EBs, the mempool and the
 * vote path keep reading the unscaled parameters.
 *
 * <p>Off (no source installed) the factor is exactly 1 and every value passes through unchanged.
 */
public final class ForgeEbCapacityScale {

  private ForgeEbCapacityScale() {}

  private static volatile DoubleSupplier source;

  /** Slots remembered; a prebuild runs at most a few slots ahead of the forge. */
  private static final int MEMO = 64;

  /** The factor each forge slot took, read once (guarded by itself). */
  private static final Map<Long, Double> BY_SLOT =
      new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Double> eldest) {
          return size() > MEMO;
        }
      };

  /** Install the live scale (null removes it: the factor is 1). Forgets every slot's factor. */
  public static void install(DoubleSupplier scale) {
    synchronized (BY_SLOT) {
      source = scale;
      BY_SLOT.clear();
    }
  }

  /** Whether a scale source is installed (the upstream controller applies). */
  public static boolean installed() {
    return source != null;
  }

  /** The live factor, clamped to {@code [0, 1]}; 1 when nothing is installed. */
  public static double factor() {
    DoubleSupplier s = source;
    return s == null ? 1.0 : clamp(s.getAsDouble());
  }

  /**
   * The factor the forge for {@code slot} uses: the live factor, read ONCE for the slot and then
   * kept, as upstream reads it once per forge ({@code Forge.hs:785}). Every reader of one slot's
   * capacity (the body build, the EB reservation, a pre-built EB, a re-forge of the slot) therefore
   * sees the same factor, so a sample landing between the pre-build and the slot does not
   * invalidate a pre-built EB. When the pre-build reads it first, the factor is up to the pre-build
   * lead older than upstream's forge-time read. 1 when nothing is installed.
   */
  public static double factorAt(long slot) {
    synchronized (BY_SLOT) {
      DoubleSupplier s = source;
      if (s == null) {
        return 1.0;
      }
      Double f = BY_SLOT.get(slot);
      if (f == null) {
        f = clamp(s.getAsDouble());
        BY_SLOT.put(slot, f);
      }
      return f;
    }
  }

  private static double clamp(double f) {
    if (Double.isNaN(f) || f >= 1.0) {
      return 1.0;
    }
    return Math.max(0.0, f);
  }

  /**
   * {@code floor(factor · n)} with the factor taken exactly, as {@code scaleDijkstraEbMeasure}'s
   * {@code floor (factor * fromIntegral n)} on {@code toRational} of the controller's Double. A
   * factor of 1 (or more) and {@link Long#MAX_VALUE} (bean's "no budget": an ungoverned ex-units or
   * reference-script cap) pass through unchanged; a negative {@code n} is returned as is.
   */
  public static long scale(double factor, long n) {
    if (factor >= 1.0 || n <= 0 || n == Long.MAX_VALUE) {
      return n;
    }
    if (factor <= 0.0 || Double.isNaN(factor)) {
      return 0L;
    }
    return new BigDecimal(factor)
        .multiply(BigDecimal.valueOf(n))
        .setScale(0, RoundingMode.FLOOR)
        .longValueExact();
  }

  /**
   * The {@code maxEndorserBlockReferencesSize} parameter to hand {@link EbForge#forge} so that its
   * references capacity is the scaled one: upstream scales {@code leiosReferencesCapacity param}
   * (the framing already off), so the parameter is the scaled capacity plus the framing back. For
   * any parameter, {@code EbForge.w41ReferencesCapacity(result) == scale(factor,
   * EbForge.w41ReferencesCapacity(param))}.
   */
  public static long scaleReferencesParameter(double factor, long param) {
    if (factor >= 1.0) {
      return param;
    }
    // The clamp w41ReferencesCapacity applies before it takes the framing off.
    long limit =
        Math.max(
            0L,
            Math.min(
                param,
                com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.W41_MAX_EB_BYTES));
    long capacity = EbForge.w41ReferencesCapacity(param);
    return scale(factor, capacity) + (limit - capacity);
  }

  /** {@code source} with the factor of each slot ({@link #factorAt}) applied to its value. */
  public static LongUnaryOperator scaled(LongUnaryOperator source) {
    return slot -> scale(factorAt(slot), source.applyAsLong(slot));
  }
}
