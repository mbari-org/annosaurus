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

import io.reactivex.rxjava3.subjects.PublishSubject
import org.mbari.annosaurus.messaging.CrudMessage.{Actions, DataTypes}
import org.mbari.annosaurus.repository.jpa.TransactionNotifier
import org.mbari.annosaurus.repository.jpa.TransactionNotifier.Action
import org.mbari.annosaurus.repository.jpa.entity.{AssociationEntity, ObservationEntity}

import java.util.UUID
import scala.jdk.CollectionConverters.*

class CrudPublisherSuite extends munit.FunSuite:

    // Private subjects so these tests don't interact with the global TransactionNotifier or EventBus
    private def fixture() =
        val source    = PublishSubject.create[Any]()
        val sink      = PublishSubject.create[Any]()
        val received  = sink.test()
        val publisher = new CrudPublisher(source, sink)
        (source, publisher, received)

    test("publishes a CrudMessage for each entity notification"):
        val (source, publisher, received) = fixture()
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        source.onNext(TransactionNotifier.Message(Action.CREATE, classOf[ObservationEntity], a))
        source.onNext(TransactionNotifier.Message(Action.REMOVE, classOf[AssociationEntity], b))
        assertEquals(
            received.values().asScala.toList,
            List(
                CrudMessage(Actions.Created, DataTypes.Observation, a),
                CrudMessage(Actions.Deleted, DataTypes.Association, b)
            )
        )
        publisher.close()

    test("ignores values that are not TransactionNotifier messages"):
        val (source, publisher, received) = fixture()
        source.onNext("hello")
        source.onNext(CrudMessage(Actions.Created, DataTypes.Observation, UUID.randomUUID()))
        received.assertNoValues()
        publisher.close()

    test("ignores notifications for unknown entity types"):
        val (source, publisher, received) = fixture()
        source.onNext(TransactionNotifier.Message(Action.CREATE, classOf[String], UUID.randomUUID()))
        received.assertNoValues()
        publisher.close()

    test("stops publishing after close"):
        val (source, publisher, received) = fixture()
        publisher.close()
        assert(!source.hasObservers)
        source.onNext(TransactionNotifier.Message(Action.CREATE, classOf[ObservationEntity], UUID.randomUUID()))
        received.assertNoValues()

    test("does not complete or error the sink when closed"):
        val (_, publisher, received) = fixture()
        publisher.close()
        received.assertNotComplete()
        received.assertNoErrors()
