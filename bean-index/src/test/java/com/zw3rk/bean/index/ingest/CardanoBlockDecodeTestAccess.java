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
package com.zw3rk.bean.index.ingest;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Optional;

/**
 * Test-only bridge exposing the package-private {@link CardanoBlockDecode#decode} to tests outside
 * the {@code ingest} package (e.g. the {@code regression} package). Production visibility of {@link
 * CardanoBlockDecode} is deliberately unchanged — this shim lives in the test source set only.
 */
public final class CardanoBlockDecodeTestAccess {

  private CardanoBlockDecodeTestAccess() {}

  /** Delegate to the package-private era-neutral decoder under test. */
  public static Optional<IngestBlock> decode(BlockView view, IndexPoint point, long blockNo) {
    return CardanoBlockDecode.decode(view, point, blockNo);
  }
}
