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
import org.mbari.annosaurus.messaging.CrudMessage

import java.util.UUID
import java.util.concurrent.TimeUnit
import scala.collection.mutable

object SseObservable {

    opaque type ServerSentEvent = String

    object ServerSentEvent:
        def apply(event: String): ServerSentEvent = event
        extension (e: ServerSentEvent)
            def value: String = e


    def apply(source: Observable[?]): Observable[ServerSentEvent] =
        source.ofType(classOf[CrudMessage])
            .map(msg => ServerSentEvent(s"event: ${msg.action.toLowerCase()}\ndata: ${msg.toJson}\n\n"))


}
