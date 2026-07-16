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

/**
 * Shared trust-boundary utility libraries (workstream G2 of the 2026-07-15 remediation handoff).
 *
 * <p>Each sub-package generalises a hand-rolled prototype that guards a trust boundary, so a single
 * hardened implementation can replace the scattered copies:
 *
 * <ul>
 *   <li>{@link com.zw3rk.bean.commons.http} — {@code BoundedHttp}: an SSRF-resistant outbound
 *       HTTP policy (HTTPS-only, host allow-list, resolved-address blocking, redirect-hop
 *       re-validation, bounded response bodies, deadlines). Generalises the Mithril aggregator
 *       client's ad-hoc fetch (finding C6 / BOOT-01).
 *   <li>{@link com.zw3rk.bean.commons.io} — {@code AtomicFiles} (0600 temp + fsync + atomic
 *       rename + recoverable {@code .bak} + bounded reads; findings D5 / E1) and {@code
 *       VerifiedArtifact} (magic/version header, checked arithmetic, exact-EOF, optional checksum,
 *       basename path guard; finding E1 / STORE-01).
 *   <li>{@link com.zw3rk.bean.commons.json} — {@code BoundedJson}: a constrained streaming
 *       JSON parser (depth / string / number / total-size caps, configurable duplicate-key policy)
 *       to replace the unbounded {@code JsonParser} / {@code MithrilJson} (finding C4 / NET-01 /
 *       INDEX-6).
 * </ul>
 *
 * <p>This module is a pure-JDK leaf — it depends on no other bean module — so any module may adopt
 * it downward. The retrofit of the existing consumers onto these libraries is a separate phase.
 */
package com.zw3rk.bean.commons;
