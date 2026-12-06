package com.clientintake.coreapi

import com.clientintake.coreapi.config.API_REQUIRED_ENV
import com.clientintake.coreapi.config.exitIfEnvMissing
import io.micronaut.runtime.Micronaut
import io.swagger.v3.oas.annotations.OpenAPIDefinition
import io.swagger.v3.oas.annotations.info.Info

@OpenAPIDefinition(info = Info(title = "core-api", version = "\${api.version}"))
object Api

fun main(args: Array<String>) {
    exitIfEnvMissing(API_REQUIRED_ENV)
    Micronaut.run(*args)
}
