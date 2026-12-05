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

package org.mbari.annosaurus

import io.reactivex.rxjava3.core.Observable
import io.vertx.core.http.HttpServerOptions
import io.vertx.core.{Vertx, VertxOptions}
import io.vertx.ext.web.Router
import org.mbari.annosaurus.etc.jdk.Loggers
import org.mbari.annosaurus.etc.jdk.Loggers.given
import org.mbari.annosaurus.etc.jwt.JwtAuthHandler
import org.mbari.annosaurus.etc.nats.Nats
import org.mbari.annosaurus.etc.rxjava.EventBus
import org.mbari.annosaurus.etc.sse.SSE
import org.mbari.annosaurus.etc.zeromq.ZeroMQ
import org.mbari.annosaurus.messaging.CrudPublisher
import sttp.tapir.server.vertx.VertxFutureServerInterpreter.VertxFutureToScalaFuture
import sttp.tapir.server.vertx.{VertxFutureServerInterpreter, VertxFutureServerOptions}

import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext}

object Main:

    // hold on to messaging objects so they don't get GC'd
    private val eventBus = EventBus.RxSubject
    private val crudPublisher = CrudPublisher.autowire(sink = eventBus) // Publish CRUD events to the event bus
    private val zmq = ZeroMQ.autowire(AppConfig.DefaultZeroMQConfig)
    private val nats = Nats.autowire(AppConfig.DefaultNatsConfig, source = eventBus)
    // SSE clients get this instance's changes plus those other instances publish to NATS. Remote messages must never
    // go onto the eventBus, or they would be published to NATS (and ZeroMQ) again.
    private val sseSource: Observable[Any] = nats match
        case Some(n) => Observable.merge[Any](eventBus, n.remote.map(m => m: Any))
        case None    => eventBus
    private val sse  = SSE.autowire(AppConfig.DefaultSseConfig, source = sseSource)
    private val log = Loggers(this.getClass)

    def main(args: Array[String]): Unit =

        System.setProperty("user.timezone", "UTC")
        val s =
            """
              |   __ _ _ __  _ __   ___  ___  __ _ _   _ _ __ _   _ ___
              |  / _` | '_ \| '_ \ / _ \/ __|/ _` | | | | '__| | | / __|
              | | (_| | | | | | | | (_) \__ \ (_| | |_| | |  | |_| \__ \
              |  \__,_|_| |_|_| |_|\___/|___/\__,_|\__,_|_|   \__,_|___/""".stripMargin + s"  v${AppConfig.Version}"

        println(s)

        given ExecutionContext = ExecutionContext.global

        // Disable server log: https://github.com/softwaremill/tapir/issues/3272
        // https://softwaremill.com/benchmarking-tapir-part-1/
        // https://softwaremill.com/benchmarking-tapir-part-2/

        val serverOptions = VertxFutureServerOptions
            .customiseInterceptors
            .serverLog(None)
            .metricsInterceptor(Endpoints.prometheusMetrics.metricsInterceptor())
            .options

        val port = sys.env.get("HTTP_PORT").flatMap(_.toIntOption).getOrElse(8080)
        log.atInfo.log(s"Starting ${AppConfig.Name} v${AppConfig.Version} on port $port")

        val vertx =
            Vertx.vertx(new VertxOptions().setWorkerPoolSize(AppConfig.NumberOfVertxWorkers))

        // enable deflate and gzip compression
        val httpServerOptions = new HttpServerOptions()
        httpServerOptions.setCompressionSupported(true)

        val server = vertx.createHttpServer(httpServerOptions)
        val router = Router.router(vertx)

        // Log all requests at DEBUG, and log the time taken for each request at INFO. This 
        // gives us visibility into all requests and their performance without overwhelming 
        // the logs with INFO-level messages.
        val debugLogger = log.atDebug // Avoid object allocation
        val infoLogger  = log.atInfo  // Avoid object allocation
        router.route()
           .handler(ctx => {
                val start  = System.currentTimeMillis()
                val method = ctx.request().method()
                // Redacted: SSE clients may pass their JWT as ?token=
                val path   = JwtAuthHandler.redact(ctx.request().uri())
                val remoteAddress = Option(ctx.request().getHeader("X-Real-IP")).getOrElse(ctx.request().remoteAddress().host())
                debugLogger.log(s"→ $method $path from $remoteAddress")
                ctx.addEndHandler(_ =>
                    val dt = System.currentTimeMillis() - start
                    infoLogger.log(s"← $method $path ${dt}ms from $remoteAddress")
                )
                ctx.next()
            })

        // Server-Sent Events. A plain Vert.x route because the Future-based Tapir interpreter can't stream. Tapir's
        // secureEndpoint doesn't apply here, so JwtAuthHandler enforces the same bearer token before the stream opens.
        // Browser EventSource can't set headers, so ?token=<jwt> is also accepted here; every URI we log is redacted.
        sse.foreach(p =>
            router
                .get(s"/${AppConfig.DefaultHttpConfig.contextPath}/events")
                .handler(JwtAuthHandler(AppConfig.DefaultJwtService, allowQueryToken = true))
                .handler(p)
        )

        val interpreter = VertxFutureServerInterpreter(serverOptions)

        // For VertX, we need to separate the non-blocking endpoints from the blocking ones
        Endpoints
            .nonBlockingEndpoints
            .foreach(endpoint =>
                interpreter
                    .route(endpoint)
                    .apply(router) // attaches to vertx router
            )

        Endpoints
            .blockingEndpoints
            .foreach(endpoint =>
                interpreter
                    .blockingRoute(endpoint)
                    .apply(router) // attaches to vertx router
            )

        // Add our metrics endpoints
        interpreter.blockingRoute(Endpoints.metricsEndpoint).apply(router)

        // Add our documentation endpoints
        Endpoints
            .docEndpoints
            .foreach(endpoint =>
                interpreter
                    .blockingRoute(endpoint)
                    .apply(router)
            )

        router
            .getRoutes()
            .forEach(r => log.atInfo.log(f"Adding route: ${r.methods()}%8s ${r.getPath}%s"))

        router
            .errorHandler(
                500,
                ctx =>
                    Option(ctx.failure()) match
                        case Some(_: IllegalArgumentException) =>
                            // Client sent a malformed URL (e.g. invalid percent-encoding like %uf).
                            // Log at WARN — this is a client error, not a server fault.
                            // Avoid calling ctx.request().path() here as path normalization is
                            // what threw in the first place; use uri() for the raw, unnormalized value.
                            log.atWarn.withCause(ctx.failure()).log(s"Bad request (malformed URL): ${JwtAuthHandler.redact(ctx.request().uri())}")
                            if !ctx.response().ended() then ctx.response().setStatusCode(400).end()
                        case Some(t) =>
                            log.atError.withCause(t).log(s"Unhandled exception in route: ${JwtAuthHandler.redact(ctx.request().uri())}")
                            if !ctx.response().ended() then ctx.response().setStatusCode(500).end()
                        case None    =>
                            log.atError.log(s"Error 500 in route: ${JwtAuthHandler.redact(ctx.request().uri())}")
                            if !ctx.response().ended() then ctx.response().setStatusCode(500).end()
            )


        val program = server.requestHandler(router).listen(port).asScala

        Await.result(program, Duration.Inf)
