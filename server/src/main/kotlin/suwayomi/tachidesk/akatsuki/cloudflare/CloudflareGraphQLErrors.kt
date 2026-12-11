package suwayomi.tachidesk.akatsuki.cloudflare

/*
 * Akatsuki fork additions: turn a Cloudflare challenge failure into a clean GraphQL error that clients can act on.
 */

import graphql.GraphQLError
import graphql.GraphqlErrorBuilder
import graphql.execution.ResultPath
import graphql.language.SourceLocation

object CloudflareGraphQLErrors {
    const val CODE = "CLOUDFLARE_CHALLENGE"

    fun find(exception: Throwable): CloudflareChallengeRequiredException? =
        generateSequence(exception) { it.cause.takeIf { cause -> cause !== it } }
            .take(16)
            .filterIsInstance<CloudflareChallengeRequiredException>()
            .firstOrNull()

    /** Returns a GraphQL error for a Cloudflare challenge, or null for any other exception. */
    fun map(
        exception: Throwable,
        path: ResultPath?,
        sourceLocation: SourceLocation?,
    ): GraphQLError? {
        val challenge = find(exception) ?: return null
        return GraphqlErrorBuilder
            .newError()
            .message(challenge.message ?: "$CLOUDFLARE_CHALLENGE_MARKER url=${challenge.url}")
            .apply {
                if (path != null) path(path)
                if (sourceLocation != null) location(sourceLocation)
            }.extensions(
                mapOf(
                    "code" to CODE,
                    "url" to challenge.url,
                    "host" to challenge.host,
                ),
            ).build()
    }
}
