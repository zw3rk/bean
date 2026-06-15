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
 * the protocol version it was minted under (header_body idx 9). Its <b>major</b> tracks the enacted
 * major — a hard fork bumps the enacted major and subsequent blocks carry it — so when the major
 * changes (e.g. van Rossem PV10 → PV11) this enacts the bump into the served PParams ({@link
 * Enact#applyHardFork}, replacing positional idx 12) so {@code query protocol-parameters} reflects
 * the chain <b>exactly, without re-running the vote tally</b>.
 *
 * <p>The header <b>minor</b> is deliberately <em>not</em> tracked: it is the producing node's own
 * software protocol minor — a per-block signal that differs across SPOs — not the
 * governance-enacted ledger minor. A stock cardano-node serves the enacted minor (historically 0)
 * even while block headers carry a non-zero minor; a soak cross-check caught bean serving a
 * producer's minor 69 here. The served minor therefore stays the enacted value (reset to 0 across a
 * hard fork, per the hard-fork combinator).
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

  /**
   * @param currentPParams reads the current served PParams CBOR (the Conway positional array)
   * @param enact applies an updated served PParams CBOR (e.g. {@code
   *     SnapshotNodeQueryState::enact})
   */
  public ProtocolVersionEnactor(Supplier<byte[]> currentPParams, Consumer<byte[]> enact) {
    this.currentPParams = currentPParams;
    this.enact = enact;
    this.major = Enact.protocolVersionOf(currentPParams.get()).major();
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
   * Enact a protocol-version <b>major</b> change observed on the followed chain into the served
   * pparams. Only the major is taken from the header; the {@code newMinor} argument (the producing
   * node's software protocol minor) is deliberately ignored — see the class doc. A hard fork bumps
   * the major and resets the ledger minor to 0, so the served version follows to {@code (newMajor,
   * 0)}. Package-visible for unit testing without a full block.
   */
  synchronized void observe(long newMajor, long newMinor) {
    if (newMajor == major) {
      return; // major unchanged — the served version already reflects the enacted (major, minor)
    }
    enact.accept(Enact.applyHardFork(currentPParams.get(), new ProtocolVersion(newMajor, 0)));
    major = newMajor;
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    // The protocol version is monotonic across a chain and changes only at an epoch/fork boundary;
    // a
    // rollback within the shallow volatile fragment cannot un-cross a fork, so there is nothing to
    // undo (a deep reorg is out of scope, as for GovernanceTracker).
  }
}
