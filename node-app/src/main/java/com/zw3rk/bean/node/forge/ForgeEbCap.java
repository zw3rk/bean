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

import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An optional cap on the size of the endorser block the producer announces, for A/B tests of voter
 * timeliness (stock voters fully apply every EB tx they had to fetch inside a 4 s window).
 *
 * <p>{@code -Dcardano.bean.forge.ebMaxTxs=<N>} keeps at most N transactions; {@code
 * -Dcardano.bean.forge.ebMaxClosureBytes=<B>} keeps a prefix whose summed transaction sizes stay
 * within B. Both default to 0 = off, which returns the input list untouched. The cap is a PREFIX of
 * the overflow (mempool order, parents before children), so it stays ancestor-closed; cut
 * transactions are simply not placed in the EB, are never reserved, and stay in the mempool.
 */
public final class ForgeEbCap {

  public static final String MAX_TXS_PROPERTY = "cardano.bean.forge.ebMaxTxs";
  public static final String MAX_BYTES_PROPERTY = "cardano.bean.forge.ebMaxClosureBytes";

  private ForgeEbCap() {}

  /** The configured tx cap; absent, negative or non-numeric means off (0). */
  public static long configuredMaxTxs() {
    return parse(MAX_TXS_PROPERTY);
  }

  /** The configured closure byte cap; absent, negative or non-numeric means off (0). */
  public static long configuredMaxClosureBytes() {
    return parse(MAX_BYTES_PROPERTY);
  }

  private static long parse(String property) {
    try {
      return Math.max(0L, Long.parseLong(System.getProperty(property, "0").trim()));
    } catch (NumberFormatException e) {
      return 0L;
    }
  }

  /** The boot-line spelling of a cap: {@code off} or the number. */
  public static String describe(long cap) {
    return cap > 0 ? Long.toString(cap) : "off";
  }

  /**
   * The longest prefix of {@code overflow} within both caps (0 = no cap). Returns {@code overflow}
   * itself when nothing is cut.
   */
  public static List<Mempool.Tx> prefix(
      List<Mempool.Tx> overflow, long maxTxs, long maxClosureBytes) {
    if (overflow == null || (maxTxs <= 0 && maxClosureBytes <= 0)) {
      return overflow;
    }
    long bytes = 0;
    int keep = 0;
    for (Mempool.Tx tx : overflow) {
      if (maxTxs > 0 && keep >= maxTxs) {
        break;
      }
      if (maxClosureBytes > 0 && bytes + tx.size() > maxClosureBytes) {
        break;
      }
      bytes += tx.size();
      keep++;
    }
    return keep == overflow.size() ? overflow : List.copyOf(overflow.subList(0, keep));
  }

  /** Truncation counters. */
  public static final class Stats {
    private final AtomicLong truncated = new AtomicLong();
    private final AtomicLong txsCut = new AtomicLong();

    public void count(int kept, int total) {
      truncated.incrementAndGet();
      txsCut.addAndGet(Math.max(0, total - kept));
    }

    public long truncated() {
      return truncated.get();
    }

    public long txsCut() {
      return txsCut.get();
    }

    /** Prometheus text. */
    public String prometheus() {
      return "# HELP bean_forge_eb_truncated_total EBs truncated by the ebMaxTxs/ebMaxClosureBytes"
          + " cap\n# TYPE bean_forge_eb_truncated_total counter\n"
          + "bean_forge_eb_truncated_total "
          + truncated.get()
          + "\n# HELP bean_forge_eb_cut_txs_total Transactions left out of EBs by the cap\n"
          + "# TYPE bean_forge_eb_cut_txs_total counter\n"
          + "bean_forge_eb_cut_txs_total "
          + txsCut.get()
          + "\n";
    }
  }
}
