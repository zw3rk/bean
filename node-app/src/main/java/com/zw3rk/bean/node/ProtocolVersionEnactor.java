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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.function.Supplier;

/**
 * <b>Observes</b> the protocol version a followed Conway header was minted under (header_body idx
 * 9) — for visibility only. It does <em>not</em> change the served protocol parameters.
 *
 * <p><b>Why observe, not enact (the fix).</b> An earlier version enacted the header's <b>major</b>
 * into the served PParams, assuming "header major == enacted major". That assumption is FALSE
 * during hard-fork <b>signalling</b>: a block producer stamps the next major into its headers to
 * vote a fork in, while the ENACTED major is still the lower one and the network accepts those
 * headers under the lower rules. Live Preview data showed headers carrying PV12 from epoch 1323
 * while the certified snapshot's enacted major was 11 — so enacting the header major would have
 * served the wrong (signalled) version. This is the same class of bug the header <b>minor</b>
 * already avoids: the minor is the producer's software signal (a soak caught bean serving a
 * producer's minor 69), never the enacted ledger minor. The major is identical — a producer signal,
 * not authority.
 *
 * <p><b>Where the served version actually comes from.</b> The enacted protocol version changes only
 * via a ratified {@code HardForkInitiation}, applied by {@link GovernanceEnactor} (its RATIFY/ENACT
 * loop writes the new {@code [major, minor]} into the served PParams). The snapshot's pparams carry
 * the enacted version at bootstrap. So this class only logs once when headers SIGNAL a major above
 * the served/enacted one — a heads-up that a fork is being voted on — and never writes the pparams.
 *
 * <p>{@code synchronized}: the follow thread applies blocks; the supplier reads the volatile served
 * pparams.
 */
public final class ProtocolVersionEnactor implements BlockSink {

  private static final System.Logger LOG = System.getLogger(ProtocolVersionEnactor.class.getName());

  private final Supplier<byte[]> currentPParams;
  /**
   * AD26: the highest major already logged as signalled, or -1 when none is pending. Once per
   * signalled major, not once per process: a later, higher fork is a new heads-up, and a signalled
   * major the served version has reached (enacted) is cleared.
   */
  private long lastSignalledMajor = -1;

  private long signalsLogged;

  /**
   * @param currentPParams reads the current served PParams CBOR (the Conway positional array), kept
   *     current by {@link GovernanceEnactor}; used only to compare against a header's signalled
   *     major
   */
  public ProtocolVersionEnactor(Supplier<byte[]> currentPParams) {
    this.currentPParams = currentPParams;
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    try {
      BlockView block = BlockView.decodeHeaderOnly(rawBlock);
      if (!block.isConway()) {
        return; // only the Conway tip carries a protocol version we serve
      }
      observe(block.header().protocolMajor(), block.header().protocolMinor());
    } catch (RuntimeException e) {
      // Never stall the follow loop on a serving-update failure; a stale served PV is degraded but
      // recoverable, a wedged follower is not.
      LOG.log(System.Logger.Level.WARNING, "protocol-version enactment skipped for a block: " + e);
    }
  }

  @Override
  public synchronized void applyDecoded(com.zw3rk.bean.consensus.runtime.PreDecodedBlock pre) {
    if (pre.decoded() && pre.view() != null) {
      try {
        BlockView block = pre.view();
        if (!block.isConway()) {
          return;
        }
        observe(block.header().protocolMajor(), block.header().protocolMinor());
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING, "protocol-version enactment skipped for a block: " + e);
      }
      return;
    }
    applyBlock(pre.point(), pre.rawBlock());
  }

  /**
   * Observe a header's protocol version. Does NOT change the served pparams: the enacted version is
   * governance-driven (see the class doc), and a header major may merely SIGNAL a fork. Logs once
   * when a header signals a major above the served/enacted one. The {@code newMinor} is ignored
   * (the producer's software signal). Package-visible for unit testing without a full block.
   */
  synchronized void observe(long newMajor, long newMinor) {
    byte[] served = currentPParams.get();
    if (served == null) {
      return; // no served pparams (from-genesis, no snapshot) — no enacted major to compare against
    }
    long enactedMajor = Enact.protocolVersionOf(served).major();
    if (enactedMajor >= lastSignalledMajor) {
      lastSignalledMajor = -1; // AD26: the signalled fork was enacted; the alarm is armed again
    }
    if (newMajor > enactedMajor && newMajor > lastSignalledMajor) {
      lastSignalledMajor = newMajor;
      signalsLogged++;
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "[pvenact] headers signal protocol major %d (enacted %d) — hard-fork signalling; the"
                  + " served version follows GOVERNANCE enactment, not the header",
              newMajor, enactedMajor));
    }
  }

  /** How many hard-fork signalling lines were logged (for tests). */
  synchronized long signalsLogged() {
    return signalsLogged;
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    // The protocol version is monotonic across a chain and changes only at an epoch/fork boundary;
    // a
    // rollback within the shallow volatile fragment cannot un-cross a fork, so there is nothing to
    // undo (a deep reorg is out of scope, as for GovernanceTracker).
  }
}
