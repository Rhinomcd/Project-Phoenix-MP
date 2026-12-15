package com.devil.phoenixproject.data.integration.fitnesshub

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class FitnessHubFailure(val message: String) {
    REJECTED("Hub rejected the token"),
    UNREACHABLE("Hub unreachable (is Tailscale on?)"),
    SERVER("Hub returned an error"),
    RECORDING("Some sets could not be sent. Will retry."),
}

class FitnessHubException(val failure: FitnessHubFailure) : Exception(failure.message)

class FitnessHubClient(httpClientEngine: HttpClientEngine? = null) {
    private val http: HttpClient

    init {
        val configure: HttpClientConfig<*>.() -> Unit = {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 30_000
                requestTimeoutMillis = 60_000
            }
        }
        http = if (httpClientEngine == null) HttpClient(configure) else HttpClient(httpClientEngine, configure)
    }

    @Serializable
    private data class ManifestReply(val missingTelemetry: List<String>)

    @Serializable
    private data class Receipt(val received: String)

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun importWorkouts(config: FitnessHubConfig, csv: String, force: Boolean): List<String> {
        val body = post(config, ContentType.Text.CSV, csv, force)
        return json.decodeFromString<ManifestReply>(body).missingTelemetry
    }

    suspend fun importRecording(config: FitnessHubConfig, sessionId: String, recording: String) {
        val body = post(config, ContentType.Application.Json, recording)
        check(json.decodeFromString<Receipt>(body).received == sessionId)
    }

    private suspend fun post(config: FitnessHubConfig, type: ContentType, body: String, force: Boolean = false): String {
        val response = try {
            http.post("${config.baseUrl}/api/import/workouts") {
                parameter("source", "phoenix")
                parameter("unit", "lb")
                if (force) parameter("resend", "1")
                header("Authorization", "Bearer ${config.token}")
                contentType(type)
                setBody(body)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw FitnessHubException(FitnessHubFailure.UNREACHABLE)
        }
        val status = response.status
        if (status.isSuccess()) return response.bodyAsText()
        throw FitnessHubException(
            when (status.value) {
                401, 403 -> FitnessHubFailure.REJECTED
                400, 413 -> FitnessHubFailure.RECORDING
                else -> FitnessHubFailure.SERVER
            },
        )
    }

    fun close() = http.close()
}
