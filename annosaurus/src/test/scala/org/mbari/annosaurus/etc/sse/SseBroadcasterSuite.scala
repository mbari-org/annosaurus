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

import io.reactivex.rxjava3.subjects.{PublishSubject, Subject}
import org.mbari.annosaurus.etc.sse.SseObservable.ServerSentEvent

import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import scala.jdk.CollectionConverters.*

class SseBroadcasterSuite extends munit.FunSuite:

    private val TimeoutMillis = 5000L

    private def event(n: Int): ServerSentEvent = ServerSentEvent(s"event: created\ndata: {\"n\":$n}\n\n")

    private val Reload = "event: reload\ndata: {}\n\n"

    private val Ping = ": ping\n\n"

    private val NoPingMillis = 600000L // long enough that no ping arrives during a test

    private def eventually(clue: => String)(cond: => Boolean): Unit =
        val deadline = System.currentTimeMillis() + TimeoutMillis
        while !cond && System.currentTimeMillis() < deadline do Thread.sleep(10)
        assert(cond, clue)

    /** Records what the broadcaster emits */
    private class Recorder:
        val received                       = new CopyOnWriteArrayList[String]()
        def onNext(e: ServerSentEvent): Unit = received.add(e.value)
        def values: List[String]           = received.asScala.toList

    /**
     * Holds the broadcaster thread inside delivery of `gate` until released, so a test can fill the queue while the
     * broadcaster is busy.
     */
    private class GatedRecorder(gate: String) extends Recorder:
        val entered = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        override def onNext(e: ServerSentEvent): Unit =
            if e.value == gate then
                entered.countDown()
                release.await()
            super.onNext(e)

    private def withBroadcaster[T](maxQueueSize: Int = 1000, keepAliveMillis: Long = NoPingMillis)(
        body: (Subject[ServerSentEvent], SseBroadcaster) => T
    ): T =
        val source      = PublishSubject.create[ServerSentEvent]().toSerialized
        val broadcaster = new SseBroadcaster(source, keepAliveMillis = keepAliveMillis, maxQueueSize = maxQueueSize)
        try body(source, broadcaster)
        finally broadcaster.close()

    test("forwards events to subscribers in order"):
        withBroadcaster() { (source, broadcaster) =>
            val r = Recorder()
            broadcaster.events.subscribe(r.onNext)
            (1 to 5).map(event).foreach(source.onNext)
            eventually(s"Received ${r.values}")(r.values == (1 to 5).map(event(_).value).toList)
        }

    test("sends each event to every subscriber"):
        withBroadcaster() { (source, broadcaster) =>
            val recorders = List.fill(3)(Recorder())
            recorders.foreach(r => broadcaster.events.subscribe(r.onNext))
            source.onNext(event(1))
            recorders.foreach(r => eventually(s"Received ${r.values}")(r.values == List(event(1).value)))
        }

    test("does not queue events while nobody is subscribed"):
        withBroadcaster() { (source, broadcaster) =>
            source.onNext(event(1))
            val r = Recorder()
            broadcaster.events.subscribe(r.onNext)
            source.onNext(event(2))
            eventually(s"Received ${r.values}")(r.values.nonEmpty)
            Thread.sleep(100)
            assertEquals(r.values, List(event(2).value))
        }

    test("sends identical events that are queued together once"):
        withBroadcaster() { (source, broadcaster) =>
            val r = GatedRecorder(event(1).value)
            broadcaster.events.subscribe(r.onNext)
            source.onNext(event(1))
            assert(r.entered.await(TimeoutMillis, TimeUnit.MILLISECONDS))
            // The broadcaster is held delivering event 1, so these are queued together
            List(2, 2, 3, 2).map(event).foreach(source.onNext)
            r.release.countDown()
            eventually(s"Received ${r.values}")(r.values.size == 3)
            Thread.sleep(100)
            assertEquals(r.values, List(1, 2, 3).map(event(_).value))
        }

    test("replaces events lost to a full queue with one reload, then delivers later events"):
        withBroadcaster(maxQueueSize = 2) { (source, broadcaster) =>
            val r = GatedRecorder(event(1).value)
            broadcaster.events.subscribe(r.onNext)
            source.onNext(event(1))
            assert(r.entered.await(TimeoutMillis, TimeUnit.MILLISECONDS))
            // Held delivering 1: 2 and 3 fill the queue, 4 and 5 are dropped
            (2 to 5).map(event).foreach(source.onNext)
            r.release.countDown()
            eventually(s"Received ${r.values}")(r.values.contains(Reload))
            source.onNext(event(6))
            eventually(s"Received ${r.values}")(r.values.lastOption.contains(event(6).value))
            // The queued 2 and 3 are covered by the reload, so they aren't sent separately
            assertEquals(r.values, List(event(1).value, Reload, event(6).value))
        }

    test("a subscriber that throws does not stop delivery to the others"):
        withBroadcaster() { (source, broadcaster) =>
            broadcaster.events.subscribe(_ => throw new RuntimeException("boom"), _ => ())
            val r = Recorder()
            broadcaster.events.subscribe(r.onNext)
            source.onNext(event(1))
            source.onNext(event(2))
            eventually(s"Received ${r.values}")(r.values == List(event(1).value, event(2).value))
        }

    test("nothing is delivered after close"):
        val source      = PublishSubject.create[ServerSentEvent]().toSerialized
        val broadcaster = new SseBroadcaster(source, keepAliveMillis = 20)
        val r           = Recorder()
        broadcaster.events.subscribe(r.onNext)
        broadcaster.close()
        source.onNext(event(1))
        Thread.sleep(200) // ten keepalive intervals: no pings either
        assertEquals(r.values, Nil)
        assert(!source.hasObservers, "The broadcaster is still subscribed to its source")

    test("sends a ping to every subscriber at each keepalive"):
        withBroadcaster(keepAliveMillis = 50) { (_, broadcaster) =>
            val recorders = List.fill(2)(Recorder())
            recorders.foreach(r => broadcaster.events.subscribe(r.onNext))
            recorders.foreach(r =>
                eventually(s"Expected at least 2 pings, received ${r.values}")(r.values.count(_ == Ping) >= 2)
            )
            assert(recorders.forall(_.values.forall(_ == Ping)), "Only pings were expected")
        }

    test("pings go between events without reordering them"):
        withBroadcaster(keepAliveMillis = 5) { (source, broadcaster) =>
            val r      = Recorder()
            broadcaster.events.subscribe(r.onNext)
            val events = (1 to 50).map(event)
            events.foreach { e =>
                source.onNext(e)
                Thread.sleep(1)
            }
            eventually(s"Received ${r.values}")(r.values.count(_ != Ping) == events.size)
            assertEquals(r.values.filterNot(_ == Ping), events.map(_.value).toList)
            assert(r.values.contains(Ping), "Expected pings among the events")
        }

    test("ReloadAll is a reload event with empty JSON data"):
        assertEquals(SseObservable.ReloadAll.value, Reload)
