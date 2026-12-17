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

package org.mbari.annosaurus.etc.nats

import io.reactivex.rxjava3.core.Observable
import org.mbari.annosaurus.etc.circe.CirceCodecs.given
import org.mbari.annosaurus.messaging.{BulkCrudMessage, CrudMessage, Message, ReloadAllMessage}

import java.util.Optional

/**
 * Converts between the event bus and the JSON messages carried on the NATS topic. The annosaurus-specific half of
 * [[Nats]].
 *
 * Every [[CrudMessage]] (all data types) and every [[BulkCrudMessage]] is published. Subscribers can tell them apart
 * by shape: a CrudMessage has a `uuid`, a BulkCrudMessage has a `count`.
 */
object NatsObservable extends NatsProtocol[Message[?]]:

    /**
     * Selects the messages from the event bus that should be published to NATS. [[ReloadAllMessage]] is never
     * published: it only tells this instance's SSE clients to reload.
     *
     * @param source
     *   the source observable to adapt, typically the shared EventBus
     * @return
     *   the CrudMessages and BulkCrudMessages from the source, in order
     */
    def apply(source: Observable[?]): Observable[Message[?]] = source
        .mapOptional[Message[?]] {
            case m: CrudMessage     => Optional.of(m)
            case m: BulkCrudMessage => Optional.of(m)
            case _                  => Optional.empty()
        }

    override val originHeader: String = "Annosaurus-Origin"

    override def encode(message: Message[?]): String = message.toJson

    override def decode(json: String): Option[Message[?]] = parse(json)

    override val reloadAll: Message[?] = ReloadAllMessage

    /**
     * Parses a message received from NATS.
     *
     * @param json
     *   the message body
     * @return
     *   the CrudMessage or BulkCrudMessage it contains, or None if it is neither
     */
    def parse(json: String): Option[Message[?]] =
        io.circe.parser.decode[CrudMessage](json).toOption.orElse(io.circe.parser.decode[BulkCrudMessage](json).toOption)
