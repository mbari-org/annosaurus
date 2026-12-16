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

import io.reactivex.rxjava3.core.Observable
import org.mbari.annosaurus.messaging.{BulkCrudMessage, CrudMessage, ReloadAllMessage}

import java.util.Optional


object SseObservable {

    // SSE's are just strings, but we want to distinguish them from other strings in the type system. 
    // This is an opaque type, so it will be erased to String at runtime, but the compiler will treat it as a distinct type.
    opaque type ServerSentEvent = String

    object ServerSentEvent:
        def apply(event: String): ServerSentEvent = event
        extension (e: ServerSentEvent)
            def value: String = e


    /** SSE event name for a [[BulkCrudMessage]]. Clients should reload the data the message describes. */
    val ReloadEvent: String = "reload"

    /**
     * Formats messages for the wire. A [[CrudMessage]] becomes an event named after its action (`created`, `updated`,
     * `deleted`); a [[BulkCrudMessage]] becomes a `reload` event scoped to the change; a [[ReloadAllMessage]] becomes
     * `reload` with `{}` (reload everything). Everything else is dropped. A single subscription is
     * used so that events keep the order in which they were published.
     */
    def apply(source: Observable[?]): Observable[ServerSentEvent] =
        source.mapOptional[ServerSentEvent] {
            case msg: CrudMessage     => Optional.of(format(msg.action.toLowerCase(), msg.toJson))
            case msg: BulkCrudMessage => Optional.of(format(ReloadEvent, msg.toJson))
            case ReloadAllMessage     => Optional.of(ReloadAll)
            case _                    => Optional.empty()
        }

    private def format(event: String, json: String): ServerSentEvent =
        ServerSentEvent(s"event: $event\ndata: $json\n\n")

    /**
     * A `reload` with no scope: anything may have changed, so clients reload everything. Sent when events were lost,
     * e.g. because the [[SseBroadcaster]] queue overflowed. Declared after `format`, which it uses.
     */
    val ReloadAll: ServerSentEvent = format(ReloadEvent, "{}")


}
