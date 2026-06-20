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
package com.zw3rk.bean.sentry.event;

import java.util.List;

/**
 * A batched {@code POST /v1/bodies/claim} request (lode/plan/bean-sentry-coordinator.md §1): "do we
 * already have these bodies; for the new ones, give me a write URL". The sentry claims by the
 * announced {@code id} (a tx-id / block-hash) — it need not have fetched the body yet.
 *
 * @param network the network tag (preview/preprod/mainnet/leios/…)
 * @param items the bodies being claimed
 */
public record ClaimRequest(String network, List<ClaimItem> items) {

  public ClaimRequest {
    items = List.copyOf(items);
  }

  /**
   * One claimed body.
   *
   * @param kind tx or block (the R2 key is {@code raw/<network>/<kind>/<id>})
   * @param id the announced id (= the body's content hash); defensively copied
   */
  public record ClaimItem(RawObject.Kind kind, byte[] id) {
    public ClaimItem {
      id = id.clone();
    }

    @Override
    public byte[] id() {
      return id.clone();
    }
  }
}
