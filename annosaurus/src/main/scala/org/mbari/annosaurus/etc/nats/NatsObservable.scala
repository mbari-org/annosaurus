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
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.Subject
import org.mbari.annosaurus.messaging.CrudMessage

/**
 * Provides a stream adapter for selecting CRUD messages that should be published
 * to NATS.
 *
 * The adapter accepts an observable source, keeps only `CrudMessage` instances,
 * filters the stream to messages for observation and association data types, and
 * schedules subscription work on the RxJava I/O scheduler.
 */
object NatsObservable {

    /**
     * Creates an observable stream of `CrudMessage` instances from the given source,
     * filtering for messages related to `Observation` and `Association` entities and
     * scheduling subscription work on the RxJava I/O scheduler.
     *
     * @param source the source observable to adapt
     * @return an observable stream of filtered `CrudMessage` instances
     */
    def apply(source: Observable[?]): Observable[CrudMessage] = source
            .ofType(classOf[CrudMessage])
            .filter(shouldPublish)
            .subscribeOn(Schedulers.io())

    
    /**
     * Determines whether a given `CrudMessage` should be published to NATS.
     * Only messages related to `Observation` and `Association` entities are published.
     *
     * @param msg the `CrudMessage` to evaluate
     * @return `true` if the message should be published, `false` otherwise
     */
    private def shouldPublish(msg: CrudMessage): Boolean =
        msg.dataType == CrudMessage.DataTypes.Observation.toString || msg.dataType == CrudMessage.DataTypes.Association.toString


}

