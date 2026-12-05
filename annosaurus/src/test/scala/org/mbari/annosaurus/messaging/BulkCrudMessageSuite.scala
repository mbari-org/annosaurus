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

import io.circe.parser.{decode, parse}
import io.reactivex.rxjava3.subjects.PublishSubject
import org.mbari.annosaurus.etc.circe.CirceCodecs.given

import java.util.UUID
import scala.jdk.CollectionConverters.*

class BulkCrudMessageSuite extends munit.FunSuite:

    test("conceptRenamed describes an Observation update"):
        val msg = BulkCrudMessage.conceptRenamed("a", "b", 3)
        assertEquals(msg, BulkCrudMessage("Updated", "Observation", 3, None, Some("a"), Some("b")))

    test("toConceptRenamed describes an Association update"):
        val msg = BulkCrudMessage.toConceptRenamed("a", "b", 3)
        assertEquals(msg, BulkCrudMessage("Updated", "Association", 3, None, Some("a"), Some("b")))

    test("videoReferenceDeleted describes an ImagedMoment delete"):
        val uuid = UUID.randomUUID()
        val msg  = BulkCrudMessage.videoReferenceDeleted(uuid, 9)
        assertEquals(msg, BulkCrudMessage("Deleted", "ImagedMoment", 9, Some(uuid)))

    test("observationsUpdated describes an Observation update with uuids"):
        val uuids = Seq(UUID.randomUUID(), UUID.randomUUID())
        val msg   = BulkCrudMessage.observationsUpdated(uuids, 2)
        assertEquals(msg, BulkCrudMessage("Updated", "Observation", 2, uuids = Some(uuids)))

    test("imagedMomentsMoved describes an ImagedMoment update with the new video and uuids"):
        val video = UUID.randomUUID()
        val uuids = Seq(UUID.randomUUID())
        val msg   = BulkCrudMessage.imagedMomentsMoved(video, uuids, 1)
        assertEquals(msg, BulkCrudMessage("Updated", "ImagedMoment", 1, Some(video), uuids = Some(uuids)))

    test("JSON round-trips"):
        val msgs = List(
            BulkCrudMessage.conceptRenamed("a", "b", 1),
            BulkCrudMessage.toConceptRenamed("c", "d", 2),
            BulkCrudMessage.videoReferenceDeleted(UUID.randomUUID(), 3),
            BulkCrudMessage.observationsUpdated(Seq(UUID.randomUUID(), UUID.randomUUID()), 2),
            BulkCrudMessage.imagedMomentsMoved(UUID.randomUUID(), Seq(UUID.randomUUID()), 1)
        )
        msgs.foreach(m => assertEquals(decode[BulkCrudMessage](m.toJson), Right(m)))

    test("JSON omits fields that are not set"):
        val uuid = UUID.randomUUID()
        val json = parse(BulkCrudMessage.videoReferenceDeleted(uuid, 4).toJson).toOption.get
        val keys = json.asObject.get.keys.toSet
        assertEquals(keys, Set("action", "dataType", "count", "videoReferenceUuid"))

    test("publish sends the message to the bus"):
        val bus      = PublishSubject.create[Any]()
        val observer = bus.test()
        val msg      = BulkCrudMessage.conceptRenamed("a", "b", 1)
        BulkCrudMessage.publish(msg, bus)
        assertEquals(observer.values().asScala.toList, List(msg))

    test("publish skips messages where nothing changed"):
        val bus      = PublishSubject.create[Any]()
        val observer = bus.test()
        BulkCrudMessage.publish(BulkCrudMessage.conceptRenamed("a", "b", 0), bus)
        observer.assertNoValues()

    test("publish does not throw when a subscriber fails"):
        val bus = PublishSubject.create[Any]()
        bus.subscribe(_ => throw new RuntimeException("boom"), _ => ())
        BulkCrudMessage.publish(BulkCrudMessage.conceptRenamed("a", "b", 1), bus)
