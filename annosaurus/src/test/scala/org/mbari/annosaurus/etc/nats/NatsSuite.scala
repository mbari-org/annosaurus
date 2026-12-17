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

import io.nats.client.impl.Headers
import io.nats.client.{Message as NatsMessage, Nats as NatsClient}
import io.reactivex.rxjava3.subjects.PublishSubject
import org.mbari.annosaurus.etc.circe.CirceCodecs.given
import org.mbari.annosaurus.messaging.{BulkCrudMessage, CrudMessage, CrudPublisher, Message, ReloadAllMessage}
import org.mbari.annosaurus.repository.jpa.TransactionNotifier
import org.mbari.annosaurus.repository.jpa.entity.{AssociationEntity, ImagedMomentEntity, ObservationEntity}
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName

import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}

class NatsSuite extends munit.FunSuite:

    // --- Docker / NATS wiring (set up once for all tests) ---

    val container = new GenericContainer(DockerImageName.parse("nats:latest"))
    container.addExposedPort(4222)
    container.start()
    Runtime.getRuntime.addShutdownHook(new Thread(() => container.stop()))

    val natsUrl = s"nats://localhost:${container.getMappedPort(4222)}"
    val topic   = "test.annotations"

    // Dedicated subjects so tests are isolated from the global TransactionNotifier and EventBus. As in Main,
    // CrudPublisher turns transaction notifications into CrudMessages on the bus that Nats listens to.
    val notifications = PublishSubject.create[Any]().toSerialized
    val subject       = PublishSubject.create[Any]().toSerialized
    val crudPublisher = new CrudPublisher(notifications, subject)
    val config    = NatsConfig(url = natsUrl, enable = true, topic = topic)
    val publisher = Nats.autowire(Some(config), subject)
        .getOrElse(fail("NatsPublisher.autowire returned None"))

    // Subscriber that collects raw JSON (and the full NATS messages, for headers) from NATS into queues
    val nc          = NatsClient.connect(natsUrl)
    val received    = new LinkedBlockingQueue[String]()
    val receivedRaw = new LinkedBlockingQueue[NatsMessage]()
    val dispatcher  = nc.createDispatcher(msg =>
        receivedRaw.offer(msg)
        received.offer(new String(msg.getData, StandardCharsets.UTF_8))
    )
    dispatcher.subscribe(topic)

    // What the publisher reports as coming from other instances
    val remoteReceived = new LinkedBlockingQueue[Message[?]]()
    publisher.remote.subscribe(m => remoteReceived.offer(m))

    nc.flush(Duration.ofSeconds(2))
    // Nats connects in the background. Don't start the tests until it is subscribed.
    assert(publisher.awaitReady(Duration.ofSeconds(10)), "Nats never subscribed")

    override def afterAll(): Unit =
        crudPublisher.close()
        publisher.close()
        nc.close()

    // --- helpers ---

    /** Drains the queue before each test to prevent cross-test interference. */
    override def beforeEach(context: BeforeEach): Unit =
        received.clear()
        receivedRaw.clear()
        remoteReceived.clear()

    def pollMessage(timeoutMs: Long = 3000): Option[CrudMessage] =
        Option(received.poll(timeoutMs, TimeUnit.MILLISECONDS)).flatMap { json =>
            io.circe.parser.decode[CrudMessage](json).toOption
        }

    def pollRemote(timeoutMs: Long = 3000): Option[Message[?]] =
        Option(remoteReceived.poll(timeoutMs, TimeUnit.MILLISECONDS))

    /** Publishes JSON to the topic as another annosaurus instance would */
    def publishAsOtherInstance(json: String, origin: String = UUID.randomUUID().toString): Unit =
        nc.publish(topic, new Headers().put(Nats.OriginHeader, origin), json.getBytes(StandardCharsets.UTF_8))

    def fireEvent(action: TransactionNotifier.Action, clazz: Class[?], uuid: UUID): Unit =
        notifications.onNext(
            new TransactionNotifier.Message(action, clazz, uuid)
        )

    // --- tests ---

    test("publishes CREATED message when an ObservationEntity is persisted"):
        val uuid = UUID.randomUUID()
        fireEvent(TransactionNotifier.Action.CREATE, classOf[ObservationEntity], uuid)
        assertEquals(
            pollMessage(),
            Some(CrudMessage(CrudMessage.Actions.Created, CrudMessage.DataTypes.Observation, uuid))
        )

    test("publishes UPDATED message when an ObservationEntity is updated"):
        val uuid = UUID.randomUUID()
        fireEvent(TransactionNotifier.Action.UPDATE, classOf[ObservationEntity], uuid)
        assertEquals(
            pollMessage(),
            Some(CrudMessage(CrudMessage.Actions.Updated, CrudMessage.DataTypes.Observation, uuid))
        )

    test("publishes DELETED message when an ObservationEntity is removed"):
        val uuid = UUID.randomUUID()
        fireEvent(TransactionNotifier.Action.REMOVE, classOf[ObservationEntity], uuid)
        assertEquals(
            pollMessage(),
            Some(CrudMessage(CrudMessage.Actions.Deleted, CrudMessage.DataTypes.Observation, uuid))
        )

    test("publishes CREATED message when an AssociationEntity is persisted"):
        val uuid = UUID.randomUUID()
        fireEvent(TransactionNotifier.Action.CREATE, classOf[AssociationEntity], uuid)
        assertEquals(
            pollMessage(),
            Some(CrudMessage(CrudMessage.Actions.Created, CrudMessage.DataTypes.Association, uuid))
        )

    test("publishes UPDATED message when an AssociationEntity is updated"):
        val uuid = UUID.randomUUID()
        fireEvent(TransactionNotifier.Action.UPDATE, classOf[AssociationEntity], uuid)
        assertEquals(
            pollMessage(),
            Some(CrudMessage(CrudMessage.Actions.Updated, CrudMessage.DataTypes.Association, uuid))
        )

    test("publishes DELETED message when an AssociationEntity is removed"):
        val uuid = UUID.randomUUID()
        fireEvent(TransactionNotifier.Action.REMOVE, classOf[AssociationEntity], uuid)
        assertEquals(
            pollMessage(),
            Some(CrudMessage(CrudMessage.Actions.Deleted, CrudMessage.DataTypes.Association, uuid))
        )

    test("does not publish for unrecognised entity types"):
        fireEvent(TransactionNotifier.Action.CREATE, classOf[String], UUID.randomUUID())
        assertEquals(pollMessage(timeoutMs = 500), None)

    test("publishes CrudMessages for data types other than Observation and Association"):
        val uuid = UUID.randomUUID()
        fireEvent(TransactionNotifier.Action.CREATE, classOf[ImagedMomentEntity], uuid)
        assertEquals(
            pollMessage(),
            Some(CrudMessage(CrudMessage.Actions.Created, CrudMessage.DataTypes.ImagedMoment, uuid))
        )

    test("publishes BulkCrudMessages"):
        val msg = BulkCrudMessage.conceptRenamed("Nanomia", "Nanomia bijuga", 12)
        subject.onNext(msg)
        val json = Option(received.poll(3000, TimeUnit.MILLISECONDS))
        assertEquals(json.flatMap(j => io.circe.parser.decode[BulkCrudMessage](j).toOption), Some(msg))

    test("tags published messages with this instance's origin header"):
        fireEvent(TransactionNotifier.Action.CREATE, classOf[ObservationEntity], UUID.randomUUID())
        val msg = Option(receivedRaw.poll(3000, TimeUnit.MILLISECONDS)).getOrElse(fail("no message published"))
        assertEquals(msg.getHeaders.getFirst(Nats.OriginHeader), publisher.instanceId)

    test("does not report its own messages as remote"):
        fireEvent(TransactionNotifier.Action.CREATE, classOf[ObservationEntity], UUID.randomUUID())
        assert(pollMessage().isDefined, "message should still be published")
        assertEquals(pollRemote(timeoutMs = 500), None)

    test("reports CrudMessages published by other instances as remote"):
        val msg = CrudMessage(CrudMessage.Actions.Updated, CrudMessage.DataTypes.ImageReference, UUID.randomUUID())
        publishAsOtherInstance(msg.toJson)
        assertEquals(pollRemote(), Some(msg))

    test("reports BulkCrudMessages published by other instances as remote"):
        val msg = BulkCrudMessage.videoReferenceDeleted(UUID.randomUUID(), 3)
        publishAsOtherInstance(msg.toJson)
        assertEquals(pollRemote(), Some(msg))

    test("reports messages without an origin header as remote"):
        val msg = CrudMessage(CrudMessage.Actions.Deleted, CrudMessage.DataTypes.Observation, UUID.randomUUID())
        nc.publish(topic, msg.toJson.getBytes(StandardCharsets.UTF_8))
        assertEquals(pollRemote(), Some(msg))

    test("ignores messages on the topic that are not CRUD messages"):
        publishAsOtherInstance("""{"hello":"world"}""")
        assertEquals(pollRemote(timeoutMs = 500), None)

    test("a change made through one instance reaches the other instance"):
        val otherSubject   = PublishSubject.create[Any]().toSerialized
        val other          = Nats.autowire(Some(config), otherSubject).getOrElse(fail("second instance failed"))
        val otherRemote    = new LinkedBlockingQueue[Message[?]]()
        other.remote.subscribe(m => otherRemote.offer(m))
        try
            assert(other.awaitReady(Duration.ofSeconds(10)), "The second instance never subscribed")
            // Its first subscription is announced with a reload, since anything published before it was missed
            assertEquals(Option(otherRemote.poll(3000, TimeUnit.MILLISECONDS)), Some(ReloadAllMessage))
            val uuid = UUID.randomUUID()
            fireEvent(TransactionNotifier.Action.CREATE, classOf[ObservationEntity], uuid)
            val expected = CrudMessage(CrudMessage.Actions.Created, CrudMessage.DataTypes.Observation, uuid)
            assertEquals(Option(otherRemote.poll(3000, TimeUnit.MILLISECONDS)), Some(expected))
            assertEquals(pollRemote(timeoutMs = 500), None)
        finally other.close()

    test("reports a reload when the NATS connection is re-established, then keeps receiving"):
        // Messages published while disconnected are lost, so SSE clients are told to reload everything
        publisher.forceReconnect()
        assertEquals(pollRemote(), Some(ReloadAllMessage))
        val msg = CrudMessage(CrudMessage.Actions.Created, CrudMessage.DataTypes.Observation, UUID.randomUUID())
        publishAsOtherInstance(msg.toJson)
        assertEquals(pollRemote(), Some(msg))
        assertEquals(pollRemote(timeoutMs = 500), None, "Expected one reload per reconnect")

    test("does not publish a reload to NATS"):
        publisher.forceReconnect()
        assertEquals(pollRemote(), Some(ReloadAllMessage))
        assertEquals(Option(received.poll(500, TimeUnit.MILLISECONDS)), None)

    test("keeps publishing after the NATS connection is re-established"):
        publisher.forceReconnect()
        assertEquals(pollRemote(), Some(ReloadAllMessage))
        val uuid = UUID.randomUUID()
        fireEvent(TransactionNotifier.Action.UPDATE, classOf[ObservationEntity], uuid)
        assertEquals(
            pollMessage(),
            Some(CrudMessage(CrudMessage.Actions.Updated, CrudMessage.DataTypes.Observation, uuid))
        )

    test("publishes identical messages queued together once"):
        val msg = CrudMessage(CrudMessage.Actions.Updated, CrudMessage.DataTypes.Observation, UUID.randomUUID())
        (1 to 20).foreach(_ => subject.onNext(msg))
        Thread.sleep(500)
        assert(received.size() >= 1 && received.size() < 20, s"Expected coalescing but received ${received.size()}")

    test("autowire does nothing when NATS is disabled or unconfigured"):
        def connectThreads = Thread.getAllStackTraces.keySet.toArray.count(_.asInstanceOf[Thread].getName == "Nats-connect")
        val before = connectThreads
        assertEquals(Nats.autowire(None, subject), None)
        assertEquals(Nats.autowire(Some(config.copy(enable = false)), subject), None)
        assertEquals(connectThreads, before, "A disabled NATS must not start connecting")
