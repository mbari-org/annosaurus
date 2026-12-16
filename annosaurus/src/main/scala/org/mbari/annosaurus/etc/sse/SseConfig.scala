/*
 * Copyright 2017 Monterey Bay Aquarium Research Institute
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

package org.mbari.annosaurus.etc.sse

/**
 * @param enable
 *   true if the SSE endpoint should be registered
 * @param keepAliveMillis
 *   how often a `: ping` comment is sent, so proxies don't close idle connections
 */
final case class SseConfig(enable: Boolean, keepAliveMillis: Long)

object SseConfig:

    def from(config: com.typesafe.config.Config): SseConfig =
        SseConfig(
            enable = config.getBoolean("messaging.sse.enable"),
            keepAliveMillis = config.getDuration("messaging.sse.keepalive").toMillis
        )