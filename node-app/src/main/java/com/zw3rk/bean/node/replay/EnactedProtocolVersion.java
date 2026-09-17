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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import java.util.List;

/**
 * The <b>enacted</b> protocol-major version per Conway epoch, vendored per network from koios
 * {@code epoch_params._epoch_no=N .protocol_major} (which reports the <em>enacted</em> major per
 * epoch) — the from-genesis phase-2 soak's correct protocol-version source (ADR-0027 G4 / the V3
 * variant-C fix).
 *
 * <p><b>Why this exists — the header PV ≠ the enacted PV in the HF window.</b> {@link
 * Phase2GenesisSoak#observeChunk} originally sourced each Conway block's protocol major from the
 * block <b>header</b> ({@code header_body}'s {@code protocol_version = [major, minor]}). But a
 * block-producer <em>advertises</em> a protocol-version upgrade in its header <b>before</b>
 * consensus enacts it: across a hard-fork window the header major runs <em>ahead</em> of the
 * enacted major (e.g. on preprod a header advertising {@code 10} was validated by the node under
 * enacted {@code 9}; around the e294 vanRossem boundary a header may advertise {@code 11} while the
 * enacted major is still {@code 10}). The ledger costs scripts (and sizes the PV9 stake deposit)
 * against the <b>enacted</b> version, so the soak must too — otherwise a pre-vanRossem V3 division
 * script in the HF window is costed under variant E (the header's advertised {@code 11}) instead of
 * the deployed variant C (the enacted {@code 10}), reproducing the V3 budget over-count the C/E
 * split fixes.
 *
 * <p><b>The enacted-PV schedule (preprod — koios ground truth).</b> Verified against koios {@code
 * epoch_params} {@code protocol_major} across the full pre-Conway + Conway history (ADR-0027 G3 —
 * the pre-Conway backfill): {@code 2} (Shelley) at e4, {@code 3} (Allegra) at e5, {@code 4} (Mary)
 * at e6, {@code 5} (Alonzo) at e7–8, {@code 6} (Alonzo) at e9–11, {@code 7} (Babbage) at e12–50,
 * {@code 8} (Babbage) at e51–162, {@code 9} (Conway Chang) at e163–180, {@code 10} at e181–293,
 * {@code 11} (vanRossem) at e294+. NOTE these PV boundaries do NOT align with the {@code
 * cost_models} RLE change points the {@link EpochCostModelTable} keys on
 * (e7/e13/e51/e163/e180/e289) — so the enacted PV genuinely needs its own per-epoch boundaries, not
 * the cost-model table's segments. The pre-Chang PVs (Alonzo pv5/6, Babbage pv7/8) all select
 * cost-model variant A for V1/V2 (the {@code pv < changPV(9)} arm of {@link
 * com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate#forLanguageAndProtocol}), so
 * the exact pre-Conway PV mostly matters as the correct era/variant witness; refining it from the
 * old lumped "{@code ≤162 = 8}" placeholder to the real pv5/6/7/8 boundaries keeps the lookup
 * faithful to the chain (and future-proofs any PV-keyed pre-Conway logic).
 *
 * <p><b>Immutable + thread-confined.</b> The boundaries are network constants; {@link #forSlot} /
 * {@link #forEpoch} are pure lookups, safe to share across the soak's worker threads.
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by {@link GenesisReplayMain} (a {@code main()} driver). Its output is
 * a per-slot protocol version for that driver — a <b>harness result, not consensus evidence</b>: the node never consults it to
 * accept, reject, forge or serve anything, and a divergence here cannot by itself corrupt node
 * state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class EnactedProtocolVersion {

  /** One enacted-PV step: the protocol major in force from {@code fromEpoch} (inclusive) onward. */
  private record Boundary(long fromEpoch, int protocolMajor) {}

  private final EpochSchedule epochs;

  /** The enacted-PV boundaries, ascending by {@code fromEpoch}. */
  private final List<Boundary> boundaries;

  private EnactedProtocolVersion(EpochSchedule epochs, List<Boundary> boundaries) {
    this.epochs = epochs;
    this.boundaries = List.copyOf(boundaries);
  }

  /**
   * The vendored enacted-PV schedule for {@code network}, or {@code null} when none is vendored for
   * it. Today only {@code preprod} (the from-genesis soak network) is vendored; other networks
   * return {@code null} so the soak falls back to the block-header PV.
   *
   * <p>preprod (koios-verified, full history — ADR-0027 G3): Shelley PV2 from e4, Allegra PV3 from
   * e5, Mary PV4 from e6, Alonzo PV5 from e7, PV6 from e9, Babbage PV7 from e12, PV8 from e51,
   * Conway PV9 from e163, PV10 from e181, PV11 from e294. The first boundary is PV1 (Byron) from
   * epoch 0 to keep the lookup total — any slot before the first recorded boundary maps to it.
   */
  public static EnactedProtocolVersion forNetwork(String network) {
    if (!"preprod".equals(network)) {
      return null;
    }
    return new EnactedProtocolVersion(
        EpochSchedule.forNetwork("preprod"),
        List.of(
            new Boundary(0, 1), // Byron (pre-Shelley) — PV1; keeps the lookup total
            new Boundary(4, 2), // Shelley HF (PV2): epoch 4
            new Boundary(5, 3), // Allegra HF (PV3): epoch 5
            new Boundary(6, 4), // Mary HF (PV4): epoch 6
            new Boundary(7, 5), // Alonzo HF (PV5): epochs 7–8 (PlutusV1 activates)
            new Boundary(9, 6), // intra-Alonzo PV6: epochs 9–11
            new Boundary(12, 7), // Babbage HF (PV7): epochs 12–50 (PlutusV2 reported from e13)
            new Boundary(51, 8), // intra-Babbage PV8 (Valentine): epochs 51–162
            new Boundary(163, 9), // Chang HF enacted (Conway, PV9): epochs 163–180
            new Boundary(181, 10), // intra-Conway PV10: epochs 181–293
            new Boundary(294, 11))); // vanRossem HF enacted (PV11): epochs 294+
  }

  /** The enacted protocol major in force at the epoch the absolute {@code slot} falls in. */
  public int forSlot(long slot) {
    return forEpoch(epochs.epochOf(slot));
  }

  /**
   * The enacted protocol major in force at {@code epoch} (the last boundary whose start ≤ epoch).
   */
  public int forEpoch(long epoch) {
    int major = boundaries.getFirst().protocolMajor();
    for (Boundary b : boundaries) {
      if (b.fromEpoch() <= epoch) {
        major =
            b.protocolMajor(); // boundaries are ascending; keep the last whose fromEpoch ≤ epoch
      } else {
        break;
      }
    }
    return major;
  }
}
