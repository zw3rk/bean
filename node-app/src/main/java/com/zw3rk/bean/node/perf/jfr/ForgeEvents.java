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
 * Forge-timeliness JFR events emitted by the block producer (node-app) — the data behind "am I
 * forging on time, am I losing slots I should win?" (lode/plan/live-performance-framework.md §0/§8
 * D9). Emitted from the producer driver (which holds the slot clock) rather than the consensus
 * forge loop, so {@code firstByteDelayMs} — the lag from slot start to a forged block — is
 * available.
 */
public final class ForgeEvents {

  private ForgeEvents() {}

  /**
   * A slot leadership outcome. {@code reason} is the normalized led-slot taxonomy used by the CSV
   * denominator; {@code eligibleLed} marks rows that count toward adopted / eligible led slots.
   */
  @Name(BeanEventNames.FORGE_LEADERSHIP)
  @Label("Forge Leadership")
  @Category({"bean", "forge"})
  @StackTrace(false)
  public static final class Leadership extends Event {
    @Label("Slot")
    public long slot;

    @Label("Forged")
    public boolean forged;

    @Label("Reason")
    public String reason;

    @Label("Eligible Led")
    public boolean eligibleLed;
  }

  /** A block this node forged, and how late after slot start its bytes were ready. */
  @Name(BeanEventNames.FORGE_FORGED)
  @Label("Block Forged")
  @Category({"bean", "forge"})
  @StackTrace(false)
  public static final class Forged extends Event {
    @Label("Slot")
    public long slot;

    @Label("Block No")
    public long blockNo;

    @Label("First-byte Delay (ms)")
    public long firstByteDelayMs;
  }
}
