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
package com.zw3rk.bean.consensus;

/**
 * Forge-clock callbacks for one {@link ForgeLoop}. Defaults do nothing, so an unwired loop — and a
 * trace-off node, whose installer builds the payload only when the sink is on — does not allocate a
 * trace. Consensus does not depend on the observability API; the node installs one listener.
 *
 * <p>One {@link #leadershipCheckStarted} per {@code forgeSlotFor} entry. A {@code TIP_MOVED} retry
 * in that same entry does not start another check and does not decide leadership again. {@link
 * #didntAdopt} runs only after {@link #blockForged}.
 */
public interface ForgeTrace {

  /** No callbacks. The loop's default. */
  ForgeTrace NONE = new ForgeTrace() {};

  /** Slot leadership check began. One call per {@code forgeSlotFor} entry, at its start. */
  default void leadershipCheckStarted(long slot) {}

  /**
   * Leadership is known. {@code led} is true for a live lottery win and for a schedule-cache hit.
   * False is the not-leader verdict.
   */
  default void leadershipDecided(long slot, boolean led) {}

  /**
   * A leader slot returned before a block existed, and the site already had this reason string.
   * Bean text, not a Haskell {@code CannotForge} constructor.
   */
  default void cannotForge(long slot, String reason) {}

  /**
   * The block object exists, before the append. {@code prevHashOrNull} is null when the block
   * extends genesis; the installer maps that to the {@code GenesisHash} sentinel.
   */
  default void blockForged(long slot, byte[] hash, long blockNo, byte[] prevHashOrNull) {}

  /**
   * The append committed this block. {@code blockSize} is the Conway/Dijkstra header estimate
   * (raw header length + declared body size + 10), not {@code bodySize} and not the assembled
   * block length. Called before announce publish and before the push offer.
   */
  default void blockAdopted(long slot, byte[] hash, long blockSize) {}

  /** The append refused a block {@link #blockForged} already reported. Nothing is published. */
  default void didntAdopt(long slot, byte[] hash) {}
}
