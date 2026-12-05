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

import io.nats.client.{Nats as JNats}
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.Subject
import org.mbari.annosaurus.etc.jdk.Loggers
import org.mbari.annosaurus.etc.jdk.Loggers.given
import org.mbari.annosaurus.etc.rxjava.EventBus
import org.mbari.annosaurus.messaging.CrudMessage
import org.mbari.annosaurus.repository.jpa.TransactionNotifier

import java.nio.charset.StandardCharsets
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import scala.util.Try
import scala.util.control.NonFatal

/**
 * Publishes CRUD messages from an RxJava subject to a NATS topic.
 *
 * The publisher subscribes to the supplied source and accepts only `CrudMessage`
 * events. Accepted messages are placed on an internal queue and published
 * asynchronously by a daemon worker thread. Each message is serialized to JSON
 * and sent to the configured NATS topic using UTF-8 encoding.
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
 * @param source  the reactive source from which `CrudMessage` events are received
 * @param closeOp an optional operation invoked when the publisher is closed
 */
class Nats(val url: String, val topic: String, val source: Observable[CrudMessage], closeOp: () => Unit = () => {}) extends AutoCloseable:

    private val log                    = Loggers(getClass)
    @volatile private var nc           = JNats.connect(url)
    private val queue                  = new LinkedBlockingQueue[CrudMessage]()
    private val disposable: Disposable = source.subscribe(m => queue.offer(m))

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

    private def publish(msg: CrudMessage): Unit = {
        try
            nc.publish(topic, msg.toJson.getBytes(StandardCharsets.UTF_8))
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
                nc = JNats.connect(url)
                connected = true
                log.atInfo.log("Reconnected to NATS successfully")
            catch
                case NonFatal(e) =>
                    log.atWarn.withCause(e).log(s"Reconnect failed, retrying in ${delay}ms")
                    Thread.sleep(delay)
                    delay = Math.min(delay * 2, 30000L)

    override def close(): Unit =
        ok = false
        Try(nc.close())
        disposable.dispose()
        closeOp()

object Nats:

    private val log = Loggers(getClass)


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
            log.atInfo.log(s"NATS is publishing annotations to '${p.url}' using topic '${p.topic}'")
