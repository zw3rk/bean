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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.math.BigInteger;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The genesis-preference guard for {@link FullNodeMain#networkSystemStart(long, Optional)}: for
 * networks the magic table knows (preview/preprod/mainnet), the table's anchor is authoritative —
 * a loaded {@code shelley-genesis.json} must NOT override it. A <em>real</em> mainnet
 * shelley-genesis carries {@code systemStart 2017-09-23T21:44:51Z} — the Byron genesis instant;
 * fed into the 1-second SlotClock it would mis-map every Shelley slot by 4,492,800 × 19 s. Genesis
 * stays authoritative only for devnets the table does not know (e.g. the magic-164 Leios net,
 * which runs 1s slots from genesis).
 */
final class MainnetSystemStartGuardTest {

  private static final long MAINNET_MAGIC = 764_824_073L;
  private static final long DEVNET_MAGIC = 164L;

  private static ShelleyGenesis genesisWithStart(long magic, String systemStart) {
    Ratio zero = new Ratio(BigInteger.ZERO, BigInteger.ONE);
    return new ShelleyGenesis(
        magic,
        "Mainnet",
        432_000L,
        1L,
        0.05,
        2_160L,
        129_600L,
        62L,
        5L,
        45_000_000_000_000_000L,
        systemStart,
        2,
        0,
        1.0,
        zero,
        zero,
        zero,
        500L,
        Map.of(),
        Map.of());
  }

  @Test
  void realMainnetGenesisMustNotOverrideTheVirtualAnchor() {
    // The 2017 Byron systemStart of the genuine mainnet genesis must lose to the magic table.
    Optional<ShelleyGenesis> real =
        Optional.of(genesisWithStart(MAINNET_MAGIC, "2017-09-23T21:44:51Z"));
    assertEquals(
        FullNodeMain.networkSystemStart(MAINNET_MAGIC),
        FullNodeMain.networkSystemStart(MAINNET_MAGIC, real),
        "magic-table anchor must win over a loaded genesis for mainnet");
    assertTrue(FullNodeMain.networkSystemStart(MAINNET_MAGIC).isPresent());
  }

  @Test
  void devnetGenesisStillSuppliesTheAnchor() {
    // Magic-164-style devnets are not in the table; their genesis systemStart must still win.
    Optional<ShelleyGenesis> devnet =
        Optional.of(genesisWithStart(DEVNET_MAGIC, "2026-06-05T00:00:00Z"));
    assertEquals(
        Optional.of(Instant.parse("2026-06-05T00:00:00Z")),
        FullNodeMain.networkSystemStart(DEVNET_MAGIC, devnet),
        "unknown-magic devnets keep the genesis-supplied anchor");
  }
}
