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
package com.zw3rk.bean.observability;

import java.util.Arrays;
import java.util.Collection;

/**
 * An immutable dispersion summary over a set of {@code long} samples (latencies, sizes, …) — the
 * shared statistics primitive for both the live-metrics aggregator and the offline {@code
 * bean-perf} analyser (lode/plan/live-performance-framework.md §1/§5/§7). A single number is never
 * a measurement; this carries count, min/max/mean, p50/p90/p99 and the median-absolute-deviation
 * (MAD) so callers always report spread, matching the harness methodology
 * (lode/plan/sync-measurement-harness.md §6).
 *
 * <p>Percentiles use the standard <b>R-7</b> (numpy default) linear-interpolation method, so values
 * are well-defined and comparable across runs. The instance is immutable: the sorted sample array
 * is a private defensive copy and is never exposed.
 */
public final class Cdf {

  /** The summary of an empty sample set: zero count, all statistics zero. */
  public static final Cdf EMPTY = new Cdf(new long[0]);

  private final long[] sorted; // ascending; defensive copy, never handed out
  private final long count;
  private final double min;
  private final double max;
  private final double mean;
  private final double p50;
  private final double p90;
  private final double p99;
  private final double mad;

  private Cdf(long[] sortedCopy) {
    this.sorted = sortedCopy;
    this.count = sortedCopy.length;
    if (sortedCopy.length == 0) {
      this.min = this.max = this.mean = this.p50 = this.p90 = this.p99 = this.mad = 0.0;
      return;
    }
    // OVERFLOW: a `long` accumulator wraps on legal samples — two Long.MAX_VALUE entries summed
    // to -2 and reported a negative mean. Accumulate the mean incrementally instead (Welford's
    // running form): every partial result stays inside the sample range, so nothing can wrap,
    // and the division is done once per sample rather than on a magnitude that has to hold the
    // whole sum.
    double runningMean = 0.0;
    long seen = 0;
    for (long v : sortedCopy) {
      seen++;
      runningMean += ((double) v - runningMean) / seen;
    }
    this.min = sortedCopy[0];
    this.max = sortedCopy[sortedCopy.length - 1];
    this.mean = runningMean;
    this.p50 = quantile(sortedCopy, 0.50);
    this.p90 = quantile(sortedCopy, 0.90);
    this.p99 = quantile(sortedCopy, 0.99);
    // MAD = median(|x - median|), a robust spread estimate. Kept in double — rounding the
    // deviations would corrupt the half-integer medians (e.g. 4.5 -> 5).
    double med = this.p50;
    double[] dev = new double[sortedCopy.length];
    for (int i = 0; i < sortedCopy.length; i++) {
      dev[i] = Math.abs(sortedCopy[i] - med);
    }
    Arrays.sort(dev);
    this.mad = quantileD(dev, 0.50);
  }

  // R-7 quantile over a pre-sorted double[] (used for the MAD median of deviations).
  private static double quantileD(double[] s, double q) {
    int n = s.length;
    if (n == 1) {
      return s[0];
    }
    double h = (n - 1) * q;
    int lo = (int) Math.floor(h);
    if (lo >= n - 1) {
      return s[n - 1];
    }
    return s[lo] + (h - lo) * (s[lo + 1] - s[lo]);
  }

  /**
   * Summarise {@code samples} (the array is copied and sorted; the caller's array is untouched).
   */
  public static Cdf of(long[] samples) {
    if (samples.length == 0) {
      return EMPTY;
    }
    long[] s = samples.clone();
    Arrays.sort(s);
    return new Cdf(s);
  }

  /** Summarise a collection of samples. */
  public static Cdf of(Collection<Long> samples) {
    long[] s = new long[samples.size()];
    int i = 0;
    for (Long v : samples) {
      s[i++] = v;
    }
    return of(s);
  }

  /**
   * The {@code q}-quantile (0.0–1.0 inclusive) by R-7 linear interpolation. {@code 0.0}→min, {@code
   * 1.0}→max. Returns 0 for an empty summary.
   *
   * @throws IllegalArgumentException if {@code q} is outside [0, 1].
   */
  public double percentile(double q) {
    if (!(q >= 0.0 && q <= 1.0)) { // AD192: also refuses NaN
      throw new IllegalArgumentException("quantile out of range [0,1]: " + q);
    }
    if (count == 0) {
      return 0.0;
    }
    return quantile(sorted, q);
  }

  // R-7 (numpy default): h = (n-1)*q; interpolate between sorted[floor h] and sorted[ceil h].
  private static double quantile(long[] s, double q) {
    int n = s.length;
    if (n == 1) {
      return s[0];
    }
    double h = (n - 1) * q;
    int lo = (int) Math.floor(h);
    if (lo >= n - 1) {
      return s[n - 1];
    }
    double frac = h - lo;
    // OVERFLOW: `s[lo + 1] - s[lo]` as a long subtraction wraps whenever the two samples span
    // more than the signed range (Long.MIN_VALUE to Long.MAX_VALUE), which made the median of a
    // full-range pair report approximately Long.MIN_VALUE — outside the sample set entirely.
    // Widen first, then interpolate; the lerp is written so the result is exactly s[lo] at
    // frac == 0 and stays within [s[lo], s[lo + 1]] throughout.
    double loValue = (double) s[lo];
    double hiValue = (double) s[lo + 1];
    return loValue + frac * (hiValue - loValue);
  }

  public long count() {
    return count;
  }

  public double min() {
    return min;
  }

  public double max() {
    return max;
  }

  public double mean() {
    return mean;
  }

  public double p50() {
    return p50;
  }

  public double p90() {
    return p90;
  }

  public double p99() {
    return p99;
  }

  public double mad() {
    return mad;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Cdf other && Arrays.equals(sorted, other.sorted);
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(sorted);
  }

  @Override
  public String toString() {
    return String.format(
        java.util.Locale.ROOT,
        "Cdf{n=%d min=%.1f p50=%.1f p90=%.1f p99=%.1f max=%.1f mad=%.1f}",
        count,
        min,
        p50,
        p90,
        p99,
        max,
        mad);
  }
}
