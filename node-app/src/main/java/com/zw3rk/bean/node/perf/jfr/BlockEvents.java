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
package com.zw3rk.bean.node.perf.jfr;

import com.zw3rk.bean.observability.jfr.BeanEventNames;
import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * The block-lifecycle JFR events emitted on the live follow/adopt path (node-app). Each carries
 * {@code blockHash} (and where known {@code slot}/{@code blockNo}) so the offline {@code bean-perf}
 * analyser can join the per-block timeline {@code Noticed → Requested → Fetched → Validated →
 * Adopted (→ Announced)} and reduce it to propagation CDFs (lode/plan/live-performance-framework.md
 * §2/§5).
 *
 * <p>{@code @StackTrace(false)} keeps emission cheap (no stack capture). When no recording enables
 * the event, {@link Event#shouldCommit()} is a cheap volatile read and the field writes are elided
 * — the live path is untaxed (the no-recording invariant, §9).
 */
public final class BlockEvents {

  private BlockEvents() {}

  /** A header was first seen via ChainSync roll-forward. */
  @Name(BeanEventNames.BLOCK_NOTICED)
  @Label("Block Noticed")
  @Category({"bean", "block"})
  @StackTrace(false)
  public static final class Noticed extends Event {
    @Label("Block Hash")
    public String blockHash;

    @Label("Slot")
    public long slot;

    @Label("Block No")
    public long blockNo;

    @Label("Header Bytes")
    public int headerBytes;

    @Label("Network Magic")
    public long networkMagic;
  }

  /** A block body was requested via BlockFetch. */
  @Name(BeanEventNames.BLOCK_REQUESTED)
  @Label("Block Requested")
  @Category({"bean", "block"})
  @StackTrace(false)
  public static final class Requested extends Event {
    @Label("Block Hash")
    public String blockHash;

    @Label("Slot")
    public long slot;

    @Label("Network Magic")
    public long networkMagic;
  }

  /** A block body's bytes arrived via BlockFetch. */
  @Name(BeanEventNames.BLOCK_FETCHED)
  @Label("Block Fetched")
  @Category({"bean", "block"})
  @StackTrace(false)
  public static final class Fetched extends Event {
    @Label("Block Hash")
    public String blockHash;

    @Label("Slot")
    public long slot;

    @Label("Block Bytes")
    public int blockBytes;

    @Label("Network Magic")
    public long networkMagic;
  }

  /** A block passed (or was monitored through) CONS-1 / phase-1 validation. */
  @Name(BeanEventNames.BLOCK_VALIDATED)
  @Label("Block Validated")
  @Category({"bean", "block"})
  @StackTrace(false)
  public static final class Validated extends Event {
    @Label("Block Hash")
    public String blockHash;

    @Label("Validate Mode")
    public String validateMode;

    @Label("Header Verify Nanos")
    public long headerNanos;

    @Label("Witness Verify Nanos")
    public long witnessNanos;

    @Label("Apply Nanos")
    public long applyNanos;

    @Label("Network Magic")
    public long networkMagic;
  }

  /** A block was persisted and applied — adopted onto our chain. */
  @Name(BeanEventNames.BLOCK_ADOPTED)
  @Label("Block Adopted")
  @Category({"bean", "block"})
  @StackTrace(false)
  public static final class Adopted extends Event {
    @Label("Block Hash")
    public String blockHash;

    @Label("Slot")
    public long slot;

    @Label("Block No")
    public long blockNo;

    @Label("Tip Delta Slots")
    public long tipDeltaSlots;

    @Label("Network Magic")
    public long networkMagic;
  }

  /** A block (its header) was announced to a downstream peer. */
  @Name(BeanEventNames.BLOCK_ANNOUNCED)
  @Label("Block Announced")
  @Category({"bean", "block"})
  @StackTrace(false)
  public static final class Announced extends Event {
    @Label("Block Hash")
    public String blockHash;

    @Label("Peer")
    public String peer;

    @Label("Network Magic")
    public long networkMagic;
  }
}
