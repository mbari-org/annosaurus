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
import io.vertx.core.Handler
import io.vertx.core.http.HttpHeaders
import io.vertx.ext.web.RoutingContext
import org.mbari.annosaurus.etc.jdk.Loggers
import org.mbari.annosaurus.etc.jdk.Loggers.given
import org.mbari.annosaurus.etc.sse.SseObservable.ServerSentEvent

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.util.control.NonFatal

/**
 * Vert.x route handler that streams ServerSentEvents to a client. Each request gets its own subscription to the
 * source, which is released when the client disconnects.
 *
 * @param source The events to send, already formatted for the wire, including keep-alive pings. Normally
 *   [[SseBroadcaster.events]], which is built from the service's change messages with [[SseObservable]].
 */
class SSE(source: Observable[ServerSentEvent], maxPending: Int = SSE.MaxPending) extends Handler[RoutingContext]:

    private val log = Loggers(getClass)

    override def handle(ctx: RoutingContext): Unit = stream(ctx)

    private def stream(ctx: RoutingContext): Unit =
        val vertx    = ctx.vertx()
        val response = ctx.response()
        val context  = vertx.getOrCreateContext()
        val closed   = new AtomicBoolean(false)

        response
            .setChunked(true)
            .putHeader(HttpHeaders.CONTENT_TYPE, "text/event-stream")
            .putHeader(HttpHeaders.CACHE_CONTROL, "no-cache")
            // The server enables compression; gzip would buffer events instead of sending them immediately
            .putHeader(HttpHeaders.CONTENT_ENCODING, HttpHeaders.IDENTITY)
            // Tell nginx and similar proxies not to buffer the stream
            .putHeader("X-Accel-Buffering", "no")
        response.write(SSE.RetryFrame)

        // Set once the subscription exists, below
        val disposable = new AtomicReference[Disposable]()

        // Events waiting for this client's event loop. At most one drain task is scheduled at a time, and no more than
        // maxPending events wait, so a busy or blocked loop can't build up an unbounded backlog of tasks.
        val pending   = new ConcurrentLinkedQueue[String]()
        val count     = new AtomicInteger(0)
        val scheduled = new AtomicBoolean(false)

        /** Releases the subscription. Runs once; returns true for the call that did it. */
        def cleanup(): Boolean =
            val first = closed.compareAndSet(false, true)
            if first then
                Option(disposable.get()).foreach(_.dispose())
                pending.clear()
            first

        // Skipping events would leave the client silently stale. Closing the connection makes it reconnect, and the
        // new stream's sync tells it to refresh everything. Release the subscription here rather than waiting for the
        // end handler: Vert.x may not report the close while the client still isn't reading.
        def drop(reason: String): Unit =
            if cleanup() then
                log.atDebug.log(s"SSE client is not keeping up ($reason); closing its connection so it reconnects")
                context.runOnContext(_ =>
                    val _ = ctx.request().connection().close()
                )

        // Writes must happen on the request's Vert.x context, so this only drains the pending events
        def drain(): Unit =
            // Cleared before polling, so an event queued from now on schedules another drain rather than being missed
            scheduled.set(false)
            var text = pending.poll()
            while text != null do
                count.decrementAndGet()
                if !closed.get() && !response.ended() && !response.closed() then
                    if response.writeQueueFull() then drop("its write queue is full")
                    else response.write(text)
                text = pending.poll()

        // Called on the broadcaster thread. The overflow check comes before anything is scheduled.
        def send(text: String): Unit =
            if !closed.get() then
                if count.incrementAndGet() > maxPending then drop(s"more than $maxPending events are waiting")
                else
                    pending.offer(text)
                    if scheduled.compareAndSet(false, true) then context.runOnContext(_ => drain())

        // Subscribe before sending sync. A client refreshes on sync, so any change committed after the sync must reach
        // it as an event. Subscribing first guarantees that. (On HTTP/1.1 Vert.x doesn't flush until this handler
        // returns, so the order isn't visible on the wire there, but don't rely on that.)
        disposable.set(source.subscribe(m => send(m.value)))
        response.write(SSE.SyncFrame)

        // addEndHandler (not response.closeHandler) so handlers registered by earlier routes, such as the request
        // logger in Main, are kept. It fires when the response ends or the connection closes.
        ctx.addEndHandler(_ => { val _ = cleanup() })


object SSE:

    private val log = Loggers(getClass)

    /** Tells EventSource to wait 3 seconds before reconnecting after the connection drops */
    val RetryFrame: String = "retry: 3000\n\n"

    /** The most events that may wait for one client's event loop before the client is dropped */
    val MaxPending: Int = 1000

    /**
     * Sent once per connection, after the client is subscribed: anything may have changed, so refresh everything.
     * Nothing is replayed. The data line is required, or EventSource won't dispatch the event.
     */
    val SyncFrame: String = "event: sync\ndata: {}\n\n"

    def autowire(opt: Option[SseConfig], source: Observable[?]): Option[SSE] =

        val x =
            try
                for
                    config <- opt 
                    if config.enable
                yield
                    // One bounded queue, broadcaster thread and heartbeat per instance, shared by every connection. Its
                    // thread is a daemon, and it lives as long as the server, so it isn't closed explicitly.
                    val broadcaster = SseBroadcaster(SseObservable(source), config.keepAliveMillis)
                    SSE(broadcaster.events)
            catch
                case NonFatal(e) =>
                    log.atError.withCause(e).log("Failed to initialize SSE publisher")
                    None
        x match
            case None    => log.atInfo.log("SSE is not enabled")
            case Some(_) => log.atInfo.log("SSE is enabled")
        x
