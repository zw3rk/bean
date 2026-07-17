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

  /** Required int flag; throws naming the flag when missing or non-numeric. */
  public int intValue(String flag) {
    long v = longValue(flag);
    if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(flag + " out of range: " + v);
    }
    return (int) v;
  }

  private static long parseLong(String flag, String v) {
    try {
      return Long.parseLong(v);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(flag + " must be a number, got '" + v + "'");
    }
  }
}
