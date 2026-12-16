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

import io.reactivex.rxjava3.subjects.PublishSubject
import org.mbari.annosaurus.etc.circe.CirceCodecs.given
import org.mbari.annosaurus.etc.sse.SseObservable.ServerSentEvent
import org.mbari.annosaurus.messaging.{BulkCrudMessage, CrudMessage, ReloadAllMessage}
import org.mbari.annosaurus.messaging.CrudMessage.{Actions, DataTypes}

import java.util.UUID
import scala.jdk.CollectionConverters.*

class SseObservableSuite extends munit.FunSuite:

    private def eventsFor(values: Any*): List[String] =
        val subject  = PublishSubject.create[Any]()
        val observer = SseObservable(subject).test()
        values.foreach(subject.onNext)
        subject.onComplete()
        observer.assertComplete()
        observer.values().asScala.map(_.value).toList

    test("ServerSentEvent wraps and unwraps a string"):
        assertEquals(ServerSentEvent("event: x\ndata: y\n\n").value, "event: x\ndata: y\n\n")

    test("formats a CrudMessage as a named event with JSON data"):
        val msg = CrudMessage(Actions.Created, DataTypes.Observation, UUID.randomUUID())
        assertEquals(eventsFor(msg), List(s"event: created\ndata: ${msg.toJson}\n\n"))

    test("uses the lower-cased action as the event name"):
        val uuid = UUID.randomUUID()
        val msgs = Actions.values.toList.map(a => CrudMessage(a, DataTypes.Association, uuid))
        val names = eventsFor(msgs*).map(_.linesIterator.next())
        assertEquals(names, List("event: deleted", "event: created", "event: updated"))

    test("formats every data type"):
        val msgs   = DataTypes.values.toList.map(d => CrudMessage(Actions.Updated, d, UUID.randomUUID()))
        val events = eventsFor(msgs*)
        assertEquals(events.size, msgs.size)
        msgs.zip(events).foreach((m, e) => assertEquals(e, s"event: updated\ndata: ${m.toJson}\n\n"))

    test("data is a single line of JSON that decodes back to the message"):
        // A newline inside the JSON would split it across SSE lines and corrupt the event
        val msg    = CrudMessage(Actions.Deleted, DataTypes.ImageReference, UUID.randomUUID())
        val event  = eventsFor(msg).head
        val lines  = event.stripSuffix("\n\n").split("\n").toList
        assertEquals(lines.size, 2)
        val data   = lines(1).stripPrefix("data: ")
        assertEquals(io.circe.parser.decode[CrudMessage](data), Right(msg))

    test("ignores values that are not CrudMessages or BulkCrudMessages"):
        val msg = CrudMessage(Actions.Created, DataTypes.ImagedMoment, UUID.randomUUID())
        val events = eventsFor("a string", 42, UUID.randomUUID(), msg, Some(msg))
        assertEquals(events, List(s"event: created\ndata: ${msg.toJson}\n\n"))

    test("emits nothing when the source emits nothing"):
        assertEquals(eventsFor(), Nil)

    test("formats a BulkCrudMessage as a reload event"):
        val msg = BulkCrudMessage.conceptRenamed("Nanomia", "Nanomia bijuga", 12)
        assertEquals(eventsFor(msg), List(s"event: reload\ndata: ${msg.toJson}\n\n"))

    test("reload data is a single line of JSON that decodes back to the message"):
        val msg   = BulkCrudMessage.videoReferenceDeleted(UUID.randomUUID(), 5)
        val lines = eventsFor(msg).head.stripSuffix("\n\n").split("\n").toList
        assertEquals(lines.size, 2)
        assertEquals(io.circe.parser.decode[BulkCrudMessage](lines(1).stripPrefix("data: ")), Right(msg))

    test("keeps the publication order of mixed CrudMessages and BulkCrudMessages"):
        val a      = CrudMessage(Actions.Created, DataTypes.Observation, UUID.randomUUID())
        val b      = BulkCrudMessage.toConceptRenamed("old", "new", 3)
        val c      = CrudMessage(Actions.Deleted, DataTypes.Association, UUID.randomUUID())
        val d      = BulkCrudMessage.videoReferenceDeleted(UUID.randomUUID(), 7)
        val names  = eventsFor(a, b, c, d).map(_.linesIterator.next())
        assertEquals(names, List("event: created", "event: reload", "event: deleted", "event: reload"))

    test("formats a ReloadAllMessage as a reload event with empty data"):
        assertEquals(eventsFor(ReloadAllMessage), List("event: reload\ndata: {}\n\n"))
