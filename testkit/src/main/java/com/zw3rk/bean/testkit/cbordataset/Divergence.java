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
package com.zw3rk.bean.testkit.cbordataset;

/**
 * One sample on which bean and the Haskell decoder disagree: a rejected valid sample, an accepted
 * zap, a re-encoding that differs, or any CRASH or HANG.
 *
 * @param sampleId {@code <rule>/<category>/<name>}
 * @param rule the CDDL rule
 * @param expected what the reference decoder does
 * @param outcome what bean did
 * @param note {@code -}, or the detail that tells apart two divergences of the same outcome ({@code
 *     REENCODE_DIFFERS}, {@code REENCODE_UNNORMALISABLE}, the throwable class of a CRASH)
 * @param label the stable class label of the dataset's report ({@code failures[].class})
 * @param reason the full text ({@code failures[].reason}); not part of the ratchet
 */
public record Divergence(
    String sampleId,
    String rule,
    Verdict expected,
    Outcome outcome,
    String note,
    String label,
    String reason) {

  /** The reference decoder's verdict. */
  public enum Verdict {
    ACCEPT,
    REJECT
  }

  /** The ratchet key: everything an acknowledged entry pins except its triage status. */
  public String key() {
    return sampleId + "\t" + expected + "\t" + outcome + "\t" + note;
  }
}
