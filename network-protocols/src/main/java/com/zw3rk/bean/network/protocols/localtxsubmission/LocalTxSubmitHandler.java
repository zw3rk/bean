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
package com.zw3rk.bean.network.protocols.localtxsubmission;

/**
 * What {@link LocalTxSubmissionServer} does with a submitted transaction: unwrap the era-wrapped
 * GenTx and offer it to the mempool, returning whether it was accepted. Implemented in node-app over
 * the ledger {@code Mempool}.
 */
@FunctionalInterface
public interface LocalTxSubmitHandler {

  /** Validate/admit the submitted (era-wrapped) GenTx and report the verdict. */
  Verdict submit(byte[] genTx);

  /** Accept, or reject with the era tx-application error as raw CBOR (for {@code MsgRejectTx}). */
  record Verdict(boolean accepted, byte[] reason) {
    public static Verdict accept() {
      return new Verdict(true, null);
    }

    public static Verdict reject(byte[] reasonCbor) {
      // AD185: a rejection always carries a reason; fail at the factory, not later in the server.
      return new Verdict(false, java.util.Objects.requireNonNull(reasonCbor, "reasonCbor"));
    }
  }
}
