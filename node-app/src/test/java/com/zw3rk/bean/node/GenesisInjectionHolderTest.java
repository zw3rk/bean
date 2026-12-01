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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link GenesisInjectionHolder}: the boot's shared parsed genesis is lazy (a snapshot boot never
 * parses), parsed exactly once, and released after the tracker seed so the million-entry maps never
 * outlive the boot.
 */
final class GenesisInjectionHolderTest {

  private static final String GENESIS = "{\"initialFunds\":{}}";

  @Test
  void emptyHolderStaysEmpty(@TempDir Path dir) {
    GenesisInjectionHolder holder = GenesisInjectionHolder.empty();
    assertEquals(Optional.empty(), holder.get(), "no genesis ⇒ no injection, never a throw");
    assertFalse(holder.isReleased(), "an untouched holder is not released");
  }

  @Test
  void nullDocumentIsAnEmptyHolder(@TempDir Path dir) {
    assertEquals(
        Optional.empty(),
        GenesisInjectionHolder.forBoot(null, dir).get(),
        "a boot with no shelley genesis resolves to empty, as before");
  }

  @Test
  void parsesLazilyAndExactlyOnce(@TempDir Path dir) {
    // Laziness: even a malformed document constructs fine — nothing parses until the first seed,
    // so a snapshot boot (which never seeds from genesis) pays nothing.
    assertDoesNotThrow(() -> GenesisInjectionHolder.forBoot("[]", dir));

    GenesisInjectionHolder holder = GenesisInjectionHolder.forBoot(GENESIS, dir);
    var first = holder.get();
    assertTrue(first.isPresent(), "a genesis boot resolves the injection on first use");
    assertTrue(first.get().initialFunds().isEmpty(), "empty initialFunds parses to empty maps");
    assertSame(first.get(), holder.get().orElseThrow(), "repeat seeds share one instance");
    assertSame(first.get(), holder.get().orElseThrow(), "three seeds still parse once");
  }

  @Test
  void malformedDocumentFailsClosedOnFirstGet(@TempDir Path dir) {
    // Fail-closed is preserved: an unrecognised document throws on the seed that reads it (inside
    // the from-genesis arm, before any entry is written), never an empty injection.
    GenesisInjectionHolder holder =
        GenesisInjectionHolder.forBoot("{\"initialFunds\": \"see the sidecar\"}", dir);
    IllegalArgumentException failure =
        assertThrows(IllegalArgumentException.class, holder::get);
    assertTrue(
        failure.getMessage().contains("initialFunds"),
        "the failure names the block it could not read: " + failure.getMessage());
  }

  @Test
  void failedParseRetriesInsteadOfNullPointing(@TempDir Path dir) {
    // A failed parse keeps the loader: a second get re-parses (and rethrows the same
    // IllegalArgumentException) instead of throwing a NullPointerException.
    GenesisInjectionHolder holder =
        GenesisInjectionHolder.forBoot("{\"initialFunds\": \"see the sidecar\"}", dir);
    assertThrows(IllegalArgumentException.class, holder::get);
    IllegalArgumentException retry = assertThrows(IllegalArgumentException.class, holder::get);
    assertTrue(
        retry.getMessage().contains("initialFunds"),
        "the retry rethrows the parse failure: " + retry.getMessage());
    assertFalse(holder.isReleased(), "a failed parse is not a release");
  }

  @Test
  void missingSidecarFileFormFailsClosedOnFirstGet(@TempDir Path dir) {
    // The file form without its sidecar beside the genesis: lazy (resolve would not throw), but the
    // first seed throws instead of seeding nothing.
    GenesisInjectionHolder holder =
        GenesisInjectionHolder.forBoot(
            "{\"initialFunds\": {\"file\": [\"funds.json\"], \"hash\": \"00\"}}", dir);
    assertThrows(IllegalArgumentException.class, holder::get);
  }

  @Test
  void releaseDropsTheMapsAndRefusesLateSeeds(@TempDir Path dir) {
    // Regression (the review blocker): the tracker seed is the last consumer, so after release the
    // million-entry maps are unreachable and no late seed can run on nothing.
    GenesisInjectionHolder holder = GenesisInjectionHolder.forBoot(GENESIS, dir);
    var injection = holder.get().orElseThrow();
    assertTrue(injection.initialFunds().isEmpty());

    holder.release();
    assertTrue(holder.isReleased(), "release is observable for the boot sequence");

    IllegalStateException late = assertThrows(IllegalStateException.class, holder::get);
    assertTrue(
        late.getMessage().contains("released"),
        "the refusal names the release: " + late.getMessage());

    holder.release(); // idempotent: a double release (live + settled paths) never throws
    assertTrue(holder.isReleased());
  }

  @Test
  void releaseBeforeFirstGetParsesNothing(@TempDir Path dir) {
    // A snapshot boot resolves the holder but never seeds from it: release (or shutdown without a
    // seed) must keep the document unparsed and the maps unbuilt.
    GenesisInjectionHolder holder = GenesisInjectionHolder.forBoot(GENESIS, dir);
    holder.release();
    assertTrue(holder.isReleased());
    assertThrows(IllegalStateException.class, holder::get);
  }
}
