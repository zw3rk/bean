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
package com.zw3rk.bean.observability.jfr;

/**
 * The canonical {@code bean.*} JFR event names — the live-performance framework's "LogObject"
 * vocabulary (lode/plan/live-performance-framework.md §2). Used both as the {@code @Name} of the
 * event classes and by the offline {@code bean-perf} analyser, which selects events by name from a
 * {@code .jfr} recording (it never imports the event classes), so the names must agree on both
 * ends.
 *
 * <p>Events emitted from lower modules (mux in {@code network-mux}, mempool in {@code
 * ledger-conway}, forge in {@code consensus}) define their own event classes there to avoid an
 * upward dependency edge, but reuse these same name strings.
 */
public final class BeanEventNames {

  private BeanEventNames() {}

  /** A header was first seen via ChainSync roll-forward. */
  public static final String BLOCK_NOTICED = "bean.block.Noticed";

  /** A block body was requested via BlockFetch. */
  public static final String BLOCK_REQUESTED = "bean.block.Requested";

  /** A block body's bytes arrived via BlockFetch. */
  public static final String BLOCK_FETCHED = "bean.block.Fetched";

  /** A block passed (or was monitored through) CONS-1 / phase-1 validation. */
  public static final String BLOCK_VALIDATED = "bean.block.Validated";

  /** A block was persisted and applied — adopted onto our chain. */
  public static final String BLOCK_ADOPTED = "bean.block.Adopted";

  /** A block (its header) was announced to a downstream peer. */
  public static final String BLOCK_ANNOUNCED = "bean.block.Announced";

  /** One coarse stage of block adoption (decode / verify / apply / persist / mempool). */
  public static final String STAGE = "bean.stage.Stage";

  // --- emitted from lower modules (classes defined there; names centralised here) ---

  /** A mux SDU crossed the bearer (sampled). */
  public static final String MUX_SDU = "bean.mux.Sdu";

  /** A mempool transaction add / drop / revalidate. */
  public static final String MEMPOOL_TX = "bean.mempool.Tx";

  /** A slot leadership check result. */
  public static final String FORGE_LEADERSHIP = "bean.forge.Leadership";

  /** A block was forged (after KES signing). */
  public static final String FORGE_FORGED = "bean.forge.Forged";
}
