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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 step 4): {@code --leios-min-offer-lead <slots>} is the stock node's {@code
 * LeiosMinOfferLead}.
 *
 * <p>The rule: cardano-node {@code 715b8d2a} (rc-2026w41) reads the optional {@code
 * LeiosMinOfferLead} key ({@code cardano-node/src/Cardano/Node/Configuration/POM.hs:435}), a {@code
 * Word64} of slots ({@code Configuration/Leios.hs:40-60}); absent, the consensus default applies,
 * 3600 ({@code defaultLeiosMinOfferLead}, ouroboros-consensus {@code 5cc95f4c} {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoLogic.hs:2380-2381}). The rc-2026w41 devnets
 * set 30 ({@code ouroboros-leios rc-2026w41 demo/proto-devnet/config/config.yaml:25}). It acts only
 * on the Leios prototype, so it is a Leios sub-switch like the others (LF1). The cardano-ledger
 * trees the remediation pins carry no Leios mini-protocol.
 */
final class Regression_lf4_leios_min_offer_lead_option {

  @Test
  @DisplayName("(+) default 3600, with or without --leios")
  void defaultIsTheConsensusDefault() {
    assertEquals(3_600, NodeConfig.parse(new String[] {"--network", "leios"}).leiosMinOfferLead());
    assertEquals(
        3_600,
        NodeConfig.parse(new String[] {"--network", "leios", "--leios"}).leiosMinOfferLead());
  }

  @Test
  @DisplayName("(+) with --leios the option sets it; 0 is accepted")
  void theOptionSetsIt() {
    assertEquals(
        30,
        NodeConfig.parse(
                new String[] {"--network", "leios", "--leios", "--leios-min-offer-lead", "30"})
            .leiosMinOfferLead());
    assertEquals(
        0,
        NodeConfig.parse(
                new String[] {"--network", "leios", "--leios", "--leios-min-offer-lead", "0"})
            .leiosMinOfferLead());
  }

  @Test
  @DisplayName("(-) without --leios the option stops the boot by name; a negative lead too")
  void refusals() {
    IllegalArgumentException withoutLeios =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                NodeConfig.parse(
                    new String[] {"--network", "leios", "--leios-min-offer-lead", "30"}));
    assertTrue(
        withoutLeios.getMessage().contains("--leios-min-offer-lead 30"), withoutLeios.getMessage());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            NodeConfig.parse(
                new String[] {"--network", "leios", "--leios", "--leios-min-offer-lead", "-1"}));
  }
}
