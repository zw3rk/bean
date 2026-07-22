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
package com.zw3rk.bean.wallet.cli;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * Minimal {@code --flag value} argument parser for the bean-wallet CLI — the same shape the proven
 * {@code PoolRegMain} parser uses, made reusable across subcommands. Immutable over the argument
 * array it is given; all failures are {@link IllegalArgumentException} with the flag name in the
 * message, which the CLI turns into a usage line + non-zero exit.
 */
public final class CliArgs {

  private final String[] args;

  public CliArgs(String[] args) {
    this.args = args.clone();
  }

  /** Whether {@code flag} appears at all (bare flags like {@code --dry-run}). */
  public boolean has(String flag) {
    for (String s : args) {
      if (s.equals(flag)) {
        return true;
      }
    }
    return false;
  }

  /** The value following {@code flag}, or {@code dflt} when the flag is absent. */
  public String value(String flag, String dflt) {
    for (int i = 0; i < args.length - 1; i++) {
      if (args[i].equals(flag)) {
        return args[i + 1];
      }
    }
    return dflt;
  }

  /**
   * All values of a repeatable flag, in the order given (e.g. {@code --addr a --addr b} yields
   * {@code [a, b]}). Empty when the flag never appears — repeatable flags have no "required" form,
   * callers check emptiness themselves.
   */
  public List<String> values(String flag) {
    List<String> result = new ArrayList<>();
    for (int i = 0; i < args.length - 1; i++) {
      if (args[i].equals(flag)) {
        result.add(args[i + 1]);
      }
    }
    return result;
  }

  /** The value following {@code flag}; throws naming the flag when missing. */
  public String require(String flag) {
    String v = value(flag, null);
    if (v == null) {
      throw new IllegalArgumentException("missing required flag " + flag + " <value>");
    }
    return v;
  }

  /** Required numeric flag; throws naming the flag when missing or non-numeric. */
  public long longValue(String flag) {
    return parseLong(flag, require(flag));
  }

  /** Optional numeric flag with a default. */
  public long longValue(String flag, long dflt) {
    String v = value(flag, null);
    return v == null ? dflt : parseLong(flag, v);
  }

  /**
   * Optional numeric flag with no default — empty when absent, so a caller can distinguish "not
   * given" from any particular value (e.g. auto-fee: {@code --fee} present means a manual override,
   * absent means compute it).
   */
  public OptionalLong longValueOptional(String flag) {
    String v = value(flag, null);
    return v == null ? OptionalLong.empty() : OptionalLong.of(parseLong(flag, v));
  }

  /** Required int flag; throws naming the flag when missing or non-numeric. */
  public int intValue(String flag) {
    long v = longValue(flag);
    if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(flag + " out of range: " + v);
    }
    return (int) v;
  }

  /** Optional int flag with a default (e.g. {@code flood --chains}: 1 when omitted). */
  public int intValue(String flag, int dflt) {
    long v = longValue(flag, dflt);
    if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(flag + " out of range: " + v);
    }
    return (int) v;
  }

  /**
   * Required decimal flag; throws naming the flag when missing or malformed. For values that may
   * genuinely be fractional (e.g. {@code flood --rate}: a sub-1 tx/s pace is a legitimate load-test
   * target) — {@link #longValue} truncates, which would silently misparse "0.5" as unusable.
   */
  public double doubleValue(String flag) {
    return parseDouble(flag, require(flag));
  }

  private static long parseLong(String flag, String v) {
    try {
      return Long.parseLong(v);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(flag + " must be a number, got '" + v + "'");
    }
  }

  private static double parseDouble(String flag, String v) {
    try {
      return Double.parseDouble(v);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(flag + " must be a number, got '" + v + "'");
    }
  }
}
