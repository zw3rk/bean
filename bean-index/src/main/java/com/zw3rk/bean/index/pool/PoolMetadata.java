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
package com.zw3rk.bean.index.pool;

/**
 * A stake pool's off-chain metadata (ADR-0011 — the SMASH content): the {@code name}, {@code
 * ticker}, {@code homepage}, and {@code description} a {@link PoolMetadataResolver} fetches from
 * the registration's metadata URL and verifies against its on-chain hash. Fields are {@code null}
 * when the JSON omits them.
 */
public record PoolMetadata(String name, String ticker, String homepage, String description) {}
