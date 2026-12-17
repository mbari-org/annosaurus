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
import io.nats.client.{Connection, ConnectionListener, Message as JMessage, Nats as JNats, Options}
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.subjects.{PublishSubject, Subject}
import org.mbari.annosaurus.etc.jdk.Loggers
import org.mbari.annosaurus.etc.jdk.Loggers.given
import org.mbari.annosaurus.messaging.Message

import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit}
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal

/**
 * How a service's messages travel on its NATS topic. Shared with oni: keep the two copies alike.
 */
trait NatsProtocol[A]:

    /** Header holding the publishing instance's [[Nats.instanceId]], so an instance can skip its own messages */
    def originHeader: String

    def encode(message: A): String

    /** None for anything that isn't a message of this protocol */
    def decode(json: String): Option[A]

    /**
     * Emitted on [[Nats.remote]] whenever the topic subscription is established or restored: messages other instances
     * published while this one wasn't subscribed are lost, so receivers must reload everything.
     */
    def reloadAll: A

/**
 * Publishes this instance's messages to a NATS topic, and receives the messages that other instances of the same
 * service publish there. Shared with oni: the class is the same in both, and only the companion object (which
 * wires in the service's messages) differs. Keep them alike.
 *
 * '''Publishing.''' Messages from `source` go on a bounded queue and are published by a daemon thread, so a slow or
 * unavailable NATS server never blocks the thread that committed a change. Identical messages that are queued
 * together are published once. If the queue is full (a long outage), the newest message is dropped: messages only
 * say that something changed, and receivers re-query. Each message carries the [[NatsProtocol.originHeader]] header
 * with this instance's [[instanceId]].
 *
 * '''Receiving.''' Messages from other instances are emitted on [[remote]]; this instance's own are skipped. Never feed
 * `remote` back into `source`, or messages would be republished in a loop. If the server doesn't support headers, own
 * messages can't be recognized, so nothing is received.
 *
 * '''Connecting.''' The connection is made on a background thread, so creating a Nats never blocks or fails when the
 * server is down; messages wait in the queue until it connects. jnats then reconnects forever by itself and restores
 * the subscription. Each time the subscription is established or restored, [[NatsProtocol.reloadAll]] is emitted on
 * `remote`, because messages published while this instance wasn't subscribed are lost.
 *
 * @param url
 *   the NATS server, e.g. nats://localhost:4222
 * @param topic
 *   the NATS subject to publish to and receive from
 * @param source
 *   this instance's messages to publish
 * @param protocol
 *   how messages are encoded, recognized and reloaded
 * @param remoteSink
 *   receives other instances' messages. It's never completed, so it may be shared.
 * @tparam A
 *   the messages published and received
 * @tparam R
 *   what `remote` carries: A, or a supertype when `remoteSink` is shared with other kinds of message
 * @param instanceId
 *   identifies this instance's messages. Only overridden in tests.
 * @param maxQueueSize
 *   bounds the queue of unpublished messages
 */
class Nats[A, R >: A](
    val url: String,
    val topic: String,
    source: Observable[? <: A],
    protocol: NatsProtocol[A],
    remoteSink: Subject[R],
    val instanceId: String = UUID.randomUUID().toString,
    maxQueueSize: Int = Nats.MaxQueueSize
) extends AutoCloseable:

    private val log = Loggers(getClass)

    /** Messages published to the topic by other instances, plus a reloadAll each time the subscription is restored */
    val remote: Observable[R] = remoteSink

    private val queue                    = new LinkedBlockingQueue[A](maxQueueSize)
    private val dropped                  = new AtomicLong(0)
    private val ready                    = new CountDownLatch(1)
    @volatile private var ok             = true
    @volatile private var nc: Connection = null
    // jnats' reconnect count when we subscribed. -1 until then.
    @volatile private var reconnectsAtSubscribe = -1L

    // Subscribed before anything else starts, so no message published after construction is missed
    private val disposable: Disposable = source.subscribe(m => offer(m))

    private val connector = new Thread(() => connectAndSubscribe(), "Nats-connect")
    connector.setDaemon(true)
    connector.start()

    private val worker = new Thread(() => run(), "Nats-publish")
    worker.setDaemon(true)
    worker.start()

    /**
     * Waits until connected and, if the server supports headers, subscribed.
     * @return
     *   false if the timeout elapsed first, e.g. because NATS is down
     */
    def awaitReady(timeout: Duration): Boolean = ready.await(timeout.toMillis, TimeUnit.MILLISECONDS)

    /** Queues a message for publishing. Never blocks. */
    private def offer(message: A): Unit =
        if !queue.offer(message) then dropped.incrementAndGet()

    // --- connecting and receiving

    /** BLOCKS until connected, which is forever while the server is down. Runs on the connector thread. */
    private def connectAndSubscribe(): Unit =
        try
            val options = Options
                .builder()
                .server(url)
                .maxReconnects(-1) // jnats' default gives up after 60 attempts, about 2 minutes
                .reconnectWait(Duration.ofSeconds(2))
                .connectionListener((conn, event) => onConnectionEvent(conn, event))
                .build()
            val conn    = JNats.connectReconnectOnConnect(options)
            this.synchronized:
                if !ok then Try(conn.close())
                else
                    nc = conn
                    reconnectsAtSubscribe = reconnects(conn)
                    if supportsHeaders(conn) then
                        val _ = conn.createDispatcher(msg => receive(msg)).subscribe(topic) // closed along with the connection
                        Try(conn.flush(Duration.ofSeconds(2))) // make sure the server knows about the subscription
                        log.atInfo.log(s"Subscribed to '$topic' at $url (instance $instanceId)")
                        // Anything published before now was missed. Harmless at startup, when nothing is cached yet.
                        emitReloadAll()
                    else
                        log.atWarn
                            .log(s"NATS server at $url does not support headers; not receiving messages from other instances")
                    ready.countDown()
        catch
            case _: InterruptedException => () // closed before NATS became available
            case NonFatal(e)             => log.atError.withCause(e).log(s"Unable to connect to NATS at $url")

    /**
     * jnats reconnects on its own and restores subscriptions. Messages published while we were disconnected are lost,
     * so tell receivers to reload. Waiting for RESUBSCRIBED rather than RECONNECTED means a message published after
     * the reload is received.
     *
     * When the server was down at startup, jnats also reports RESUBSCRIBED for the first connection, on its own thread
     * and possibly after we've subscribed. That one is skipped, because subscribing emits its own reload: only a
     * reconnect made after we subscribed counts.
     */
    private def onConnectionEvent(conn: Connection, event: ConnectionListener.Events): Unit =
        if event == ConnectionListener.Events.RESUBSCRIBED &&
            reconnectsAtSubscribe >= 0 &&
            reconnects(conn) > reconnectsAtSubscribe &&
            supportsHeaders(conn)
        then
            log.atInfo.log(s"Resubscribed to NATS at $url; reloading since messages may have been missed")
            emitReloadAll()

    private def emitReloadAll(): Unit =
        try remoteSink.onNext(protocol.reloadAll)
        catch case NonFatal(e) => log.atWarn.withCause(e).log("Failed to emit a reload")

    private def reconnects(conn: Connection): Long = Try(conn.getStatistics.getReconnects).getOrElse(0L)

    private def supportsHeaders(conn: Connection): Boolean =
        Try(conn.getServerInfo.isHeadersSupported).getOrElse(false)

    private def receive(msg: JMessage): Unit =
        try
            val origin = Option(msg.getHeaders).flatMap(h => Option(h.getFirst(protocol.originHeader)))
            if !origin.contains(instanceId) then
                val json = new String(msg.getData, StandardCharsets.UTF_8)
                protocol.decode(json) match
                    case Some(m) => remoteSink.onNext(m)
                    case None    => log.atDebug.log(s"Ignoring an unrecognized message on NATS topic '$topic': $json")
        catch case NonFatal(e) => log.atWarn.withCause(e).log("Failed to handle a message from NATS")

    /** Forces jnats to drop and re-establish the connection. For tests. */
    private[nats] def forceReconnect(): Unit = Option(nc).foreach(_.forceReconnect())

    // --- publishing

    private def run(): Unit =
        while ok do
            try
                reportDropped()
                val conn = nc
                if conn == null then Thread.sleep(200) // not connected yet: leave messages in the queue
                else
                    val first = queue.poll(1, TimeUnit.SECONDS)
                    if first != null then
                        val pending = new java.util.ArrayList[A]()
                        pending.add(first)
                        queue.drainTo(pending)
                        // Identical messages queued together are published once, e.g. many rows changed by one commit
                        pending.asScala.distinct.foreach(m => publish(conn, m))
            catch
                case _: InterruptedException => ok = false
                case NonFatal(e)             => log.atWarn.withCause(e).log("Unexpected error in the NATS publish thread")

    private def reportDropped(): Unit =
        val n = dropped.getAndSet(0)
        if n > 0 then log.atWarn.log(s"The NATS queue is full; dropped $n messages")

    /** jnats buffers while it reconnects. If even that fails, the message is dropped rather than retried forever. */
    private def publish(conn: Connection, message: A): Unit =
        try
            val data = protocol.encode(message).getBytes(StandardCharsets.UTF_8)
            if supportsHeaders(conn) then conn.publish(topic, new Headers().put(protocol.originHeader, instanceId), data)
            else conn.publish(topic, data)
        catch case NonFatal(e) => log.atWarn.withCause(e).log(s"Failed to publish to NATS, dropping $message")

    override def close(): Unit =
        this.synchronized:
            ok = false
        connector.interrupt()
        worker.interrupt()
        disposable.dispose()
        Option(nc).foreach: c =>
            Try(c.flush(Duration.ofSeconds(1)))
            Try(c.close())

object Nats:

    private val log = Loggers(getClass)

    val MaxQueueSize = 10000

    /** NATS message header holding the [[Nats.instanceId]] of the publishing annosaurus instance */
    val OriginHeader: String = NatsObservable.originHeader

    /**
     * Starts publishing this instance's CRUD messages to NATS, and receiving other instances', if NATS is enabled. This
     * is the annosaurus-specific part: oni wires in its own messages here.
     *
     * @param opt
     *   the NATS configuration. None, or disabled, means NATS is not used.
     * @param source
     *   this instance's messages, typically the EventBus that CrudPublisher publishes to
     * @return
     *   None if NATS is not configured, disabled, or could not be set up
     */
    def autowire(opt: Option[NatsConfig], source: Observable[?]): Option[Nats[Message[?], Message[?]]] =
        val x =
            try
                for
                    config <- opt
                    if config.enable
                yield new Nats[Message[?], Message[?]](
                    config.url,
                    config.topic,
                    NatsObservable(source),
                    NatsObservable,
                    PublishSubject.create[Message[?]]().toSerialized
                )
            catch
                case NonFatal(e) =>
                    log.atError.withCause(e).log("Failed to initialize NATS")
                    None
        x match
            case None    => log.atInfo.log("NATS is not enabled/configured")
            case Some(n) =>
                log.atInfo.log(
                    s"NATS is publishing and receiving changes at '${n.url}' using topic '${n.topic}' (instance ${n.instanceId})"
                )
        x
