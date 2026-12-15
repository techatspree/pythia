package io.pythia.rest.dto

/**
 * Body of `GET /api/system/version` (task-227): the running application's
 * version, which is `version=` in the root `gradle.properties`, handed to the
 * backend by the Quarkus Gradle plugin as `quarkus.application.version`.
 */
data class ApplicationVersionDto(val version: String)
