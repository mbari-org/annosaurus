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

import com.typesafe.config.ConfigFactory
import org.mbari.annosaurus.AppConfig

class SseConfigSuite extends munit.FunSuite:

    private def keepAliveMillis(value: String): Long =
        SseConfig.from(ConfigFactory.parseString(s"messaging.sse { enable = true, keepalive = $value }")).keepAliveMillis

    test("reads keepalive as a duration"):
        assertEquals(keepAliveMillis("30 seconds"), 30000L)
        assertEquals(keepAliveMillis("1m"), 60000L)
        assertEquals(keepAliveMillis("500ms"), 500L)

    test("a bare number is milliseconds, so existing settings keep working"):
        assertEquals(keepAliveMillis("30000"), 30000L)

    test("a number given as a string, as an environment variable is, is milliseconds"):
        assertEquals(keepAliveMillis("\"15000\""), 15000L)

    test("reads enable"):
        val config = SseConfig.from(ConfigFactory.parseString("messaging.sse { enable = false, keepalive = 1s }"))
        assertEquals(config, SseConfig(enable = false, keepAliveMillis = 1000L))

    test("the default keepalive is 30 seconds"):
        assertEquals(AppConfig.DefaultSseConfig.map(_.keepAliveMillis), Some(30000L))
