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
package com.zw3rk.bean.node.bench;

/** Shared argument checks for the {@code --flag value} command lines of the bench tools. */
final class CliArgs {

  private CliArgs() {}

  /**
   * Refuses an odd argument count: the bench tools parse {@code --flag value} pairs, and a trailing
   * flag with no value would otherwise be dropped silently, selecting a default (ZD173).
   */
  static void requirePairs(String[] args) {
    if (args.length % 2 != 0) {
      throw new IllegalArgumentException(
          "missing value for the last argument: " + args[args.length - 1]);
    }
  }

  /**
   * The value at {@code args[i]} of a {@code --flag value} pair; a flag that is the last argument
   * has no value and is a usage error ({@link IllegalArgumentException}), not an {@link
   * ArrayIndexOutOfBoundsException} (AD34, AD38).
   */
  static String value(String[] args, int i) {
    if (i >= args.length) {
      throw new IllegalArgumentException("missing value for " + args[args.length - 1]);
    }
    return args[i];
  }
}
