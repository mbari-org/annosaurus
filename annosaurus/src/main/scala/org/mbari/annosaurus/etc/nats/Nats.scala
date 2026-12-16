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
import io.nats.client.{Connection, ConnectionListener, Message as NatsMessage, Nats as JNats, Options}
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.subjects.{PublishSubject, Subject}
import org.mbari.annosaurus.etc.jdk.Loggers
import org.mbari.annosaurus.etc.jdk.Loggers.given
import org.mbari.annosaurus.messaging.{Message, ReloadAllMessage}

import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import scala.util.Try
import scala.util.control.NonFatal

/**
 * Publishes CRUD messages from an RxJava subject to a NATS topic, and receives the messages that other annosaurus
 * instances publish to the same topic.
 *
 * Messages from the source are placed on an internal queue and published
 * asynchronously by a daemon worker thread. Each message is serialized to JSON
 * and sent to the configured NATS topic using UTF-8 encoding, with an
 * [[Nats.OriginHeader]] header that identifies this instance.
 *
 * Messages arriving on the topic from other instances are emitted on [[remote]]; this instance's own messages are
 * skipped. When several instances run behind a load balancer, this lets each one tell its SSE clients about changes
 * made through any instance. Do not feed `remote` back into the source, or messages would be republished in a loop.
 * If the NATS server doesn't support headers, own messages can't be recognized, so nothing is received.
 *
 * Messages published by other instances while this one is disconnected are lost. So each time the connection is
 * re-established and the topic subscription restored, a [[ReloadAllMessage]] is emitted on [[remote]], telling SSE
 * clients to reload everything. That covers jnats' own automatic reconnects and the reconnects this class makes after
 * a failed publish. It isn't emitted for the first connection, when nothing is subscribed to [[remote]] yet.
 *
 * If publishing fails, the message is requeued and the publisher attempts to
 * reconnect to NATS. Reconnection is retried while the publisher remains open,
 * using exponential backoff up to a maximum delay.
 *
 * Call `close()` to stop the worker thread, close the current NATS connection,
 * dispose the source subscription, and run the configured close operation.
 *
 * @param url     the NATS server URL to connect to
 * @param topic   the NATS subject to publish messages to
 * @param source  the messages to publish, typically from [[NatsObservable]]
 * @param closeOp an optional operation invoked when the publisher is closed
 */
class Nats(val url: String, val topic: String, val source: Observable[Message[?]], closeOp: () => Unit = () => {}) extends AutoCloseable:

    private val log = Loggers(getClass)

    /** Identifies the messages this instance publishes, so it can skip them when they come back from NATS */
    val instanceId: String = UUID.randomUUID().toString

    private val remoteSubject: Subject[Message[?]] = PublishSubject.create[Message[?]]().toSerialized

    /** Messages published to the topic by other annosaurus instances */
    val remote: Observable[Message[?]] = remoteSubject

    @volatile private var nc: Connection = connect()
    private val queue                    = new LinkedBlockingQueue[Message[?]]()
    private val disposable: Disposable   = source.subscribe(m => queue.offer(m))

    @volatile var ok = true

    val thread = new Thread(
        () =>
            while ok do
                try
                    val msg = queue.poll(3600L, TimeUnit.SECONDS)
                    if msg != null then publish(msg)
                catch
                    case NonFatal(e) =>
                        log.atWarn
                            .withCause(e)
                            .log("Unexpected error in NatsPublisher thread")
        ,
        "NatsPublisher"
    )
    thread.setDaemon(true)
    thread.start()

    /** Connects to NATS and subscribes to the topic. Used for the first connection and after reconnecting. */
    private def connect(): Connection =
        val options = new Options.Builder()
            .server(url)
            .connectionListener(onConnectionEvent)
            .build()
        val conn    = JNats.connect(options)
        if conn.getServerInfo.isHeadersSupported then
            val _ = conn.createDispatcher(receive).subscribe(topic) // closed along with the connection
        else
            log.atWarn.log(s"NATS server at $url does not support headers; not receiving messages from other instances")
        conn

    /**
     * jnats reconnects on its own and restores subscriptions. Once they're restored, anything published while we were
     * disconnected is lost, so tell SSE clients to reload. Waiting for RESUBSCRIBED rather than RECONNECTED means a
     * change published after the reload is received as a message.
     */
    private def onConnectionEvent(conn: Connection, event: ConnectionListener.Events): Unit =
        if event == ConnectionListener.Events.RESUBSCRIBED then
            log.atInfo.log(s"Resubscribed to NATS at $url; telling SSE clients to reload since changes may have been missed")
            emitReloadAll(conn)

    /** Only when receiving: without header support this instance doesn't subscribe, so it misses nothing */
    private def emitReloadAll(conn: Connection): Unit =
        if conn.getServerInfo.isHeadersSupported then remoteSubject.onNext(ReloadAllMessage)

    /** Forces jnats to drop and re-establish the connection. For tests. */
    private[nats] def forceReconnect(): Unit = nc.forceReconnect()

    private def receive(msg: NatsMessage): Unit =
        val origin = Option(msg.getHeaders).flatMap(h => Option(h.getFirst(Nats.OriginHeader)))
        if !origin.contains(instanceId) then
            val json = new String(msg.getData, StandardCharsets.UTF_8)
            NatsObservable.parse(json) match
                case Some(m) => remoteSubject.onNext(m)
                case None    => log.atDebug.log(s"Ignoring unrecognized message on NATS topic '$topic': $json")

    private def publish(msg: Message[?]): Unit = {
        try
            val data = msg.toJson.getBytes(StandardCharsets.UTF_8)
            if nc.getServerInfo.isHeadersSupported then
                nc.publish(topic, new Headers().put(Nats.OriginHeader, instanceId), data)
            else nc.publish(topic, data)
        catch
            case NonFatal(e) =>
                log.atWarn.withCause(e).log("Failed to publish to NATS, requeueing message and reconnecting")
                queue.offer(msg)
                reconnect()
    }

    private def reconnect(): Unit =
        var delay    = 1000L
        var connected = false
        while !connected && ok do
            Try(nc.close())
            try
                log.atInfo.log(s"Attempting to reconnect to NATS at $url ...")
                nc = connect()
                connected = true
                log.atInfo.log("Reconnected to NATS successfully")
                // A new connection, so jnats won't report RESUBSCRIBED: changes made meanwhile may have been missed
                emitReloadAll(nc)
            catch
                case NonFatal(e) =>
                    log.atWarn.withCause(e).log(s"Reconnect failed, retrying in ${delay}ms")
                    Thread.sleep(delay)
                    delay = Math.min(delay * 2, 30000L)

    override def close(): Unit =
        ok = false
        Try(nc.close())
        disposable.dispose()
        remoteSubject.onComplete()
        closeOp()

object Nats:

    private val log = Loggers(getClass)

    /** NATS message header holding the [[Nats.instanceId]] of the publishing annosaurus instance */
    val OriginHeader: String = "Annosaurus-Origin"


    /**
     * Creates a NATS publisher when configuration is present and enabled.
     *
     * Attempts to initialize a publisher using the configured NATS URL and topic,
     * subscribing it to the supplied source. If no configuration is provided, the
     * configuration is disabled, or initialization fails, no publisher is returned.
     * Initialization failures are logged.
     *
     * @param opt    optional NATS configuration used to create the publisher
     * @param source the reactive source from which messages are received. This is typically the `sink`
     *  used by @CrudPublisher to publish messages from the database transaction notifier.
     * @return an optional NATS publisher, or `None` when NATS is not configured, disabled, or initialization fails
     */
    def autowire(opt: Option[NatsConfig], source: Observable[?]): Option[Nats] =
        val x: Option[Nats] = try
            for
                config <- opt
                if config.enable
            yield {
                val natsSource = NatsObservable(source)    
                new Nats(config.url, config.topic, natsSource)
            } 
        catch
            case NonFatal(e) =>
                log.atError.withCause(e).log("Failed to initialize NATS publisher")
                None
        log(x)
        x


    def log(opt: Option[Nats]): Unit = opt match
        case None    => log.atInfo.log("NATS is not enabled/configured")
        case Some(p) =>
            log.atInfo.log(s"NATS is publishing and receiving changes at '${p.url}' using topic '${p.topic}' (instance ${p.instanceId})")
