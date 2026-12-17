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

import io.nats.client.Nats as NatsClient
import io.reactivex.rxjava3.subjects.PublishSubject
import org.mbari.annosaurus.messaging.{CrudMessage, Message, ReloadAllMessage}
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName

import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}

/**
 * Annosaurus must start, and keep working, when NATS is enabled but the NATS server is down. Connecting happens on a
 * background thread, and the messages made meanwhile wait in the queue.
 */
class NatsStartupSuite extends munit.FunSuite:

    private def freePort(): Int =
        val socket = new ServerSocket(0)
        try socket.getLocalPort
        finally socket.close()

    private def timed[T](fn: => T): (T, Long) =
        val start  = System.currentTimeMillis()
        val result = fn
        (result, System.currentTimeMillis() - start)

    test("autowire, publishing and close do not block when the NATS server is down"):
        val config        = NatsConfig(s"nats://localhost:${freePort()}", enable = true, topic = "test.startup.down")
        val subject       = PublishSubject.create[Any]().toSerialized
        val (nats, natsMs) = timed(Nats.autowire(Some(config), subject))
        assert(nats.isDefined, "Nats.autowire should succeed even though NATS is down")
        assert(natsMs < 2000, s"Nats.autowire took ${natsMs}ms")

        val msg            = CrudMessage(CrudMessage.Actions.Created, CrudMessage.DataTypes.Observation, UUID.randomUUID())
        val (_, publishMs) = timed(subject.onNext(msg))
        assert(publishMs < 2000, s"Publishing took ${publishMs}ms")
        assert(!nats.get.awaitReady(Duration.ofMillis(500)), "Cannot be subscribed while NATS is down")

        val (_, closeMs) = timed(nats.foreach(_.close()))
        assert(closeMs < 3000, s"close took ${closeMs}ms")

    test("publishing and receiving start once the NATS server becomes available"):
        val port    = freePort()
        val topic   = "test.startup.recovers"
        val config  = NatsConfig(s"nats://localhost:$port", enable = true, topic = topic)
        val subject = PublishSubject.create[Any]().toSerialized
        val nats    = Nats.autowire(Some(config), subject).getOrElse(fail("Nats.autowire returned None"))
        val remote  = new LinkedBlockingQueue[Message[?]]()
        nats.remote.subscribe(m => remote.offer(m))

        // A change made while NATS is down waits in the queue
        val queued = CrudMessage(CrudMessage.Actions.Created, CrudMessage.DataTypes.Observation, UUID.randomUUID())
        subject.onNext(queued)

        val container = new GenericContainer(DockerImageName.parse("nats:latest"))
        container.addExposedPort(4222)
        container.setPortBindings(java.util.List.of(s"$port:4222"))
        container.start()
        try
            val nc       = NatsClient.connect(config.url)
            val received = new LinkedBlockingQueue[String]()
            nc.createDispatcher(m => received.offer(new String(m.getData, StandardCharsets.UTF_8))).subscribe(topic)
            nc.flush(Duration.ofSeconds(2))

            assert(nats.awaitReady(Duration.ofSeconds(20)), "Nats never subscribed after NATS came up")
            // Changes from other instances may have been missed while it was down
            assertEquals(Option(remote.poll(5, TimeUnit.SECONDS)), Some(ReloadAllMessage))

            // The queued message may predate our raw subscription, so publish until one arrives
            var found    = false
            val deadline = System.currentTimeMillis() + 20000
            while !found && System.currentTimeMillis() < deadline do
                subject.onNext(queued)
                found = Option(received.poll(1, TimeUnit.SECONDS)).contains(queued.toJson)
            assert(found, "Nothing was published after NATS came up")

            // And it hears about changes from other instances
            val fromOther = CrudMessage(CrudMessage.Actions.Deleted, CrudMessage.DataTypes.Association, UUID.randomUUID())
            nc.publish(topic, fromOther.toJson.getBytes(StandardCharsets.UTF_8))
            nc.flush(Duration.ofSeconds(2))
            assertEquals(Option(remote.poll(5, TimeUnit.SECONDS)), Some(fromOther))
            nc.close()
        finally
            nats.close()
            container.stop()
