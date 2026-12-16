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

package org.mbari.annosaurus.etc.jwt

import io.reactivex.rxjava3.subjects.PublishSubject
import io.vertx.core.http.{HttpClient, HttpHeaders, HttpMethod, RequestOptions}
import io.vertx.core.{Future as VFuture, Vertx}
import io.vertx.ext.web.Router
import org.mbari.annosaurus.domain.Unauthorized
import org.mbari.annosaurus.etc.circe.CirceCodecs.given
import org.mbari.annosaurus.etc.sse.{SSE, SseObservable}

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs JwtAuthHandler in front of the SSE handler in a real Vert.x server, as Main wires it.
 */
class JwtAuthHandlerSuite extends munit.FunSuite:

    private val vertx: Vertx       = Vertx.vertx()
    private val client: HttpClient = vertx.createHttpClient()
    private val TimeoutMillis      = 5000L
    private val jwtService         = JwtService("mbari", "foo", "secret")

    override def afterAll(): Unit =
        await(client.close())
        await(vertx.close())

    private def await[T](f: VFuture[T]): T =
        f.toCompletionStage.toCompletableFuture.get(TimeoutMillis, TimeUnit.MILLISECONDS)

    /** Status, WWW-Authenticate header, the first chunk of body (an SSE stream never ends) and the number of SSE
      * subscriptions to the source that were opened. */
    final case class Result(status: Int, wwwAuthenticate: Option[String], firstChunk: String, subscriptions: Int)

    private def request(
        authorization: Option[String],
        uri: String = "/events",
        allowQueryToken: Boolean = false
    ): Result =
        val subs   = new AtomicInteger(0)
        val source = SseObservable(PublishSubject.create[Any]()).doOnSubscribe(_ => subs.incrementAndGet())
        val router = Router.router(vertx)
        router.get("/events").handler(JwtAuthHandler(jwtService, allowQueryToken)).handler(SSE(source, 600000L))
        val http   = await(vertx.createHttpServer().requestHandler(router).listen(0))
        try
            val options = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setPort(http.actualPort())
                .setHost("localhost")
                .setURI(uri)
            authorization.foreach(a => options.putHeader(HttpHeaders.AUTHORIZATION, a))
            val chunk    = new java.util.concurrent.CompletableFuture[String]()
            val response = await(
                client
                    .request(options)
                    .compose(req =>
                        req.send().map { resp =>
                            resp.handler(b => chunk.complete(b.toString))
                            resp.endHandler(_ => chunk.complete(""))
                            resp
                        }
                    )
            )
            val body     = chunk.get(TimeoutMillis, TimeUnit.MILLISECONDS)
            val result   = Result(response.statusCode(), Option(response.getHeader("WWW-Authenticate")), body, subs.get())
            await(response.request().connection().close())
            result
        finally await(http.close())

    private def assertRejected(result: Result, message: String)(using munit.Location): Unit =
        assertEquals(result.status, 401)
        assertEquals(result.wwwAuthenticate, Some("Bearer"))
        assertEquals(io.circe.parser.decode[Unauthorized](result.firstChunk), Right(Unauthorized(message)))
        assertEquals(result.subscriptions, 0, "A rejected client must not subscribe to the event source")

    // --- bearerToken ---

    test("bearerToken extracts the token and matches the scheme case-insensitively"):
        assertEquals(JwtAuthHandler.bearerToken("Bearer abc"), Some("abc"))
        assertEquals(JwtAuthHandler.bearerToken("bearer abc"), Some("abc"))
        assertEquals(JwtAuthHandler.bearerToken("  BEARER   abc  "), Some("abc"))

    test("bearerToken rejects missing, empty and non-bearer headers"):
        assertEquals(JwtAuthHandler.bearerToken(null), None)
        assertEquals(JwtAuthHandler.bearerToken(""), None)
        assertEquals(JwtAuthHandler.bearerToken("Bearer"), None)
        assertEquals(JwtAuthHandler.bearerToken("Bearer   "), None)
        assertEquals(JwtAuthHandler.bearerToken("Basic dXNlcjpwYXNz"), None)
        assertEquals(JwtAuthHandler.bearerToken("Bearerabc"), None)

    // --- handler in front of SSE ---

    test("a valid token opens the stream"):
        val jwt    = jwtService.authorize("foo").get
        val result = request(Some(s"Bearer $jwt"))
        assertEquals(result.status, 200)
        assert(result.firstChunk.startsWith("retry: 3000\n\n"), result.firstChunk)
        assertEquals(result.subscriptions, 1)

    test("a missing Authorization header is rejected"):
        assertRejected(request(None), "Missing token")

    test("a non-bearer Authorization header is rejected"):
        assertRejected(request(Some("Basic dXNlcjpwYXNz")), "Missing token")

    test("a malformed token is rejected"):
        assertRejected(request(Some("Bearer not-a-jwt")), "Invalid token")

    test("a token signed with a different secret is rejected"):
        val forged = JwtService("mbari", "foo", "other-secret").authorize("foo").get
        assertRejected(request(Some(s"Bearer $forged")), "Invalid token")

    test("a token from a different issuer is rejected"):
        val other = JwtService("someone-else", "foo", "secret").authorize("foo").get
        assertRejected(request(Some(s"Bearer $other")), "Invalid token")

    // --- queryToken ---

    test("queryToken extracts the token parameter"):
        assertEquals(JwtAuthHandler.queryToken("token=abc"), Some("abc"))
        assertEquals(JwtAuthHandler.queryToken("a=1&token=abc&b=2"), Some("abc"))
        assertEquals(JwtAuthHandler.queryToken("TOKEN=abc"), Some("abc"))
        assertEquals(JwtAuthHandler.queryToken("%74oken=abc"), Some("abc"))
        assertEquals(JwtAuthHandler.queryToken("token=a%2Eb"), Some("a.b"))

    test("queryToken ignores missing, empty and undecodable values"):
        assertEquals(JwtAuthHandler.queryToken(null), None)
        assertEquals(JwtAuthHandler.queryToken(""), None)
        assertEquals(JwtAuthHandler.queryToken("token"), None)
        assertEquals(JwtAuthHandler.queryToken("token="), None)
        assertEquals(JwtAuthHandler.queryToken("tokens=abc&xtoken=abc"), None)
        assertEquals(JwtAuthHandler.queryToken("token=%zz"), None)
        assertEquals(JwtAuthHandler.queryToken("token=&token=abc"), Some("abc"))

    // --- redact ---

    test("redact replaces token values and keeps everything else"):
        assertEquals(JwtAuthHandler.redact("/v1/events?token=abc.def.ghi"), "/v1/events?token=REDACTED")
        assertEquals(JwtAuthHandler.redact("/v1/events?a=1&token=abc&b=2"), "/v1/events?a=1&token=REDACTED&b=2")
        assertEquals(JwtAuthHandler.redact("/v1/events?token=a&token=b"), "/v1/events?token=REDACTED&token=REDACTED")
        assertEquals(JwtAuthHandler.redact("/v1/events?token=abc#frag"), "/v1/events?token=REDACTED#frag")

    test("redact catches every spelling that queryToken accepts"):
        val spellings = List("token=abc", "TOKEN=abc", "Token=abc", "%74oken=abc", "%54OKEN=abc", "token")
        spellings.foreach { q =>
            val out = JwtAuthHandler.redact(s"/events?$q")
            assert(!out.contains("abc"), s"$q was not redacted: $out")
        }

    test("redact leaves URIs without a token unchanged"):
        assertEquals(JwtAuthHandler.redact(null), null)
        assertEquals(JwtAuthHandler.redact("/v1/observations"), "/v1/observations")
        assertEquals(JwtAuthHandler.redact("/v1/q?concept=Nanomia&limit=10"), "/v1/q?concept=Nanomia&limit=10")
        assertEquals(JwtAuthHandler.redact("/v1/q?tokens=1&xtoken=2"), "/v1/q?tokens=1&xtoken=2")

    test("redact does not throw on malformed encoding and hides undecodable parameters"):
        assertEquals(JwtAuthHandler.redact("/v1/events?%uf=abc&a=1"), "/v1/events?REDACTED&a=1")
        assertEquals(JwtAuthHandler.redact("/v1/events?token=%uf"), "/v1/events?token=REDACTED")

    // --- query token in front of SSE ---

    test("a valid query token opens the stream when allowed"):
        val jwt    = jwtService.authorize("foo").get
        val result = request(None, s"/events?token=$jwt", allowQueryToken = true)
        assertEquals(result.status, 200)
        assert(result.firstChunk.startsWith("retry: 3000\n\n"), result.firstChunk)
        assertEquals(result.subscriptions, 1)

    test("a query token is ignored unless allowed"):
        val jwt = jwtService.authorize("foo").get
        assertRejected(request(None, s"/events?token=$jwt"), "Missing token")

    test("an invalid query token is rejected"):
        assertRejected(request(None, "/events?token=not-a-jwt", allowQueryToken = true), "Invalid token")

    test("the Authorization header takes precedence over the query token"):
        val jwt = jwtService.authorize("foo").get
        assertRejected(
            request(Some("Bearer not-a-jwt"), s"/events?token=$jwt", allowQueryToken = true),
            "Invalid token"
        )
