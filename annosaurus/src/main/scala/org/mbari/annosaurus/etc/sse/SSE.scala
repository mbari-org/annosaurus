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
import io.vertx.core.Handler
import io.vertx.core.http.HttpHeaders
import io.vertx.ext.web.RoutingContext
import org.mbari.annosaurus.etc.jdk.Loggers
import org.mbari.annosaurus.etc.jdk.Loggers.given
import org.mbari.annosaurus.etc.sse.SseObservable.ServerSentEvent
import org.mbari.annosaurus.messaging.CrudMessage

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.Try
import scala.util.control.NonFatal

/**
 * Vert.x route handler that streams SseMessages to a client as Server-Sent Events. Each request gets its own
 * subscription to the source, which is released when the client disconnects.
 *
 * An optional `video_reference_uuid` query parameter limits the stream to events for that video, including
 * annotations moved away from it.
 *
 * @param source The stream of messages. Only SseMessages are sent; everything else is ignored.
 * @param keepAliveMillis How often a `: ping` comment is sent so that proxies don't close idle connections
 */
class SSE(source: Observable[ServerSentEvent], keepAliveMillis: Long = 30000L) extends Handler[RoutingContext]:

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
            .putHeader(HttpHeaders.CONNECTION, "keep-alive")
            // The server enables compression; gzip would buffer events instead of sending them immediately
            .putHeader(HttpHeaders.CONTENT_ENCODING, HttpHeaders.IDENTITY)
        response.write(": connected\n\n")

        // Writes must happen on the request's Vert.x context; messages arrive on database threads
        def send(text: String): Unit =
            context.runOnContext(_ =>
                if !closed.get() && !response.ended() && !response.closed() then
                    if response.writeQueueFull() then log.atDebug.log("SSE client is not keeping up; dropping event")
                    else response.write(text)
            )

        val disposable = source.subscribe(m => send(m.value))

        val timerId = vertx.setPeriodic(keepAliveMillis, _ => send(": ping\n\n"))

        def cleanup(): Unit =
            if closed.compareAndSet(false, true) then
                vertx.cancelTimer(timerId)
                disposable.dispose()

        // addEndHandler (not response.closeHandler) so handlers registered by earlier routes, such as the request
        // logger in Main, are kept. It fires when the response ends or the connection closes.
        ctx.addEndHandler(_ => cleanup())


object SSE:

    private val log = Loggers(getClass)

    def autowire(opt: Option[SseConfig], source: Observable[?]): Option[SSE] =

        val x =
            try
                for
                    config <- opt
                    if config.enable
                yield
                    val sseSource = SseObservable(source)
                    SSE(sseSource, config.keepAliveMillis)
            catch
                case NonFatal(e) =>
                    log.atError.withCause(e).log("Failed to initialize SSE publisher")
                    None
        x match
            case None    => log.atInfo.log("SSE is not enabled")
            case Some(_) => log.atInfo.log("SSE is enabled")
        x
