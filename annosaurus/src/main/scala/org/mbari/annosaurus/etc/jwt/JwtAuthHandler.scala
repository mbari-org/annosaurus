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

import io.vertx.core.Handler
import io.vertx.core.http.HttpHeaders
import io.vertx.ext.web.RoutingContext
import org.mbari.annosaurus.domain.Unauthorized
import org.mbari.annosaurus.etc.circe.CirceCodecs.{*, given}

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import scala.util.Try

/**
 * Vert.x route handler that requires a valid JWT before passing the request on to the next handler. This gives plain
 * Vert.x routes (which Tapir's `secureEndpoint` doesn't cover) the same rules and the same 401 response as the Tapir
 * endpoints.
 *
 * The token is read from the `Authorization: Bearer <jwt>` header. When `allowQueryToken` is true and there is no
 * header, it is read from the `token` query parameter instead. That exists for browser `EventSource` clients, which
 * can't set headers. Anything that logs request URIs must pass them through [[JwtAuthHandler.redact]] first.
 *
 * Usage: `router.get(path).handler(JwtAuthHandler(jwtService)).handler(protectedHandler)`
 *
 * @param allowQueryToken
 *   Accept `?token=<jwt>` when there is no Authorization header. Only enable this on routes that need it.
 */
class JwtAuthHandler(jwtService: JwtService, allowQueryToken: Boolean = false) extends Handler[RoutingContext]:

    override def handle(ctx: RoutingContext): Unit =
        val request = ctx.request()
        val token   = JwtAuthHandler
            .bearerToken(request.getHeader(HttpHeaders.AUTHORIZATION))
            .orElse(if allowQueryToken then JwtAuthHandler.queryToken(request.query()) else None)
        token match
            case None                                => reject(ctx, "Missing token")
            case Some(jwt) if !jwtService.verify(jwt) => reject(ctx, "Invalid token")
            case Some(_)                             => ctx.next()

    private def reject(ctx: RoutingContext, message: String): Unit =
        ctx.response()
            .setStatusCode(401)
            .putHeader("WWW-Authenticate", "Bearer")
            .putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
            .end(Unauthorized(message).stringify)

object JwtAuthHandler:

    /** Name of the query parameter that may carry the JWT. Matched case-insensitively after URL-decoding. */
    val QueryParam: String = "token"

    /** Replaces the values of redacted query parameters in logs. */
    val Redacted: String = "REDACTED"

    private val Scheme = "bearer "

    /** Extracts the token from an Authorization header value. The scheme is matched case-insensitively. */
    def bearerToken(header: String): Option[String] =
        Option(header)
            .map(_.trim)
            .filter(_.regionMatches(true, 0, Scheme, 0, Scheme.length))
            .map(_.substring(Scheme.length).trim)
            .filter(_.nonEmpty)

    /** Extracts the first non-empty `token` parameter from a raw (still URL-encoded) query string. */
    def queryToken(query: String): Option[String] =
        Option(query)
            .iterator
            .flatMap(_.split("&"))
            .flatMap { part =>
                val eq = part.indexOf('=')
                if eq < 0 then None
                else
                    for
                        name  <- decode(part.substring(0, eq)) if isTokenParam(name)
                        value <- decode(part.substring(eq + 1)).map(_.trim) if value.nonEmpty
                    yield value
            }
            .nextOption()

    /**
     * Returns the URI with the value of every `token` query parameter replaced by [[Redacted]], for logging. It uses
     * the same name matching as [[queryToken]], so any token that could be accepted is also redacted. If a parameter
     * name can't be decoded (e.g. bad percent-encoding), the whole parameter is redacted. This never throws.
     */
    def redact(uri: String): String =
        if uri == null then uri
        else
            val q = uri.indexOf('?')
            if q < 0 then uri
            else
                val hash             = uri.indexOf('#', q)
                val end              = if hash < 0 then uri.length else hash
                val query            = uri.substring(q + 1, end)
                val redactedQuery    = query
                    .split("&", -1)
                    .map { part =>
                        val eq      = part.indexOf('=')
                        val rawName = if eq < 0 then part else part.substring(0, eq)
                        decode(rawName) match
                            case Some(name) if isTokenParam(name) => s"$rawName=$Redacted"
                            case Some(_)                          => part
                            case None                             => Redacted
                    }
                    .mkString("&")
                uri.substring(0, q + 1) + redactedQuery + uri.substring(end)

    private def isTokenParam(name: String): Boolean = name.trim.equalsIgnoreCase(QueryParam)

    private def decode(s: String): Option[String] =
        Try(URLDecoder.decode(s, StandardCharsets.UTF_8)).toOption
