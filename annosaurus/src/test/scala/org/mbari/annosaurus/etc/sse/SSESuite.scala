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
import io.vertx.core.{Future as VFuture, Vertx}
import io.vertx.ext.web.Router
import org.mbari.annosaurus.AppConfig
import org.mbari.annosaurus.messaging.CrudMessage.{Actions, DataTypes}
import org.mbari.annosaurus.messaging.{CrudMessage, CrudPublisher}
import org.mbari.annosaurus.repository.jpa.TransactionNotifier
import org.mbari.annosaurus.repository.jpa.entity.ObservationEntity

import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the SSE handler in a real Vert.x HTTP server and reads the stream with a Vert.x HTTP client.
 */
class SSESuite extends munit.FunSuite:

    private val vertx: Vertx        = Vertx.vertx()
    private val client: HttpClient  = vertx.createHttpClient()
    private val Connected           = ": connected\n\n"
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

    /** A running server with the SSE handler at /events, fed by `subject`. `subscriptions` counts the open SSE
      * subscriptions to the source. */
    final class Server(val subject: Subject[Any], val port: Int, val subscriptions: AtomicInteger)

    private def withServer[T](keepAliveMillis: Long = NoPingMillis, subject: Subject[Any] = PublishSubject.create[Any]().toSerialized)(
        body: Server => T
    ): T =
        val subs   = new AtomicInteger(0)
        val source = SseObservable(subject)
            .doOnSubscribe(_ => subs.incrementAndGet())
            .doOnDispose(() => subs.decrementAndGet())
        val router = Router.router(vertx)
        router.get("/events").handler(SSE(source, keepAliveMillis))
        val http   = await(vertx.createHttpServer().requestHandler(router).listen(0))
        try body(Server(subject, http.actualPort(), subs))
        finally await(http.close())

    /** A connected client. `text` accumulates everything the server has sent. */
    final class Client(val response: HttpClientResponse, buffer: StringBuffer):
        def text: String       = buffer.toString
        def disconnect(): Unit = await(response.request().connection().close())

        def awaitText(expected: String): Unit =
            eventually(s"Expected:\n$expected\nbut received:\n$text")(text == expected)

    /** Opens /events and waits until the handler has subscribed to the source. */
    private def connect(server: Server): Client =
        val before   = server.subscriptions.get()
        val buffer   = new StringBuffer()
        // The body handler is set on the event loop as soon as the response arrives so no chunk is missed
        val response = await(
            client
                .request(HttpMethod.GET, server.port, "localhost", "/events")
                .compose(req =>
                    req.send()
                        .map { resp =>
                            resp.handler(b => buffer.append(b.toString))
                            resp
                        }
                )
        )
        val c = Client(response, buffer)
        eventually(s"Stream did not open with '$Connected': ${c.text}")(c.text.startsWith(Connected))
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
            c.disconnect()
        }

    test("sends a connected comment as soon as the stream opens"):
        withServer() { server =>
            val c = connect(server)
            assertEquals(c.text, Connected)
            c.disconnect()
        }

    test("streams a CrudMessage as a named event"):
        withServer() { server =>
            val c   = connect(server)
            val msg = newMessage()
            server.subject.onNext(msg)
            c.awaitText(Connected + eventOf(msg))
            c.disconnect()
        }

    test("streams events in the order they are published"):
        withServer() { server =>
            val c    = connect(server)
            val msgs = Actions.values.toList.map(newMessage)
            msgs.foreach(server.subject.onNext)
            c.awaitText(Connected + msgs.map(eventOf).mkString)
            c.disconnect()
        }

    test("does not send values that are not CrudMessages"):
        withServer() { server =>
            val c   = connect(server)
            val msg = newMessage()
            server.subject.onNext("not a crud message")
            server.subject.onNext(UUID.randomUUID())
            server.subject.onNext(msg) // published last, so earlier values would already be in the stream
            c.awaitText(Connected + eventOf(msg))
            c.disconnect()
        }

    test("sends each event to every connected client"):
        withServer() { server =>
            val clients = List.fill(3)(connect(server))
            val msg     = newMessage(Actions.Updated)
            server.subject.onNext(msg)
            clients.foreach(_.awaitText(Connected + eventOf(msg)))
            clients.foreach(_.disconnect())
        }

    test("a client only receives events published after it connects"):
        withServer() { server =>
            val first  = connect(server)
            val early  = newMessage()
            server.subject.onNext(early)
            first.awaitText(Connected + eventOf(early))

            val second = connect(server)
            val late   = newMessage(Actions.Deleted)
            server.subject.onNext(late)
            first.awaitText(Connected + eventOf(early) + eventOf(late))
            second.awaitText(Connected + eventOf(late))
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
            assert(c.text.stripPrefix(Connected).split("\n\n").forall(_.matches("event: created\ndata: \\{.*}")))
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
            val chunks = c.text.stripPrefix(Connected).split("\n\n").toList
            assert(chunks.forall(s => s == ": ping" || s.startsWith("event: created\ndata: ")), c.text)
            c.disconnect()
        }

    test("disposes its subscription when the client disconnects"):
        withServer() { server =>
            val c = connect(server)
            assert(server.subject.hasObservers)
            c.disconnect()
            eventually("Subscription was not disposed")(server.subscriptions.get() == 0)
            assert(!server.subject.hasObservers, "Source still has observers after the client disconnected")
        }

    test("only the disconnected client's subscription is disposed"):
        withServer() { server =>
            val staying = connect(server)
            val leaving = connect(server)
            leaving.disconnect()
            eventually("Subscription was not disposed")(server.subscriptions.get() == 1)

            val msg = newMessage()
            server.subject.onNext(msg)
            staying.awaitText(Connected + eventOf(msg))
            staying.disconnect()
        }

    test("streams CRUD events from TransactionNotifier messages end to end"):
        val notifications = PublishSubject.create[Any]().toSerialized
        val bus           = PublishSubject.create[Any]().toSerialized
        val publisher     = new CrudPublisher(notifications, bus)
        try
            withServer(subject = bus) { server =>
                val c    = connect(server)
                val uuid = UUID.randomUUID()
                notifications.onNext(TransactionNotifier.Message(TransactionNotifier.Action.REMOVE, classOf[ObservationEntity], uuid))
                c.awaitText(Connected + eventOf(CrudMessage(Actions.Deleted, DataTypes.Observation, uuid)))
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
            eventually("handler never subscribed")(subject.hasObservers)
            val msg = newMessage()
            subject.onNext(msg)
            eventually(s"Received:\n$buffer")(buffer.toString == Connected + eventOf(msg))
        finally await(http.close())

    test("AppConfig loads an SSE configuration"):
        val config = AppConfig.DefaultSseConfig
        assert(config.isDefined)
        assert(config.get.keepAliveMillis > 0)
