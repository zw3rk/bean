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

import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The parsed shelley-genesis funding/staking document, shared by the boot seeds and released the
 * moment the last one is done.
 *
 * <p>At 4M initialFunds the parsed maps hold millions of entries: keeping them in the long-lived
 * {@link BootConfigStage.BootConfig} (which the follow loop captures until shutdown) pins gigabytes
 * for the node's whole life. The holder instead parses lazily on the first {@link #get} — a
 * snapshot boot never parses at all — and {@link #release} drops the parsed maps and the raw
 * document right after the tracker seed (the last consumer: the UTxO seed and the tracker seed,
 * live and settled, all run before it). A {@code get} after {@code release} throws: the seeds must
 * not silently run on nothing.
 *
 * <p>Thread-safe: the boot seeds share one holder.
 *
 * <p>Lifetime trade: the injection stays alive from the UTxO seed (which parses it) until the
 * tracker seed releases it, alongside the stores — on master each parse was dropped right after
 * its own seed. The measured boot peak still fell by a third, and nothing outlives the boot.
 */
public final class GenesisInjectionHolder {
  private Supplier<Optional<ShelleyGenesisInjection>> loader;
  private Optional<ShelleyGenesisInjection> loaded;
  private boolean released;

  private GenesisInjectionHolder(Supplier<Optional<ShelleyGenesisInjection>> loader) {
    this.loader = loader;
    this.loaded = null;
    this.released = false;
  }

  /**
   * A holder for a genesis boot: parses {@code shelleyGenesisJson} (with the sidecar directory the
   * off-heap UTxO seed uses) once, on the first {@link #get}, under the {@code boot.genesis-inject}
   * timer. A {@code null} document is an empty holder: a boot with no shelley genesis.
   */
  public static GenesisInjectionHolder forBoot(String shelleyGenesisJson, Path genesisDirectory) {
    if (shelleyGenesisJson == null) {
      return empty();
    }
    return new GenesisInjectionHolder(
        () ->
            Optional.of(
                ShelleyGenesisInjection.parse(shelleyGenesisJson, genesisDirectory)));
  }

  /** A holder with nothing to parse: a boot with no shelley genesis. {@link #get} is empty. */
  public static GenesisInjectionHolder empty() {
    return new GenesisInjectionHolder(Optional::empty);
  }

  /**
   * The shared injection, parsing it on the first call. Empty when the boot carries no shelley
   * genesis.
   *
   * @throws IllegalStateException after {@link #release}: the seeds run during boot, never after
   * @throws IllegalArgumentException when the document matches neither genesis layout (fail-closed:
   *     the seed arms refuse an unrecognised document rather than seeding nothing)
   */
  public synchronized Optional<ShelleyGenesisInjection> get() {
    if (released) {
      throw new IllegalStateException(
          "the genesis injection was released after the tracker seed; the boot seeds"
              + " must not run after it");
    }
    if (loaded == null) {
      // The loader closes over the raw document (hundreds of MB at 4M outputs): drop it with the
      // parse, so the holder retains only the parsed maps until release() drops those too. Dropped
      // only after a successful parse: a failed parse keeps the loader, so a retry re-parses (and
      // rethrows the same failure) instead of throwing a NullPointerException.
      Optional<ShelleyGenesisInjection> parsed = timed(loader);
      loader = null;
      loaded = parsed;
    }
    return loaded;
  }

  /**
   * Drop the parsed maps (and the raw document, if unparsed): the tracker seed — the last
   * consumer — is done, so the injection must not outlive the boot. Idempotent; a release before
   * the first {@link #get} keeps the boot from ever parsing.
   */
  public synchronized void release() {
    loaded = null;
    loader = null;
    released = true;
  }

  /** Whether {@link #release} ran: the seeds are done and the maps are unreachable. */
  public synchronized boolean isReleased() {
    return released;
  }

  private static Optional<ShelleyGenesisInjection> timed(
      Supplier<Optional<ShelleyGenesisInjection>> loader) {
    try {
      return BootTimers.global().phase("boot.genesis-inject", loader::get);
    } catch (RuntimeException | Error e) {
      // The loader parses: it throws no checked exception, so rethrow untouched (a malformed
      // genesis keeps its IllegalArgumentException, which the seed arms document).
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("the genesis injection could not be parsed", e);
    }
  }
}
