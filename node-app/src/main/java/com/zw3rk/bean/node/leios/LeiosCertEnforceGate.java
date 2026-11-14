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
package com.zw3rk.bean.node.leios;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * F5: whether the Leios certificate verdict is acted on right now — fresh application or
 * reapplication. One instance is shared by the node's fold sinks (UTxO, σ, governance).
 *
 * <p>Upstream checks the certificate only when it <em>applies</em> a CertRB. It skips the check
 * when it <em>reapplies</em> a block it adopted before: {@code ReapplyVal} is "exactly the same as
 * ApplyVal below, except skipping checks where possible, since this is reapplication"
 * (ouroboros-consensus {@code 1f2984cc}, {@code
 * Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:580-622} against {@code :623-667}). bean reapplies
 * its own chain store in two places: the boot replays, before the follow starts, and the deep
 * re-anchor re-derive ({@code DeepReanchorRederive}). In both, the σ tracker can already be epochs
 * past the CertRB, and the committee cache keeps only the last few epochs, so the verifier answers
 * UNVERIFIABLE. Refusing then would refuse the node's own adopted chain and wedge it.
 *
 * <p>So the verdict binds only while the gate is {@link #enforcing()}: armed once the boot replays
 * are done ({@link #armLive}), and not inside a {@link #reapply} scope. A gate made by {@link
 * #live()} is armed from the start: a sink nobody declared a replay for checks every block.
 */
public final class LeiosCertEnforceGate {

  private final AtomicBoolean live;
  private final AtomicInteger reapplying = new AtomicInteger();

  private LeiosCertEnforceGate(boolean live) {
    this.live = new AtomicBoolean(live);
  }

  /** A gate that acts on the verdict from the start. */
  public static LeiosCertEnforceGate live() {
    return new LeiosCertEnforceGate(true);
  }

  /** A gate that acts on the verdict only after {@link #armLive}: the boot replays run first. */
  public static LeiosCertEnforceGate afterBootReplay() {
    return new LeiosCertEnforceGate(false);
  }

  /** The boot replays are done; from now on a fresh application acts on the verdict. */
  public void armLive() {
    live.set(true);
  }

  /** Whether a verdict other than VALID refuses the block now. */
  public boolean enforcing() {
    return live.get() && reapplying.get() == 0;
  }

  /** A reapplication of the node's own adopted chain, for as long as the scope is open. */
  public Scope reapply() {
    reapplying.incrementAndGet();
    return new Scope(reapplying);
  }

  /** Closes a {@link #reapply} scope exactly once. */
  public static final class Scope implements AutoCloseable {
    private final AtomicInteger reapplying;
    private final AtomicBoolean open = new AtomicBoolean(true);

    private Scope(AtomicInteger reapplying) {
      this.reapplying = reapplying;
    }

    @Override
    public void close() {
      if (open.compareAndSet(true, false)) {
        reapplying.decrementAndGet();
      }
    }
  }
}
