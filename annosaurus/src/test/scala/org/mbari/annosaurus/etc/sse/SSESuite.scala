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
import io.vertx.core.http.{HttpClient, HttpClientResponse, HttpMethod}
import io.vertx.core.{Future as VFuture, Vertx, VertxOptions}
import io.vertx.ext.web.Router
import org.mbari.annosaurus.AppConfig
import org.mbari.annosaurus.messaging.CrudMessage.{Actions, DataTypes}
import org.mbari.annosaurus.messaging.{CrudMessage, CrudPublisher, ReloadAllMessage}
import org.mbari.annosaurus.repository.jpa.TransactionNotifier
import org.mbari.annosaurus.repository.jpa.entity.ObservationEntity

import java.util.UUID
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

/**
 * Runs the SSE handler in a real Vert.x HTTP server and reads the stream with a Vert.x HTTP client.
 */
class SSESuite extends munit.FunSuite:

    private val vertx: Vertx        = Vertx.vertx()
    private val client: HttpClient  = vertx.createHttpClient()
    // Every stream opens with a reconnect hint, then a sync event
    private val Preamble            = "retry: 3000\n\nevent: sync\ndata: {}\n\n"
    private val TimeoutMillis       = 5000L
    private val NoPingMillis        = 600000L // long enough that no ping arrives during a test

    override def afterAll(): Unit =
        await(client.close())
        await(vertx.close())

    // --- helpers ---

    private def await[T](f: VFuture[T]): T =
        f.toCompletionStage.toCompletableFuture.get(TimeoutMillis, TimeUnit.MILLISECONDS)

    private def eventually(clue: => String)(cond: => Boolean): Unit =
        val deadline = System.currentTimeMillis() + TimeoutMillis
        while !cond && System.currentTimeMillis() < deadline do Thread.sleep(10)
        assert(cond, clue)

    /** A running server with the SSE handler at /events, fed by `subject` through an [[SseBroadcaster]], as in
      * production. `subscriptions` counts the open SSE connections' subscriptions to the broadcaster. */
    final class Server(val subject: Subject[Any], val port: Int, val subscriptions: AtomicInteger)

    private def withServer[T](
        keepAliveMillis: Long = NoPingMillis,
        subject: Subject[Any] = PublishSubject.create[Any]().toSerialized,
        maxPending: Int = SSE.MaxPending,
        serverVertx: Vertx = vertx
    )(
        body: Server => T
    ): T =
        val subs        = new AtomicInteger(0)
        val broadcaster = SseBroadcaster(SseObservable(subject), keepAliveMillis)
        val source      = broadcaster.events
            .doOnSubscribe(_ => subs.incrementAndGet())
            .doOnDispose(() => subs.decrementAndGet())
        val router      = Router.router(serverVertx)
        router.get("/events").handler(SSE(source, maxPending))
        val http        = await(serverVertx.createHttpServer().requestHandler(router).listen(0))
        try body(Server(subject, http.actualPort(), subs))
        finally
            await(http.close())
            broadcaster.close()

    /** A connected client. `text` accumulates everything the server has sent. */
    final class Client(val response: HttpClientResponse, buffer: StringBuffer, closedFlag: AtomicBoolean):
        def text: String       = buffer.toString
        def closed: Boolean    = closedFlag.get()
        def disconnect(): Unit = await(response.request().connection().close())

        def awaitText(expected: String): Unit =
            eventually(s"Expected:\n$expected\nbut received:\n$text")(text == expected)

    /** Opens /events and waits until the handler has subscribed to the source. */
    private def connect(server: Server): Client =
        val before   = server.subscriptions.get()
        val buffer   = new StringBuffer()
        val closed   = new AtomicBoolean(false)
        // The body handler is set on the event loop as soon as the response arrives so no chunk is missed
        val response = await(
            client
                .request(HttpMethod.GET, server.port, "localhost", "/events")
                .compose(req =>
                    req.send()
                        .map { resp =>
                            resp.handler(b => buffer.append(b.toString))
                            resp.request().connection().closeHandler(_ => closed.set(true))
                            resp
                        }
                )
        )
        val c = Client(response, buffer, closed)
        eventually(s"Stream did not open with '$Preamble': ${c.text}")(c.text.startsWith(Preamble))
        eventually("SSE handler never subscribed to the source")(server.subscriptions.get() == before + 1)
        c

    private def eventOf(msg: CrudMessage): String =
        s"event: ${msg.action.toLowerCase}\ndata: ${msg.toJson}\n\n"

    private def newMessage(action: Actions = Actions.Created): CrudMessage =
        CrudMessage(action, DataTypes.Observation, UUID.randomUUID())

    // --- tests ---

    test("responds with event-stream headers"):
        withServer() { server =>
            val c       = connect(server)
            val headers = c.response.headers()
            assertEquals(c.response.statusCode(), 200)
            assertEquals(headers.get("Content-Type"), "text/event-stream")
            assertEquals(headers.get("Cache-Control"), "no-cache")
            assertEquals(headers.get("Content-Encoding"), "identity")
            assertEquals(headers.get("Transfer-Encoding"), "chunked")
            // Stops nginx and similar proxies from buffering the stream
            assertEquals(headers.get("X-Accel-Buffering"), "no")
            // Meaningless on HTTP/2, so it isn't sent
            assertEquals(headers.get("Connection"), null)
            c.disconnect()
        }

    test("opens the stream with a retry hint and then a sync event"):
        withServer() { server =>
            val c = connect(server)
            assertEquals(c.text, Preamble)
            c.disconnect()
        }

    test("streams a CrudMessage as a named event"):
        withServer() { server =>
            val c   = connect(server)
            val msg = newMessage()
            server.subject.onNext(msg)
            c.awaitText(Preamble + eventOf(msg))
            c.disconnect()
        }

    test("streams events in the order they are published"):
        withServer() { server =>
            val c    = connect(server)
            val msgs = Actions.values.toList.map(newMessage)
            msgs.foreach(server.subject.onNext)
            c.awaitText(Preamble + msgs.map(eventOf).mkString)
            c.disconnect()
        }

    test("streams a ReloadAllMessage as a reload event with empty data"):
        withServer() { server =>
            val c = connect(server)
            server.subject.onNext(ReloadAllMessage)
            c.awaitText(Preamble + "event: reload\ndata: {}\n\n")
            c.disconnect()
        }

    test("does not send values that are not CrudMessages"):
        withServer() { server =>
            val c   = connect(server)
            val msg = newMessage()
            server.subject.onNext("not a crud message")
            server.subject.onNext(UUID.randomUUID())
            server.subject.onNext(msg) // published last, so earlier values would already be in the stream
            c.awaitText(Preamble + eventOf(msg))
            c.disconnect()
        }

    test("sends each event to every connected client"):
        withServer() { server =>
            val clients = List.fill(3)(connect(server))
            val msg     = newMessage(Actions.Updated)
            server.subject.onNext(msg)
            clients.foreach(_.awaitText(Preamble + eventOf(msg)))
            clients.foreach(_.disconnect())
        }

    test("a client only receives events published after it connects"):
        withServer() { server =>
            val first  = connect(server)
            val early  = newMessage()
            server.subject.onNext(early)
            first.awaitText(Preamble + eventOf(early))

            val second = connect(server)
            val late   = newMessage(Actions.Deleted)
            server.subject.onNext(late)
            first.awaitText(Preamble + eventOf(early) + eventOf(late))
            second.awaitText(Preamble + eventOf(late))
            List(first, second).foreach(_.disconnect())
        }

    test("delivers every event when messages are published from many threads"):
        withServer() { server =>
            val c       = connect(server)
            val n       = 500
            val threads = (0 until 10).map(_ => new Thread(() => (0 until n / 10).foreach(_ => server.subject.onNext(newMessage()))))
            threads.foreach(_.start())
            threads.foreach(_.join())
            eventually(s"Expected $n events")(c.text.split("event: created\n", -1).length - 1 == n)
            // No event was interleaved with another
            assert(c.text.stripPrefix(Preamble).split("\n\n").forall(_.matches("event: created\ndata: \\{.*}")))
            c.disconnect()
        }

    test("sends keep-alive pings"):
        withServer(keepAliveMillis = 50) { server =>
            val c = connect(server)
            eventually(s"Expected at least 2 pings but received:\n${c.text}")(
                c.text.split(": ping\n\n", -1).length - 1 >= 2
            )
            c.disconnect()
        }

    test("pings and events share the stream without corrupting each other"):
        withServer(keepAliveMillis = 5) { server =>
            val c    = connect(server)
            val msgs = (0 until 50).map(_ => newMessage())
            msgs.foreach { m =>
                server.subject.onNext(m)
                Thread.sleep(1)
            }
            eventually("Expected all events")(msgs.forall(m => c.text.contains(eventOf(m))))
            val chunks = c.text.stripPrefix(Preamble).split("\n\n").toList
            assert(chunks.forall(s => s == ": ping" || s.startsWith("event: created\ndata: ")), c.text)
            c.disconnect()
        }

    test("disposes its subscription when the client disconnects"):
        withServer() { server =>
            val c = connect(server)
            c.disconnect()
            eventually("Subscription was not disposed")(server.subscriptions.get() == 0)
        }

    test("only the disconnected client's subscription is disposed"):
        withServer() { server =>
            val staying = connect(server)
            val leaving = connect(server)
            leaving.disconnect()
            eventually("Subscription was not disposed")(server.subscriptions.get() == 1)

            val msg = newMessage()
            server.subject.onNext(msg)
            staying.awaitText(Preamble + eventOf(msg))
            staying.disconnect()
        }

    /**
     * A client that reads the stream's opening and then stops reading, as a stalled browser tab or a hung process
     * would. It's a raw socket with a small receive buffer, so its stall reaches the server quickly.
     */
    final class StalledClient(val socket: java.net.Socket):
        /** True once the server has closed the connection: the remaining bytes are read, then EOF or a reset */
        def awaitClosedByServer(): Boolean =
            socket.setSoTimeout(TimeoutMillis.toInt)
            val in  = socket.getInputStream
            val buf = new Array[Byte](65536)
            try
                while in.read(buf) >= 0 do ()
                true
            catch
                case _: java.net.SocketTimeoutException => false
                case _: java.io.IOException             => true // connection reset by the server

    private def connectStalled(server: Server): StalledClient =
        val before = server.subscriptions.get()
        val socket = new java.net.Socket()
        socket.setReceiveBufferSize(1024)
        socket.connect(new java.net.InetSocketAddress("localhost", server.port))
        val out    = socket.getOutputStream
        out.write("GET /events HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes("US-ASCII"))
        out.flush()
        eventually("SSE handler never subscribed to the source")(server.subscriptions.get() == before + 1)
        StalledClient(socket)

    /** Publishes events, at a rate a reading client keeps up with, until the server is down to `subscriptions` */
    private def publishUntil(server: Server, subscriptions: Int): Unit =
        var published = 0
        while server.subscriptions.get() > subscriptions && published < 200000 do
            (0 until 100).foreach(_ => server.subject.onNext(newMessage()))
            published += 100
            Thread.sleep(2)
        eventually(s"Expected $subscriptions subscriptions after $published events, not ${server.subscriptions.get()}")(
            server.subscriptions.get() == subscriptions
        )

    test("disconnects a client that stops reading, so it reconnects and resyncs"):
        // Skipping events would leave the client silently stale. Closing the connection makes EventSource reconnect,
        // and the new stream's sync tells it to refresh everything.
        withServer() { server =>
            val stalled = connectStalled(server)
            try
                publishUntil(server, subscriptions = 0)
                assert(stalled.awaitClosedByServer(), "The server did not close the stalled client's connection")
            finally stalled.socket.close()
        }

    test("dropping a slow client does not affect other clients"):
        withServer() { server =>
            val reading = connect(server)
            val stalled = connectStalled(server)
            try
                publishUntil(server, subscriptions = 1)
                val msg = newMessage(Actions.Deleted)
                server.subject.onNext(msg)
                eventually("The reading client did not receive the event published after the stalled one was dropped")(
                    reading.text.endsWith(eventOf(msg))
                )
                reading.disconnect()
            finally stalled.socket.close()
        }

    test("drops a client whose event loop can't keep up, without queuing a task per event"):
        // Writes are handed to the client's event loop. If that loop is busy, events must not pile up there without
        // limit: once more than maxPending are waiting, the client is released straight away, on the publishing side.
        val busyVertx = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(1))
        try
            withServer(maxPending = 10, serverVertx = busyVertx) { server =>
                val c       = connect(server)
                val blocked = new CountDownLatch(1)
                val release = new CountDownLatch(1)
                // The server has one event loop, so this blocks every write to the client
                busyVertx.runOnContext(_ =>
                    blocked.countDown()
                    release.await(TimeoutMillis, TimeUnit.MILLISECONDS)
                )
                try
                    assert(blocked.await(TimeoutMillis, TimeUnit.MILLISECONDS), "The event loop was never blocked")
                    (0 until 50).foreach(_ => server.subject.onNext(newMessage()))
                    eventually("The client was not released while its event loop was blocked")(
                        server.subscriptions.get() == 0
                    )
                finally release.countDown()
                eventually("The server did not close the dropped client's connection")(c.closed)
            }
        finally await(busyVertx.close())

    test("streams CRUD events from TransactionNotifier messages end to end"):
        val notifications = PublishSubject.create[Any]().toSerialized
        val bus           = PublishSubject.create[Any]().toSerialized
        val publisher     = new CrudPublisher(notifications, bus)
        try
            withServer(subject = bus) { server =>
                val c    = connect(server)
                val uuid = UUID.randomUUID()
                notifications.onNext(TransactionNotifier.Message(TransactionNotifier.Action.REMOVE, classOf[ObservationEntity], uuid))
                c.awaitText(Preamble + eventOf(CrudMessage(Actions.Deleted, DataTypes.Observation, uuid)))
                c.disconnect()
            }
        finally publisher.close()

    // --- autowire ---

    test("autowire returns None without a config"):
        assertEquals(SSE.autowire(None, PublishSubject.create[Any]()), None)

    test("autowire returns None when SSE is disabled"):
        assertEquals(SSE.autowire(Some(SseConfig(enable = false, keepAliveMillis = 1000)), PublishSubject.create[Any]()), None)

    test("autowire returns a handler that streams from the source when SSE is enabled"):
        val subject = PublishSubject.create[Any]().toSerialized
        val sse     = SSE.autowire(Some(SseConfig(enable = true, keepAliveMillis = NoPingMillis)), subject)
        assert(sse.isDefined)
        val router  = Router.router(vertx)
        router.get("/events").handler(sse.get)
        val http    = await(vertx.createHttpServer().requestHandler(router).listen(0))
        try
            val buffer = new StringBuffer()
            await(
                client
                    .request(HttpMethod.GET, http.actualPort(), "localhost", "/events")
                    .compose(_.send().map(r => r.handler(b => buffer.append(b.toString))))
            )
            // The broadcaster subscribes to the source at once; the stream's sync shows this connection has subscribed
            eventually(s"Stream did not open with '$Preamble': $buffer")(buffer.toString == Preamble)
            val msg = newMessage()
            subject.onNext(msg)
            eventually(s"Received:\n$buffer")(buffer.toString == Preamble + eventOf(msg))
        finally await(http.close())

    test("AppConfig loads an SSE configuration"):
        val config = AppConfig.DefaultSseConfig
        assert(config.isDefined)
        assert(config.get.keepAliveMillis > 0)
