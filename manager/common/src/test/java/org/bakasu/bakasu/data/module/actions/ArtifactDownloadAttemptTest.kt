package org.bakasu.bakasu.data.module.actions

import java.net.SocketTimeoutException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.bakasu.bakasu.R
import org.bakasu.bakasu.domain.model.ActionsFailure
import org.bakasu.bakasu.domain.model.ActionsMessage
import org.junit.Test

class ArtifactDownloadAttemptTest {
    private fun http(code: Int) = ActionsMessage(R.string.actions_http_status, listOf(code))
    private fun from(host: String, code: Int) = ActionsMessage(R.string.actions_download_from, listOf(host, http(code)))

    @Test
    fun nightly410RevalidatesAndRetries() = runBlocking {
        val attempt = ArtifactDownloadAttempt()
        var downloads = 0
        var revalidations = 0
        var cleanups = 0
        val result = attempt.run(
            download = {
                attempt.usedNightly = true
                if (++downloads == 1) throw HttpError(410, "nightly.link")
                "downloaded"
            },
            revalidate = {
                revalidations++
                true
            },
            beforeRetry = { cleanups++ },
        )
        check(result == "downloaded")
        check(downloads == 2 && revalidations == 1 && cleanups == 1)
    }

    @Test
    fun direct410DoesNotRetry() = runBlocking {
        val attempt = ArtifactDownloadAttempt()
        val error = runCatching {
            attempt.run<Unit>(
                download = { throw HttpError(410, "GitHub") },
                revalidate = { error("Unexpected revalidation") },
                beforeRetry = { error("Unexpected retry") },
            )
        }.exceptionOrNull()
        check((error as? ActionsFailure)?.reason == ActionsMessage(R.string.actions_try_another, listOf(from("GitHub", 410))))
    }

    @Test
    fun repeatedNightlyFailureReportsActualStatusAndTokenOption() = runBlocking {
        for (code in listOf(404, 410)) {
            val attempt = ArtifactDownloadAttempt()
            var downloads = 0
            val error = runCatching {
                attempt.run<Unit>(
                    download = {
                        attempt.usedNightly = true
                        downloads++
                        throw HttpError(code, "nightly.link")
                    },
                    revalidate = { true },
                    beforeRetry = {},
                )
            }.exceptionOrNull()
            check(downloads == 2)
            check((error as? ActionsFailure)?.reason == ActionsMessage(R.string.actions_try_direct, listOf(from("nightly.link", code))))
        }
    }

    @Test
    fun authenticatedFallbackReportsBothFailures() = runBlocking {
        for (prior in listOf(HttpError(403, "GitHub"), RateLimited(RateKind.PRIMARY, Instant.EPOCH))) {
            val attempt = ArtifactDownloadAttempt()
            val error = runCatching {
                attempt.run<Unit>(
                    download = {
                        attempt.githubFailure = prior
                        attempt.usedNightly = true
                        throw HttpError(404, "nightly.link")
                    },
                    revalidate = { true },
                    beforeRetry = {},
                )
            }.exceptionOrNull()
            check((error as? ActionsFailure)?.reason == ActionsMessage(R.string.actions_download_both, listOf(artifactDownloadReason(prior), http(404))))
            check(checkNotNull(error).suppressedExceptions.contains(prior))
        }
    }

    @Test
    fun networkFailurePreservesPriorFailureWithoutExposingUrl() = runBlocking {
        for (retry in listOf(false, true)) {
            val attempt = ArtifactDownloadAttempt()
            val prior = HttpError(403, "GitHub")
            var downloads = 0
            val error = runCatching {
                attempt.run<Unit>(
                    download = {
                        attempt.githubFailure = prior
                        attempt.usedNightly = true
                        if (++downloads == 1 && retry) throw HttpError(404, "nightly.link")
                        throw SocketTimeoutException("https://example.com/?signature=secret")
                    },
                    revalidate = { true },
                    beforeRetry = {},
                )
            }.exceptionOrNull()
            check(downloads == if (retry) 2 else 1)
            check((error as? ActionsFailure)?.reason == ActionsMessage(R.string.actions_download_both, listOf(http(403), ActionsMessage(R.string.actions_timeout))))
            check(checkNotNull(error).suppressedExceptions.contains(prior))
        }
    }

    @Test
    fun cancellationIsNotConvertedToDownloadFailure() = runBlocking {
        val attempt = ArtifactDownloadAttempt()
        val error = runCatching {
            attempt.run<Unit>(
                download = {
                    attempt.githubFailure = HttpError(403, "GitHub")
                    attempt.usedNightly = true
                    throw CancellationException("Canceled")
                },
                revalidate = { error("Unexpected revalidation") },
                beforeRetry = { error("Unexpected retry") },
            )
        }.exceptionOrNull()
        check(error is CancellationException)
    }

    @Test
    fun revalidationNetworkFailurePreservesOriginalFailure() = runBlocking {
        val attempt = ArtifactDownloadAttempt()
        val error = runCatching {
            attempt.run<Unit>(
                download = {
                    attempt.usedNightly = true
                    throw HttpError(404, "nightly.link")
                },
                revalidate = { throw IllegalStateException("Metadata request failed", SocketTimeoutException()) },
                beforeRetry = { error("Unexpected retry") },
            )
        }.exceptionOrNull()
        check((error as? ActionsFailure)?.reason == ActionsMessage(R.string.actions_recheck_failed, listOf(from("nightly.link", 404), ActionsMessage(R.string.actions_timeout))))
    }

    @Test
    fun unconfirmedArtifactDoesNotRetry() = runBlocking {
        val attempt = ArtifactDownloadAttempt()
        val error = runCatching {
            attempt.run<Unit>(
                download = {
                    attempt.usedNightly = true
                    throw HttpError(410, "nightly.link")
                },
                revalidate = { false },
                beforeRetry = { error("Unexpected retry") },
            )
        }.exceptionOrNull()
        check((error as? ActionsFailure)?.reason == ActionsMessage(R.string.actions_unconfirmed, listOf(from("nightly.link", 410))))
    }

    @Test
    fun revalidationRateLimitPreservesBothFailures() = runBlocking {
        val attempt = ArtifactDownloadAttempt()
        val error = runCatching {
            attempt.run<Unit>(
                download = {
                    attempt.githubFailure = HttpError(403, "GitHub")
                    attempt.usedNightly = true
                    throw HttpError(410, "nightly.link")
                },
                revalidate = { throw RateLimited(RateKind.PRIMARY, Instant.EPOCH) },
                beforeRetry = { error("Unexpected retry") },
            )
        }.exceptionOrNull()
        check(
            (error as? ActionsFailure)?.reason == ActionsMessage(
                R.string.actions_recheck_failed,
                listOf(
                    ActionsMessage(R.string.actions_download_both, listOf(http(403), http(410))),
                    ActionsMessage(R.string.actions_rate_primary, listOf(Instant.EPOCH.toString())),
                ),
            ),
        )
    }
}
