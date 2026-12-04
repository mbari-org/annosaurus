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

import org.mbari.annosaurus.etc.circe.CirceCodecs.{*, given}
import org.mbari.annosaurus.repository.jpa.TransactionNotifier
import org.mbari.annosaurus.repository.jpa.entity.{AssociationEntity, CachedAncillaryDatumEntity, CachedVideoReferenceInfoEntity, ImageReferenceEntity, ImagedMomentEntity, ObservationEntity}

import java.util.UUID 

final case class CrudMessage(action: String, dataType: String, uuid: UUID) extends Message[UUID]:

    override def content: UUID = uuid

    def toJson: String = this.stringify


object CrudMessage:
    
    enum Actions:
        case Deleted, Created, Updated

    enum DataTypes:
        case Association, AncillaryData, ImagedMoment, ImageReference, Observation, VideoReferenceInfo


    private val observationClass = classOf[ObservationEntity]
    private val associationClass = classOf[AssociationEntity]
    private val ancillaryDataClass = classOf[CachedAncillaryDatumEntity]
    private val imagedMomentClass = classOf[ImagedMomentEntity]
    private val imageReferenceClass = classOf[ImageReferenceEntity]
    private val videoReferenceInfoClass = classOf[CachedVideoReferenceInfoEntity]

    /**
     * Factory method for creating a CrudMessage.
     * @param action 1 of Created, Updated, or Deleted
     * @param dataType 1 of Association, AncillaryData, ImagedMoment, ImageReference, or Observation
     * @param uuid The uuid of the record that was affected
     * @return A CrudMessage
     */
    def apply(action: Actions, dataType: DataTypes, uuid: UUID): CrudMessage =
        CrudMessage(action.toString, dataType.toString, uuid)
    
    def apply(msg: TransactionNotifier.Message[?]): Option[CrudMessage] =
        val action = msg.action match
            case TransactionNotifier.Action.CREATE => Some(Actions.Created)
            case TransactionNotifier.Action.UPDATE => Some(Actions.Updated)
            case TransactionNotifier.Action.REMOVE => Some(Actions.Deleted)
            case _ => None

        val clazz = msg.clazz()

        val dataType = clazz match {
            case c if observationClass.isAssignableFrom(c) => Some(DataTypes.Observation)
            case c if associationClass.isAssignableFrom(c) => Some(DataTypes.Association)
            case c if ancillaryDataClass.isAssignableFrom(c) => Some(DataTypes.AncillaryData)
            case c if imagedMomentClass.isAssignableFrom(c) => Some(DataTypes.ImagedMoment)
            case c if imageReferenceClass.isAssignableFrom(c) => Some(DataTypes.ImageReference)
            case c if videoReferenceInfoClass.isAssignableFrom(c) => Some(DataTypes.VideoReferenceInfo)
            case _ => None
        }
        
        for {
            a <- action
            d <- dataType
        } yield CrudMessage(a, d, msg.uuid)
