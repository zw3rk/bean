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

import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The multi-peer path's ledger gate on a candidate branch (finding <b>A1</b> of the 2026-09-08
 * adversarial review).
 *
 * <p><b>What A1 was.</b> {@code FullNodeMain} built and configured a {@link BlockValidator} and
 * handed it only to the <em>single-peer</em> follow, where it genuinely enforces — in enforce mode
 * {@code check()} throws and the block is never persisted. {@code followMultiPeer} took no
 * validator at all. Its branch builder checks fetched-block identity, body commitment, size and
 * wire strictness, and none of those establish transaction authorization or value conservation. A
 * candidate whose header and body commitments were sound but whose transactions broke a ledger rule
 * therefore reached {@code ReorgCoordinator.reorg} and changed canonical state unchecked.
 *
 * <p><b>What this closes, and what it does not.</b> This is deliberately two different things:
 *
 * <ul>
 *   <li><b>Forward extension</b> — the candidate's common ancestor IS our current tip. The live
 *       view is then, by definition, the ancestor view, so the branch can be judged properly:
 *       ordered, threaded block by block through one overlay, exactly as the chain would apply it.
 *       This is a complete semantic check for that case, and it is the overwhelmingly common one.
 *   <li><b>A branch forking below the tip</b> — the ancestor UTxO, reward accounts, certificate and
 *       governance state, and the protocol version historically enacted at that ancestor, are not
 *       reconstructible here. This gate does <b>not</b> guess. Note in particular that {@code
 *       BlockValidator.forkFor} capturing the current enacted major by value is <em>not</em>
 *       historical isolation: it is a copy of what is enacted now, which is the wrong answer for an
 *       older ancestor and for an enactment occurring inside the candidate itself. So such a branch
 *       reports {@link Decision#STATE_UNAVAILABLE}, and in enforce mode adoption is refused rather
 *       than performed unchecked.
 * </ul>
 *
 * <p>The same applies to a block this gate cannot decode into a Conway-shaped body: a Dijkstra or
 * Leios-EB-bearing candidate is not covered by the Conway phase-1 rules invoked here, so it is
 * reported unavailable rather than waved through as "no divergences found".
 *
 * <p><b>Posture.</b> {@code -Dcardano.bean.multipeer.ledgerGate=off|monitor|enforce}, default
 * {@code monitor}. Monitor logs the verdict and adopts anyway; that is persist-only, and is
 * explicitly <em>not</em> the same claim as having validated the branch. Every live bean follower
 * runs the multi-peer path, so enforcing by default would change consensus admission on every
 * deployment at once; the soak-then-flip discipline used for the header and phase-2 gates applies
 * here too.
 */
public final class MultiPeerBranchLedgerGate implements ChainDbReorgExecutor.BranchLedgerValidator {

  private static final System.Logger LOG =
      System.getLogger(MultiPeerBranchLedgerGate.class.getName());

  /** How the gate behaves when it disagrees, or cannot judge. */
  public enum Mode {
    /** Not consulted at all — the pre-A1 behaviour, for a path that deliberately wants it. */
    OFF,
    /** Judge and log; adopt regardless. Persist-only, not "validated". */
    MONITOR,
    /** Judge and refuse: a divergent OR unjudgeable candidate is not adopted. */
    ENFORCE;

    /** Parse the {@code -D} property; anything unrecognised falls back to the safe default. */
    public static Mode parse(String raw) {
      if (raw == null || raw.isBlank()) {
        return MONITOR;
      }
      return switch (raw.trim().toLowerCase(Locale.ROOT)) {
        case "off", "false" -> OFF;
        case "enforce", "true" -> ENFORCE;
        default -> MONITOR;
      };
    }
  }

  public static final String MODE_PROPERTY = "cardano.bean.multipeer.ledgerGate";

  private final BlockValidator validator;
  private final Mode mode;
  private final boolean strictWireEnforce;

  private final AtomicLong validated = new AtomicLong();
  private final AtomicLong divergent = new AtomicLong();
  private final AtomicLong unavailable = new AtomicLong();
  private final AtomicLong refused = new AtomicLong();

  public MultiPeerBranchLedgerGate(
      BlockValidator validator, Mode mode, boolean strictWireEnforce) {
    this.validator = validator;
    this.mode = mode;
    this.strictWireEnforce = strictWireEnforce;
  }

  /** The configured mode, read once from {@link #MODE_PROPERTY}. */
  public static Mode configuredMode() {
    return Mode.parse(System.getProperty(MODE_PROPERTY));
  }

  public Mode mode() {
    return mode;
  }

  public long validatedBranches() {
    return validated.get();
  }

  public long divergentBranches() {
    return divergent.get();
  }

  public long unavailableBranches() {
    return unavailable.get();
  }

  public long refusedBranches() {
    return refused.get();
  }

  @Override
  public Verdict validate(boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
    if (mode == Mode.OFF || validator == null || branch == null || branch.isEmpty()) {
      return Verdict.valid();
    }
    if (!forwardExtend) {
      return unavailableVerdict(
          "candidate forks below our tip; its ancestor UTxO/accounts/certs/governance and the "
              + "protocol version enacted at that ancestor are not reconstructible here, and "
              + "judging it against live-tip state would be the wrong state");
    }

    List<BlockValidator.BranchBlock> blocks = new ArrayList<>(branch.size());
    for (ReorgCoordinator.ForkBlock fb : branch) {
      ConwayBlockBody body;
      try {
        BlockView view = BlockView.decode(fb.rawBlock());
        if (!view.isConway() && !view.isDijkstra()) {
          return unavailableVerdict("branch carries a block this gate cannot shape-decode");
        }
        body = ConwayShapedBody.of(view, strictWireEnforce);
      } catch (RuntimeException undecodable) {
        // Not "no divergences": we could not form the question, so we must not answer it.
        return unavailableVerdict(
            "branch block at slot "
                + fb.point().slot()
                + " could not be decoded for validation: "
                + undecodable);
      }
      blocks.add(new BlockValidator.BranchBlock(fb.point().slot(), body));
    }

    List<String> divergences;
    try {
      divergences = validator.branchDivergencesFromLiveTip(blocks);
    } catch (RuntimeException thrown) {
      // An enforcing BlockValidator signals by throwing. That is a definite rejection, not an
      // inability to judge, so it maps to INVALID rather than STATE_UNAVAILABLE.
      return invalidVerdict("validation threw: " + thrown);
    }
    if (divergences.isEmpty()) {
      validated.incrementAndGet();
      return Verdict.valid();
    }
    return invalidVerdict(String.join("; ", divergences));
  }

  private Verdict invalidVerdict(String detail) {
    divergent.incrementAndGet();
    boolean refuse = mode == Mode.ENFORCE;
    if (refuse) {
      refused.incrementAndGet();
    }
    LOG.log(
        System.Logger.Level.WARNING,
        "⚠ multi-peer branch ledger divergence ("
            + (refuse ? "REFUSING adoption" : "monitor-only, adopting anyway")
            + "): "
            + detail);
    return new Verdict(Decision.INVALID, refuse, detail);
  }

  private Verdict unavailableVerdict(String detail) {
    unavailable.incrementAndGet();
    boolean refuse = mode == Mode.ENFORCE;
    if (refuse) {
      refused.incrementAndGet();
    }
    LOG.log(
        System.Logger.Level.WARNING,
        "⚠ multi-peer branch NOT ledger-validated ("
            + (refuse ? "REFUSING adoption — enforce will not adopt what it cannot check" : "monitor-only, adopting anyway")
            + "): "
            + detail);
    return new Verdict(Decision.STATE_UNAVAILABLE, refuse, detail);
  }
}
