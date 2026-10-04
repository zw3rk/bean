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
package com.zw3rk.bean.node.mithril.history;

import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import java.io.IOException;

/**
 * A source of one immutable-file chunk's three raw files ({@code .chunk}/{@code .primary}/{@code
 * .secondary}), fetched but <b>not yet verified</b> against anything — the seam between {@link
 * HistoryBackfillRunner} (which does the verification: certified digests, hash-chain linkage,
 * reconstruction) and however the bytes are actually obtained.
 *
 * <p>The production implementation is {@link MithrilCdnClient} (the live Mithril CDN). Tests
 * implement this directly over committed local fixtures, so {@link HistoryBackfillRunner}'s
 * verification logic runs under JUnit with no network dependency.
 */
public interface ImmutableChunkSource {

  /** Fetch chunk {@code chunkNo}'s three files, extracted but unverified. */
  ImmutableFileReconstructor.Trio fetch(long chunkNo) throws IOException;
}
