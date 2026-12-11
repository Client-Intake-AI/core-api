package com.clientintake.coreapi.health

import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.ErrorResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.serde.annotation.Serdeable
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import java.util.Properties
import javax.sql.DataSource

@Serdeable
data class HealthResponse(
    @field:Schema(type = "string", allowableValues = ["ok"])
    val status: String,
    val version: String,
)

@Serdeable
data class ReadyResponse(
    @field:Schema(type = "string", allowableValues = ["ready"])
    val status: String,
)

@Controller
@Tag(name = "health")
class HealthController(
    private val dataSource: DataSource,
) {
    private val version: String =
        Properties()
            .apply { HealthController::class.java.getResourceAsStream("/build-info.properties")!!.use { load(it) } }
            .getProperty("version")

    @Get("/health")
    @Operation(summary = "Liveness: the process is up. Reports the service version.")
    fun health() = HealthResponse(status = "ok", version = version)

    @Get("/ready")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(summary = "Readiness: 200 only when the database is reachable.")
    @ApiResponse(responseCode = "200", description = "Ready")
    @ApiResponse(
        responseCode = "503",
        description = "Database not reachable",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    fun ready(): ReadyResponse {
        val reachable = runCatching { dataSource.connection.use { it.isValid(2) } }.getOrDefault(false)
        if (!reachable) throw ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NOT_READY", "Database is not reachable")
        return ReadyResponse(status = "ready")
    }
}
