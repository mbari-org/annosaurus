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
import org.mbari.annosaurus.etc.circe.CirceCodecs.given
import org.mbari.annosaurus.messaging.CrudMessage.{Actions, DataTypes}
import org.mbari.annosaurus.repository.jpa.TransactionNotifier
import org.mbari.annosaurus.repository.jpa.TransactionNotifier.Action
import org.mbari.annosaurus.repository.jpa.entity.*

import java.util.UUID

class CrudMessageSuite extends munit.FunSuite:

    private def notification(action: Action, clazz: Class[?], uuid: UUID = UUID.randomUUID()) =
        TransactionNotifier.Message(action, clazz, uuid)

    test("apply(Actions, DataTypes, UUID) stores the enum names"):
        val uuid = UUID.randomUUID()
        assertEquals(
            CrudMessage(Actions.Created, DataTypes.VideoReferenceInfo, uuid),
            CrudMessage("Created", "VideoReferenceInfo", uuid)
        )

    test("content is the uuid"):
        val uuid = UUID.randomUUID()
        assertEquals(CrudMessage(Actions.Updated, DataTypes.Observation, uuid).content, uuid)

    test("maps each TransactionNotifier action"):
        val expected = Map(Action.CREATE -> Actions.Created, Action.UPDATE -> Actions.Updated, Action.REMOVE -> Actions.Deleted)
        assertEquals(expected.size, Action.values.length)
        expected.foreach { (action, crudAction) =>
            val uuid = UUID.randomUUID()
            assertEquals(
                CrudMessage(notification(action, classOf[ObservationEntity], uuid)),
                Some(CrudMessage(crudAction, DataTypes.Observation, uuid))
            )
        }

    test("maps each entity class to a data type"):
        val expected = Map[Class[?], DataTypes](
            classOf[ObservationEntity]              -> DataTypes.Observation,
            classOf[AssociationEntity]              -> DataTypes.Association,
            classOf[CachedAncillaryDatumEntity]     -> DataTypes.AncillaryData,
            classOf[ImagedMomentEntity]             -> DataTypes.ImagedMoment,
            classOf[ImageReferenceEntity]           -> DataTypes.ImageReference,
            classOf[CachedVideoReferenceInfoEntity] -> DataTypes.VideoReferenceInfo
        )
        assertEquals(expected.values.toSet, DataTypes.values.toSet)
        expected.foreach { (clazz, dataType) =>
            val uuid = UUID.randomUUID()
            assertEquals(
                CrudMessage(notification(Action.CREATE, clazz, uuid)),
                Some(CrudMessage(Actions.Created, dataType, uuid)),
                clazz.getName
            )
        }

    test("maps subclasses of entities, such as Hibernate proxies"):
        val proxyClass = (new ImagedMomentEntity {}).getClass
        assertNotEquals[Class[?], Class[?]](proxyClass, classOf[ImagedMomentEntity])
        val uuid       = UUID.randomUUID()
        assertEquals(
            CrudMessage(notification(Action.UPDATE, proxyClass, uuid)),
            Some(CrudMessage(Actions.Updated, DataTypes.ImagedMoment, uuid))
        )

    test("returns None for classes that are not annotation entities"):
        assertEquals(CrudMessage(notification(Action.CREATE, classOf[String])), None)
        assertEquals(CrudMessage(notification(Action.REMOVE, classOf[Object])), None)

    test("toJson has action, dataType and uuid fields"):
        val uuid = UUID.randomUUID()
        val json = parse(CrudMessage(Actions.Deleted, DataTypes.Association, uuid).toJson).toOption.get
        val c    = json.hcursor
        assertEquals(c.get[String]("action"), Right("Deleted"))
        assertEquals(c.get[String]("dataType"), Right("Association"))
        assertEquals(c.get[UUID]("uuid"), Right(uuid))

    test("toJson round-trips through the circe decoder"):
        val msg = CrudMessage(Actions.Updated, DataTypes.AncillaryData, UUID.randomUUID())
        assertEquals(decode[CrudMessage](msg.toJson), Right(msg))
