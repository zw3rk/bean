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
package com.zw3rk.bean.index.node;

import java.util.Optional;

/**
 * Submits an era-wrapped {@code GenTx} to a node (ADR-0011 — the UtxoRPC/Ogmios submit proxy). The
 * index has no mempool of its own; it proxies the bytes to a node's LocalTxSubmission. The result
 * is {@link Optional#empty()} on accept, or the raw CBOR rejection reason (the era {@code
 * ApplyTxErr}) on reject. {@link N2cClient} is the production implementation (over a Unix-domain
 * socket).
 */
@FunctionalInterface
public interface TxSubmitter {

  /** Submit {@code genTx}; empty = accepted, present = the raw CBOR rejection reason. */
  Optional<byte[]> submitTx(byte[] genTx);
}
