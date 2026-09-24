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
 * <p><b>Resolution order.</b> The supplied genesis always wins — it <em>is</em> the network's
 * definition. With no genesis, only a published Cardano network has a k this node may assume;
 * mainnet and preprod publish 2160 and preview publishes 432, and those values are as fixed as the
 * magics themselves ({@link NetworkTarget#isPublicCardanoMagic}). For any other magic the boot
 * <b>fails closed</b>: silently adopting mainnet's 2160 on a network whose k is smaller is exactly
 * the defect, and there is no honest default to fall back to.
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
   * k for {@code magic}, taken from {@code genesis} when one was supplied and from the published
   * table otherwise.
   *
   * @throws IllegalStateException when the genesis declares a k outside {@code [1, 2^31)}, or when
   *     no genesis was supplied for a magic that is not a published Cardano network
   */
  public static int resolve(long magic, Optional<ShelleyGenesis> genesis) {
    if (genesis.isPresent()) {
      return fromGenesis(magic, genesis.get().securityParam());
    }
    return published(magic)
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "network magic "
                        + magic
                        + " is not a published Cardano network, so the Ouroboros security"
                        + " parameter k (the shelley-genesis securityParam) is unknown: pass"
                        + " --shelley-genesis <shelley-genesis.json> so the common-prefix rollback"
                        + " bound is this network's own. Refusing to boot with mainnet's "
                        + ConsensusConstants.MAINNET_SECURITY_PARAM_K
                        + " (K-KPARAM)"));
  }

  /** The genesis value, validated, with a loud line when it contradicts a published network. */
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
