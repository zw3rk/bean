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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Boot-time wiring of the new entities: nothing is built and no store opened with the defaults, and
 * a corrupt ledger, policy or range store can never stop the signer from booting (plan section 2
 * decision 5).
 */
final class MithrilEntityWiringTest {

  @TempDir Path dir;

  private MithrilEntityWiring.Inputs inputs(
      EntityRuntimeHarness h,
      MithrilEntityFlags flags,
      Path mithrilDir,
      ChainDb chainDb,
      ImmutableDb imm) {
    return new MithrilEntityWiring.Inputs(
        flags,
        h.aggregator,
        new EntityRuntimeHarness.FixedObserver(),
        h.custody,
        h.context(),
        new LotteryParamsSource(new SeedPartsProvider(h.aggregator)),
        e -> true,
        chainDb,
        null,
        imm,
        ImmutableChunkInfo.forNetwork("mainnet"),
        764_824_073L,
        mithrilDir,
        true,
        null);
  }

  @Test
  void theDefaultsBuildNothingAndOpenNoStore() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir.resolve("h"));
    Path mithril = dir.resolve("mithril");
    MithrilEntityFlags defaults = MithrilEntityFlags.resolve(k -> null);

    assertFalse(MithrilEntityWiring.wanted(defaults));
    assertTrue(MithrilEntityWiring.build(inputs(h, defaults, mithril, null, null)).isEmpty());
    assertFalse(Files.exists(mithril), "no ledger, policy or store directory is created");
  }

  @Test
  void aCorruptLedgerAndPolicyFileNeverStopTheWiring() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir.resolve("h"));
    Path mithril = dir.resolve("mithril");
    Files.createDirectories(mithril.resolve("ledger"));
    Files.createDirectories(mithril.resolve("policy"));
    Files.write(
        mithril.resolve("ledger").resolve("entries.log"),
        new byte[] {(byte) 0xff, (byte) 0xfe, '\n', 1, 2, '\n'});
    Files.write(
        mithril.resolve("policy").resolve("state.log"),
        new byte[] {(byte) 0xff, (byte) 0xfe, '\n', 3, '\n'});
    MithrilEntityFlags shadow = new MithrilEntityFlags(Mode.SIGN, Mode.SHADOW, Mode.OFF, Mode.OFF);

    Optional<MithrilEntityRuntime> built =
        MithrilEntityWiring.build(inputs(h, shadow, mithril, null, null));

    assertTrue(built.isPresent(), "the corrupt files are quarantined; the signer still boots");
    assertEquals(Mode.SIGN, built.get().mode(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION));
  }

  @Test
  void anUnusableDirectoryCostsTheEntitiesNotTheBoot() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir.resolve("h"));
    Path notADirectory = dir.resolve("mithril");
    Files.writeString(notADirectory, "a file where the directory should be");
    MithrilEntityFlags shadow = new MithrilEntityFlags(Mode.SIGN, Mode.SHADOW, Mode.OFF, Mode.OFF);

    assertTrue(
        MithrilEntityWiring.build(inputs(h, shadow, notADirectory, null, null)).isEmpty(),
        "no throw: the caller runs MSD without the entities");
  }

  @Test
  void aCorruptRangeStoreOnlyCostsCtx() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir.resolve("h"));
    Path mithril = dir.resolve("mithril");
    Files.createDirectories(mithril);
    Files.write(mithril.resolve("ctx-ranges.bin"), new byte[] {1, 2, 3, 4, 5}); // no checkpoint
    MithrilEntityFlags ctx = new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN);
    try (ImmutableDb imm = new ImmutableDb(dir.resolve("imm"));
        ChainDb chain = new ChainDb(imm, 2000)) {
      Optional<MithrilEntityRuntime> built =
          MithrilEntityWiring.build(inputs(h, ctx, mithril, chain, imm));

      assertTrue(built.isPresent());
      assertEquals(
          MithrilSignerLoop.TickOutcome.CARDANO_TRANSACTIONS_UNAVAILABLE,
          built.get().run(true),
          "the refused store leaves CTx reporting UNAVAILABLE");
      built.get().close();
    }
  }

  @Test
  void aWorkingCtxStoreIsOpenedUnderTheMithrilDirectory() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir.resolve("h"));
    Path mithril = dir.resolve("mithril");
    MithrilEntityFlags ctx = new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SHADOW);
    try (ImmutableDb imm = new ImmutableDb(dir.resolve("imm"));
        ChainDb chain = new ChainDb(imm, 2000)) {
      Optional<MithrilEntityRuntime> built =
          MithrilEntityWiring.build(inputs(h, ctx, mithril, chain, imm));

      assertTrue(built.isPresent());
      assertTrue(Files.exists(mithril.resolve("ctx-ranges.bin")));
      assertTrue(Files.isDirectory(mithril.resolve("ledger")));
      built.get().close();
    }
  }
}
