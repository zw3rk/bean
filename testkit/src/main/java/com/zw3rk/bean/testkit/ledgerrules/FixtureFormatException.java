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
package com.zw3rk.bean.testkit.ledgerrules;

/** A fixture that does not conform to the pragma ledger-rules schema, or that cannot be loaded. */
public final class FixtureFormatException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final String fixtureId;

  /**
   * @param fixtureId the five-digit fixture id, or the file name when the id cannot be derived
   * @param why what is wrong, naming the JSON path where there is one
   */
  public FixtureFormatException(String fixtureId, String why) {
    super("fixture " + fixtureId + ": " + why);
    this.fixtureId = fixtureId;
  }

  public FixtureFormatException(String fixtureId, String why, Throwable cause) {
    super("fixture " + fixtureId + ": " + why, cause);
    this.fixtureId = fixtureId;
  }

  public String fixtureId() {
    return fixtureId;
  }
}
