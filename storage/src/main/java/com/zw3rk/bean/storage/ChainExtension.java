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
package com.zw3rk.bean.storage;

import java.util.Arrays;

/** The single contextual rule for extending a known chain position. */
public final class ChainExtension {

  private ChainExtension() {}

  /** The authoritative identity and position of the prospective child's parent. */
  public record Parent(long blockNo, long slotNo, byte[] hash, boolean positioned) {
    /** A parent whose slot and block number are authoritative. */
    public Parent(long blockNo, long slotNo, byte[] hash) {
      this(blockNo, slotNo, hash, true);
    }

    public Parent {
      hash = hash.clone();
    }

    /** A legacy/default-OFF anchor for which only the identity hash is known. */
    public static Parent hashOnly(byte[] hash) {
      return new Parent(0L, 0L, hash, false);
    }
  }

  /**
   * Check one child against {@code parent}. Linkage is always checked. Slot progression and exact
   * block-number succession can be selected independently so legacy/default-OFF callers preserve
   * their existing acceptance posture while all strict callers share this same rule.
   */
  public static boolean isExtension(
      Parent parent,
      long childBlockNo,
      long childSlotNo,
      byte[] childPrevHash,
      boolean requireLaterSlot,
      boolean requireExactBlockNo) {
    if (parent == null || childPrevHash == null || !Arrays.equals(parent.hash(), childPrevHash)) {
      return false;
    }
    if ((requireLaterSlot || requireExactBlockNo) && !parent.positioned()) {
      return false;
    }
    if (requireLaterSlot && childSlotNo <= parent.slotNo()) {
      return false;
    }
    if (!requireExactBlockNo) {
      return true;
    }
    return parent.blockNo() != Long.MAX_VALUE && childBlockNo == parent.blockNo() + 1;
  }
}
