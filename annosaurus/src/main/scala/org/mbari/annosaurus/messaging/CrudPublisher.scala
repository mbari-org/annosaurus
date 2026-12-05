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

package org.mbari.annosaurus.messaging

import io.reactivex.rxjava3.subjects.Subject
import org.mbari.annosaurus.etc.rxjava.EventBus
import org.mbari.annosaurus.repository.jpa.TransactionNotifier

class CrudPublisher(val source: Subject[Any], val sink: Subject[? >: CrudMessage]) extends AutoCloseable:
    
    private val disposable = source
        .ofType(classOf[TransactionNotifier.Message[?]])
        .subscribe(msg => CrudMessage(msg).foreach(sink.onNext))

    override def close(): Unit = disposable.dispose()
    
    
object CrudPublisher:

    def autowire(
        source: Subject[Any] = TransactionNotifier.getRxSubject,
        sink: Subject[? >: CrudMessage] = EventBus.RxSubject
    ): CrudPublisher =
        new CrudPublisher(source, sink)




