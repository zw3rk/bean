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

import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.storage.EbTxStore;
import java.util.List;
import java.util.Optional;

/**
 * The live fold's certified-EB closure resolver: the in-memory sources, the {@code #193} durable
 * sidecar, and the write-through that keeps the two in step.
 *
 * <p><b>The read half was missing.</b> The live resolver used to be write-through ONLY — it asked
 * {@code LeiosProducerService.ebTxsFor} / the demo relay store, persisted whatever they held, and
 * returned. Only the BOOT resolver ever called {@link EbTxStore#get}. Two consequences: every
 * restart re-downloaded the entire EB history it already owned on disk, and a closure that WAS
 * durable was invisible to the live fold — so a CertRB for it spent the whole targeted-fetch budget
 * and, when no peer served it in that window, folded body-only and dropped transactions bean was
 * holding all along.
 *
 * <p>The read is keyed by the pair {@code (announce slot, EB hash)}, never the slot alone: two EBs
 * can share an announce slot (a slot battle, an equivocating announcer, two announcing RBs on
 * competing branches), so a slot-only read would fold a DIFFERENT EB's transactions. The legacy
 * slot-only records a pre-P1 bean wrote are deliberately NOT served here — the boot resolver serves
 * them behind a loud banner, where an operator can see it and refold, and the live fold must not
 * silently apply a closure it cannot bind to the EB the certificate names.
 *
 * <p>This is a pure lookup seam: no thread, no wait, no network. A genuinely absent closure still
 * resolves to empty, and {@code EbFoldingBlockSink.obtainClosure} takes exactly the fetch path it
 * took before.
 */
public final class LeiosSidecarClosures {

  private LeiosSidecarClosures() {}

  /**
   * The live fold's resolver over {@code inMemory} and the durable {@code sidecar}: resolve from
   * memory and write through (#193 — this is what makes the boot re-fold replayable), else read the
   * sidecar back. {@code sidecar == null} (non-Leios, no store) ⇒ the bare in-memory resolver,
   * behaviour-identical to the historical wiring.
   *
   * <p>Every lookup also marks {@code (slot, ebHash)} certified in the sidecar ({@link
   * EbTxStore#markCertified}): a resolver is only ever asked for a certified EB's closure, and
   * the mark is what keeps that closure out of the sidecar's uncertified-EB collection.
   */
  public static EbFoldingBlockSink.ClosureResolver live(
      EbFoldingBlockSink.ClosureResolver inMemory, EbTxStore sidecar) {
    if (sidecar == null) {
      return inMemory;
    }
    return (slot, ebHash) -> {
      // S-EBTX-GROW: every caller of a ClosureResolver asks for the closure of a CERTIFIED EB (the
      // one a CertRB's parent announced: EbFoldingBlockSink.heldClosure, MempoolPruneBlockSink).
      // Record that before anything else — including when the closure is not held yet — so the
      // sidecar's uncertified-EB collection never drops a closure the chain references, even one
      // a repair lands later for a CertRB that was conceded body-only.
      sidecar.markCertified(slot, ebHash);
      Optional<List<byte[]>> resolved = inMemory.resolve(slot, ebHash);
      if (resolved.isPresent() && !resolved.get().isEmpty()) {
        // #193 persist-through: first-writer-wins per (slot, EB hash) — an EB's closure is
        // immutable, so the two fold sinks sharing this resolver never double-write.
        if (!sidecar.contains(slot, ebHash)) {
          sidecar.put(slot, ebHash, resolved.get());
        }
        return resolved;
      }
      // The read half. A closure already durable on disk is HELD, not missing: never re-fetch it.
      // getLegacyBySlot is deliberately not consulted (see the class doc).
      return sidecar.get(slot, ebHash).filter(txs -> !txs.isEmpty());
    };
  }

  /**
   * A side-effect-free "is this closure already held?" resolver over the same sources as {@link
   * #live} (ZD80): in-memory first, then the durable sidecar, but it never calls {@link
   * EbTxStore#markCertified} and never writes through. The closure prefetch pool asks this at
   * ANNOUNCE time, when the EB is not known to be certified; asking {@link #live} there would mark
   * every announced EB certified and defeat the sidecar's uncertified-EB collection.
   */
  public static EbFoldingBlockSink.ClosureResolver peek(
      EbFoldingBlockSink.ClosureResolver inMemory, EbTxStore sidecar) {
    if (sidecar == null) {
      return inMemory;
    }
    return (slot, ebHash) -> {
      Optional<List<byte[]>> resolved = inMemory.resolve(slot, ebHash);
      if (resolved.isPresent() && !resolved.get().isEmpty()) {
        return resolved;
      }
      return sidecar.get(slot, ebHash).filter(txs -> !txs.isEmpty());
    };
  }
}
