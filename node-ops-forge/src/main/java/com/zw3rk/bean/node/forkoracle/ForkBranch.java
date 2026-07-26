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
package com.zw3rk.bean.node.forkoracle;

import java.util.Locale;
import java.util.Objects;

/**
 * A fork the sentry fleet observed within its window — one entry of {@code GET /v1/chain}'s {@code
 * forks} array: a branch point ({@code fork_anchor}) and the tip it led to ({@code branch_tip}),
 * with the oracle's verdict on whether that branch ultimately won.
 *
 * @param anchor the hash of the block the fork diverged from
 * @param tip the hash of the branch's tip
 * @param role the oracle's verdict for this branch
 */
public record ForkBranch(String anchor, String tip, Role role) {

  public ForkBranch {
    Objects.requireNonNull(anchor, "anchor");
    Objects.requireNonNull(tip, "tip");
    Objects.requireNonNull(role, "role");
  }

  /** The oracle's verdict on a fork branch. */
  public enum Role {
    /** The branch settled as the canonical chain. */
    WINNER,
    /** The branch was orphaned. */
    LOSER,
    /** Not yet resolved (still within the settle-depth window), or an unrecognised wire value. */
    UNDECIDED
  }

  /**
   * Parses the wire's {@code role} string case-insensitively. An unrecognised or {@code null} value
   * maps to {@link Role#UNDECIDED} rather than failing the whole snapshot parse over one unknown
   * enum value — a forward-compatible default (the server may add a role we don't know about yet).
   */
  public static Role parseRole(String raw) {
    if (raw == null) {
      return Role.UNDECIDED;
    }
    return switch (raw.trim().toLowerCase(Locale.ROOT)) {
      case "winner" -> Role.WINNER;
      case "loser" -> Role.LOSER;
      default -> Role.UNDECIDED;
    };
  }
}
