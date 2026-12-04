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
import org.mbari.annosaurus.etc.circe.CirceCodecs.{*, given}
import org.mbari.annosaurus.etc.jdk.Loggers.given
import org.mbari.annosaurus.messaging.CrudMessage.{Actions, DataTypes}

import java.util.UUID
import scala.util.control.NonFatal

/**
 * Notification that many records changed in one operation (e.g. a concept rename or deleting all annotations for a
 * video). Unlike [[CrudMessage]], which names a single record, this describes the scope of the change. Clients should
 * reload any data that falls within that scope.
 *
 * Only the fields relevant to the operation are set; the others are omitted from the JSON.
 *
 * @param action
 *   One of [[CrudMessage.Actions]]
 * @param dataType
 *   One of [[CrudMessage.DataTypes]]
 * @param count
 *   The number of records affected
 * @param videoReferenceUuid
 *   Set when the change is scoped to a single video
 * @param oldConcept
 *   Set for renames. For Associations this is the old `toConcept`
 * @param newConcept
 *   Set for renames. For Associations this is the new `toConcept`
 * @param uuids
 *   Set when the affected records are known. These are the UUIDs of records of `dataType`
 */
final case class BulkCrudMessage(
    action: String,
    dataType: String,
    count: Int,
    videoReferenceUuid: Option[UUID] = None,
    oldConcept: Option[String] = None,
    newConcept: Option[String] = None,
    uuids: Option[Seq[UUID]] = None
) extends Message[BulkCrudMessage]:

    override def content: BulkCrudMessage = this

    def toJson: String = this.stringify

object BulkCrudMessage:

    private val log = System.getLogger(getClass.getName)

    def conceptRenamed(oldConcept: String, newConcept: String, count: Int): BulkCrudMessage =
        BulkCrudMessage(
            Actions.Updated.toString,
            DataTypes.Observation.toString,
            count,
            oldConcept = Some(oldConcept),
            newConcept = Some(newConcept)
        )

    def toConceptRenamed(oldToConcept: String, newToConcept: String, count: Int): BulkCrudMessage =
        BulkCrudMessage(
            Actions.Updated.toString,
            DataTypes.Association.toString,
            count,
            oldConcept = Some(oldToConcept),
            newConcept = Some(newToConcept)
        )

    def videoReferenceDeleted(videoReferenceUuid: UUID, count: Int): BulkCrudMessage =
        BulkCrudMessage(
            Actions.Deleted.toString,
            DataTypes.ImagedMoment.toString,
            count,
            videoReferenceUuid = Some(videoReferenceUuid)
        )

    def observationsUpdated(observationUuids: Seq[UUID], count: Int): BulkCrudMessage =
        BulkCrudMessage(
            Actions.Updated.toString,
            DataTypes.Observation.toString,
            count,
            uuids = Some(observationUuids)
        )

    /**
     * @param newVideoReferenceUuid
     *   The video the imaged moments were moved to
     */
    def imagedMomentsMoved(newVideoReferenceUuid: UUID, imagedMomentUuids: Seq[UUID], count: Int): BulkCrudMessage =
        BulkCrudMessage(
            Actions.Updated.toString,
            DataTypes.ImagedMoment.toString,
            count,
            videoReferenceUuid = Some(newVideoReferenceUuid),
            uuids = Some(imagedMomentUuids)
        )

    /**
     * Sends the message to the bus unless nothing changed. Call this only after the transaction has committed so that
     * clients reloading in response see the new state. Failures are logged and never propagate to the caller, since
     * the database change has already succeeded.
     */
    def publish(msg: BulkCrudMessage, bus: Subject[Any]): Unit =
        if msg.count > 0 then
            try bus.onNext(msg)
            catch case NonFatal(e) => log.atWarn.withCause(e).log(s"Failed to publish $msg")
