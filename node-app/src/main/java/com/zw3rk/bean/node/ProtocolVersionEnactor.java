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

import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Keeps the served protocol parameters' <b>protocol version</b> current with the followed chain —
 * increment 6 step 3 of the live-pparams enactment milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}). Each followed Conway block's header carries
 * the protocol version it was minted under (header_body idx 9); for a valid block on the chain that
 * is the <em>enacted</em> version. When it changes (e.g. van Rossem PV10 → PV11) this enacts the
 * bump into the served PParams ({@link Enact#applyHardFork}, replacing positional idx 12) so {@code
 * query protocol-parameters} reflects the chain <b>exactly, without re-running the vote tally</b>.
 *
 * <p>This is the precise-but-partial path: it gets the protocol version right; other parameters a
 * fork may change (e.g. the cost model, via a ratified {@code ParameterChange}) need the full
 * tally-driven enactment (steps 4–5). It composes with that — both write through the same served
 * pparams.
 *
 * <p>Decoupled from the serving state via a {@code currentPParams} supplier + {@code enact}
 * consumer (so it is unit-testable and so a later {@code ParameterChange} enactment that also
 * writes the served pparams is always applied onto the latest blob). {@code synchronized} (the
 * follow thread applies blocks; the supplier/consumer touch the volatile served pparams).
 */
public final class ProtocolVersionEnactor implements BlockSink {

  private final Supplier<byte[]> currentPParams;
  private final Consumer<byte[]> enact;
  private long major;
  private long minor;

  /**
   * @param currentPParams reads the current served PParams CBOR (the Conway positional array)
   * @param enact applies an updated served PParams CBOR (e.g. {@code
   *     SnapshotNodeQueryState::enact})
   */
  public ProtocolVersionEnactor(Supplier<byte[]> currentPParams, Consumer<byte[]> enact) {
    this.currentPParams = currentPParams;
    this.enact = enact;
    ProtocolVersion pv = Enact.protocolVersionOf(currentPParams.get());
    this.major = pv.major();
    this.minor = pv.minor();
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    try {
      BlockView block = BlockView.decode(rawBlock);
      if (!block.isConway()) {
        return; // only the Conway tip carries a protocol version we serve
      }
      observe(block.header().protocolMajor(), block.header().protocolMinor());
    } catch (RuntimeException e) {
      // Never stall the follow loop on a serving-update failure; a stale served PV is degraded but
      // recoverable, a wedged follower is not.
      System.err.println("protocol-version enactment skipped for a block: " + e);
    }
  }

  /**
   * Enact a protocol-version change into the served pparams when the followed chain's version
   * differs from the one currently served. Package-visible for unit testing without a full block.
   */
  synchronized void observe(long newMajor, long newMinor) {
    if (newMajor == major && newMinor == minor) {
      return; // unchanged — nothing to enact
    }
    enact.accept(
        Enact.applyHardFork(currentPParams.get(), new ProtocolVersion(newMajor, newMinor)));
    major = newMajor;
    minor = newMinor;
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    // The protocol version is monotonic across a chain and changes only at an epoch/fork boundary;
    // a
    // rollback within the shallow volatile fragment cannot un-cross a fork, so there is nothing to
    // undo (a deep reorg is out of scope, as for GovernanceTracker).
  }
}
