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

import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Resolves the Ouroboros security parameter k for the network this node is actually on (K-KPARAM).
 *
 * <p>k is the common-prefix bound: the deepest rollback honest Praos can produce. It is declared
 * per network in {@code shelley-genesis.json} as {@code securityParam}, and bean derives three
 * things from it — the committed store's deep-rollback guard ({@code ChainDb}, the only structural
 * enforcement there is), the multi-peer follower's BAN-versus-re-anchor verdict together with each
 * candidate fragment's window ({@code MultiPeerConfig}), and the ledger tracker's undo-log depth.
 * Compiled to mainnet's 2160 they were 5× too loose on Preview ({@code securityParam: 432}) and
 * 20× too loose on the magic-164 Leios devnet ({@code securityParam: 108}).
 *
 * <p><b>Resolution.</b> The genesis is the only source — it <em>is</em> the network's definition.
 * With no genesis the boot <b>fails closed</b>, for every magic, mainnet included.
 *
 * <p>An earlier revision let a "published" Cardano network assume its k (mainnet/preprod 2160,
 * preview 432) so a node could boot without the file. The owner removed that on 2026-09-24: a value
 * that is as fixed as the magic is still a value nobody checked against the network the node is
 * actually on, and the failure mode is silent — 2160 on a k=108 net accepts a rollback twenty times
 * deeper than the protocol permits and logs nothing. That is the same shape as the defect this
 * class exists to fix, merely narrowed to the no-genesis path. The cost is deliberate: every
 * deployment must pass {@code --shelley-genesis}.
 */
public final class SecurityParam {

  private static final System.Logger LOG = System.getLogger(SecurityParam.class.getName());

  private SecurityParam() {}

  /** Preview's published {@code securityParam} (1-day epochs, k = 432). */
  public static final int PREVIEW_SECURITY_PARAM_K = 432;

  /**
   * The k a published Cardano network declares, or empty for any other magic. Mainnet and preprod
   * coincide with {@link ConsensusConstants#MAINNET_SECURITY_PARAM_K}, which is why the compiled
   * constant never surfaced there.
   */
  /**
   * OWNER DECISION 2026-09-24: <b>no network has an assumable k any more.</b>
   *
   * <p>This previously returned mainnet/preprod's 2160 and preview's 432 so a node could boot
   * without a genesis file. That is the shape of the defect K-KPARAM fixed — a compiled constant
   * standing in for a per-network protocol parameter — just narrowed to the no-genesis path. A
   * value that is "as published as the magic" is still a value nobody checked against the network
   * the node is actually on, and the failure is silent: 2160 on a k=108 net accepts a rollback 20×
   * deeper than the protocol permits, and nothing logs.
   *
   * <p>So it is empty for every magic and {@link #resolve} fails the boot instead. The cost is
   * real and deliberate: every deployment must now pass {@code --shelley-genesis}, including
   * mainnet.
   *
   * @return always empty; retained so callers read as "is there an assumable k?" rather than
   *     inlining the answer
   */
  /**
   * The k a published Cardano network is known to declare, if this magic is one — a <b>cross-check
   * only</b>, never a fallback.
   *
   * <p>Two different jobs live here and the owner's 2026-09-24 decision separates them. As a
   * FALLBACK this was the defect in miniature: a node with no genesis silently adopting a constant
   * nobody checked against the network it is actually on, so 2160 on a k=108 net accepts a rollback
   * twenty times deeper than the protocol permits and logs nothing. {@link #resolve} therefore no
   * longer consults it and fails the boot instead.
   *
   * <p>As a CROSS-CHECK it is still worth having, and dropping it would trade one silent failure
   * for another. Failing closed catches a MISSING genesis; it does nothing about a WRONG one. An
   * operator who points a mainnet node at preview's genesis gets k=432 — a bound five times too
   * tight, applied silently — and that is exactly the mistake the new requirement to always pass
   * {@code --shelley-genesis} makes easier to make. {@link #fromGenesis} still uses the genesis
   * value, because the genesis is the definition, but warns loudly when it disagrees with what the
   * magic is known to publish.
   */
  public static OptionalInt published(long magic) {
    if (magic == 764824073L || magic == 1L) {
      return OptionalInt.of(ConsensusConstants.MAINNET_SECURITY_PARAM_K);
    }
    if (magic == 2L) {
      return OptionalInt.of(PREVIEW_SECURITY_PARAM_K);
    }
    return OptionalInt.empty();
  }

  /**
   * The security parameter k for this network, from its genesis.
   *
   * @throws IllegalStateException when the genesis declares a k outside {@code [1, 2^31)}, or when
   *     no genesis was supplied — there is no fallback for any network
   */
  public static int resolve(long magic, Optional<ShelleyGenesis> genesis) {
    if (genesis.isPresent()) {
      return fromGenesis(magic, genesis.get().securityParam());
    }
    throw new IllegalStateException(
        "no shelley genesis for network magic "
            + magic
            + ", so the security parameter k is unknown and the node will not boot."
            + " k bounds the common-prefix rollback depth, the undo-log depth and the"
            + " BAN-vs-re-anchor verdict on a deep fork; guessing it is how a node silently"
            + " accepts a rollback deeper than the protocol permits (K-KPARAM). Pass"
            + " --shelley-genesis for this network.");
  }

  private static int fromGenesis(long magic, long genesisK) {
    if (genesisK < 1L || genesisK > Integer.MAX_VALUE) {
      throw new IllegalStateException(
          "shelley-genesis securityParam is out of range: "
              + genesisK
              + " (k must be at least 1 and fit in an int)");
    }
    int k = (int) genesisK;
    published(magic)
        .ifPresent(
            declared -> {
              if (declared != k) {
                LOG.log(
                    System.Logger.Level.WARNING,
                    String.format(
                        "⚠️  the supplied shelley-genesis declares securityParam %d for magic %d,"
                            + " but that network publishes k=%d — using the genesis value; check"
                            + " the genesis file is the right one for this network",
                        k, magic, declared));
              }
            });
    return k;
  }
}
