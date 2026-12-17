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

/**
 * Signals that changes may have been missed, so anything may have changed and consumers should reload everything.
 * Emitted on [[org.mbari.annosaurus.etc.nats.Nats.remote]] each time the NATS subscription is established or restored, because
 * messages published by other instances while this one wasn't subscribed are lost. SSE clients receive it as `reload {}`.
 *
 * It describes this instance's view of other instances' changes, so it is never published to NATS.
 */
case object ReloadAllMessage extends Message[Unit]:

    override def content: Unit = ()

    def toJson: String = "{}"
