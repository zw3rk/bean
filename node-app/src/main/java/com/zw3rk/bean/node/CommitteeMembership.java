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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Map;
import java.util.Objects;

/**
 * WS48: the constitutional committee the recurring monitor tallies against, as a value — upstream's
 * {@code cgsCommittee} (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:325}): each
 * member's cold credential with its term-end epoch, and the quorum. {@code present} is false after
 * an enacted {@code NoConfidence} (no committee; no members). The gov checkpoint does not carry it,
 * so each pulser freeze does, and a TRUST resume restores it from the checkpoint's freeze.
 */
record CommitteeMembership(Map<Credential, Long> members, Ratio quorum, boolean present) {

  CommitteeMembership {
    members = Map.copyOf(members);
    Objects.requireNonNull(quorum, "quorum");
  }
}
