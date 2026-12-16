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

import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.subjects.{PublishSubject, Subject}
import org.mbari.annosaurus.etc.jdk.Loggers
import org.mbari.annosaurus.etc.jdk.Loggers.given
import org.mbari.annosaurus.etc.sse.SseObservable.ServerSentEvent

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 * Sits between the event source and the SSE connections. Events are put on one bounded queue and passed on to
 * subscribers (one per connection) from a single daemon thread, so the thread that committed a change never waits on
 * SSE clients, and memory stays bounded when events arrive faster than they can be sent.
 *
 *   - Events queued together form a batch. Identical events in a batch are sent once. Order is preserved.
 *   - When the queue is full, events are dropped and counted. Before the next batch, the queue is drained and one
 *     [[SseObservable.ReloadAll]] is sent in place of everything dropped or drained, so clients refresh everything.
 *     Events queued after that are sent normally.
 *   - While nobody is subscribed, events are not queued.
 *   - Every `keepAliveMillis` the same thread sends a `: ping` comment to every subscriber, so proxies don't close
 *     idle connections. One heartbeat serves every connection; EventSource ignores comments.
 *
 * @param source
 *   The events to send, typically from [[SseObservable]]
 * @param keepAliveMillis
 *   How often a `: ping` comment is sent
 * @param maxQueueSize
 *   How many unsent events are held before the queue overflows
 */
class SseBroadcaster(
    source: Observable[ServerSentEvent],
    keepAliveMillis: Long = SseBroadcaster.DefaultKeepAliveMillis,
    maxQueueSize: Int = SseBroadcaster.MaxQueueSize
) extends AutoCloseable:

    require(keepAliveMillis > 0, s"keepAliveMillis must be positive, not $keepAliveMillis")

    private val log     = Loggers(getClass)
    private val queue   = new LinkedBlockingQueue[ServerSentEvent](maxQueueSize)
    private val dropped = new AtomicLong(0)
    private val subject: Subject[ServerSentEvent] = PublishSubject.create[ServerSentEvent]().toSerialized

    @volatile private var ok = true

    /** The events to send to SSE clients. Subscribe once per connection. Subscribers are called on one thread. */
    val events: Observable[ServerSentEvent] = subject

    private val disposable: Disposable = source.subscribe(offer)

    private val thread = new Thread(() => run(), "SseBroadcaster")
    thread.setDaemon(true)
    thread.start()

    /** Queues an event. Never blocks. */
    private def offer(event: ServerSentEvent): Unit =
        if subject.hasObservers && !queue.offer(event) then dropped.incrementAndGet()

    private def run(): Unit =
        var nextPing = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(keepAliveMillis)
        while ok do
            try
                reportDropped()
                // Wait for an event, but no longer than the next ping. Drops only happen while events are arriving, so
                // a pending reload never waits on an idle queue.
                val wait = math.max(0L, nextPing - System.nanoTime())
                Option(queue.poll(wait, TimeUnit.NANOSECONDS)).foreach: first =>
                    val pending = new java.util.ArrayList[ServerSentEvent]()
                    pending.add(first)
                    queue.drainTo(pending)
                    // Coalesce duplicates that arrived together. ServerSentEvent is a String, so equal frames are equal.
                    pending.asScala.distinct.foreach(emit)
                if System.nanoTime() - nextPing >= 0 then
                    emit(SseBroadcaster.Ping)
                    nextPing = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(keepAliveMillis)
            catch
                case _: InterruptedException => ok = false
                case NonFatal(e)             => log.atWarn.withCause(e).log("Unexpected error in SseBroadcaster thread")

    /** Replaces dropped events, and whatever is still queued, with one reload */
    private def reportDropped(): Unit =
        val lost = dropped.getAndSet(0)
        if lost > 0 then
            val pending = new java.util.ArrayList[ServerSentEvent]()
            queue.drainTo(pending)
            log.atWarn
                .log(
                    s"SSE queue is full: dropped $lost events and coalesced ${pending.size()} queued events. " +
                        "Telling clients to reload everything"
                )
            emit(SseObservable.ReloadAll)

    private def emit(event: ServerSentEvent): Unit =
        if ok then subject.onNext(event)

    override def close(): Unit =
        ok = false
        disposable.dispose()
        thread.interrupt()
        subject.onComplete()

object SseBroadcaster:

    /** The default bound on unsent events */
    val MaxQueueSize: Int = 1000

    /** The default interval between pings */
    val DefaultKeepAliveMillis: Long = 30000L

    /** A comment line. EventSource ignores it; it only keeps the connection from looking idle. */
    val Ping: ServerSentEvent = ServerSentEvent(": ping\n\n")
