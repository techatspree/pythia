package io.pythia.rest

import io.pythia.auth.CurrentUserProvider
import io.pythia.rest.dto.ApplicationVersionDto
import io.pythia.rest.dto.EffortDriverDto
import io.pythia.rest.dto.SystemSettingsDto
import io.pythia.rest.dto.SystemSettingsHoursPerDayDto
import io.pythia.rest.dto.SystemSettingsMcpDto
import io.pythia.rest.dto.SystemSettingsUpdateDto
import io.pythia.service.SystemSettingsService
import io.quarkus.logging.Log
import io.quarkus.security.Authenticated
import jakarta.annotation.security.PermitAll
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.enums.SchemaType
import org.eclipse.microprofile.openapi.annotations.media.Content
import org.eclipse.microprofile.openapi.annotations.media.Schema
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse
import org.eclipse.microprofile.openapi.annotations.security.SecurityRequirements
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import org.jboss.resteasy.reactive.RestForm
import org.jboss.resteasy.reactive.multipart.FileUpload

// Per-installation system settings (task-146): the operating organisation's
// display name, its standard effort drivers, and an optional stylesheet that
// overrides the built-in brand styling.
//
// The two READS are @PermitAll on purpose: the auth gate renders the brand
// lockup with the login dialog BEFORE any account exists, so role-gating them
// would leave the login screen unbranded. They expose only public branding.
// Every WRITE is ADMIN — an uploaded stylesheet can overlay or spoof UI, so
// these must never be widened to ESTIMATOR.
//
// The running version (task-227) is NOT one of the public reads: it is not
// branding, and version information is deliberately not published to
// anonymous visitors. Any signed-in user may read it.
@ApplicationScoped
@Path("/api/system")
@Tag(name = "System", description = "Per-installation settings: name, standard effort drivers, custom CSS")
// TooManyFunctions: one method per endpoint is the shape of a JAX-RS resource;
// each setting with its own endpoint (hours-per-day, mcp) adds one (task-218).
@Suppress("TooManyFunctions")
class SystemSettingsResource(
    private val systemSettingsService: SystemSettingsService,
    private val currentUserProvider: CurrentUserProvider,
    @param:ConfigProperty(name = "quarkus.application.version", defaultValue = "unversioned")
    private val applicationVersion: String
) {

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    @PermitAll
    @SecurityRequirements
    @Operation(summary = "Read the installation's settings (unauthenticated: the login screen needs them)")
    @APIResponse(
        responseCode = "200",
        content = [Content(schema = Schema(implementation = SystemSettingsDto::class))]
    )
    fun getSystemSettings(): Response = Response.ok(toDto()).build()

    @PUT
    @Consumes(MediaType.APPLICATION_JSON)
    @RolesAllowed("ADMIN")
    @Operation(summary = "Admin: set the installation's display name")
    @APIResponse(responseCode = "204", description = "Stored")
    @APIResponse(responseCode = "403", description = "Not an administrator")
    fun updateSystemSettings(body: SystemSettingsUpdateDto): Response {
        Log.info("System settings updated by ${currentUserProvider.get().subjectId}")
        systemSettingsService.updateDisplayName(body.displayName)
        return Response.noContent().build()
    }

    @GET
    @Path("/css")
    @Produces("text/css")
    @PermitAll
    @SecurityRequirements
    @Operation(summary = "The installation's custom stylesheet, if any")
    @APIResponse(responseCode = "200", description = "The stylesheet")
    @APIResponse(responseCode = "404", description = "No custom stylesheet is configured")
    fun getSystemCss(): Response {
        val css = systemSettingsService.settings().customCss
            ?: return Response.status(Response.Status.NOT_FOUND).build()
        // The browser pulls this in as an ordinary <link> stylesheet, so without
        // no-cache an admin's change would not show up until a hard reload.
        return Response.ok(css)
            .header("Cache-Control", "no-cache")
            .build()
    }

    @PUT
    @Path("/css")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @RolesAllowed("ADMIN")
    @Operation(summary = "Admin: upload a stylesheet that overrides the standard GUI styling")
    @APIResponse(responseCode = "204", description = "Stored")
    @APIResponse(responseCode = "400", description = "The upload is empty or larger than 256 KB")
    @APIResponse(responseCode = "403", description = "Not an administrator")
    fun uploadSystemCss(@RestForm("file") file: FileUpload): Response {
        Log.info("Custom CSS uploaded by ${currentUserProvider.get().subjectId}")
        systemSettingsService.storeCss(file.fileName(), file.uploadedFile().toFile().readText(Charsets.UTF_8))
        return Response.noContent().build()
    }

    @DELETE
    @Path("/css")
    @RolesAllowed("ADMIN")
    @Operation(summary = "Admin: remove the custom stylesheet")
    @APIResponse(responseCode = "204", description = "Removed")
    @APIResponse(responseCode = "403", description = "Not an administrator")
    fun deleteSystemCss(): Response {
        Log.info("Custom CSS removed by ${currentUserProvider.get().subjectId}")
        systemSettingsService.clearCss()
        return Response.noContent().build()
    }

    @GET
    @Path("/effort-drivers")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("VIEWER")
    @Operation(summary = "The installation's standard effort drivers")
    @APIResponse(
        responseCode = "200",
        content = [Content(schema = Schema(implementation = EffortDriverDto::class, type = SchemaType.ARRAY))]
    )
    fun getSystemEffortDrivers(): Response = Response.ok(driverDtos()).build()

    @PUT
    @Path("/effort-drivers")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("ADMIN")
    @Operation(summary = "Admin: replace the standard effort drivers wholesale")
    @APIResponse(
        responseCode = "200",
        content = [Content(schema = Schema(implementation = EffortDriverDto::class, type = SchemaType.ARRAY))]
    )
    @APIResponse(responseCode = "403", description = "Not an administrator")
    fun replaceSystemEffortDrivers(body: List<EffortDriverDto>): Response {
        Log.info("Standard effort drivers replaced by ${currentUserProvider.get().subjectId} (n=${body.size})")
        systemSettingsService.replaceStandardDrivers(body)
        return Response.ok(driverDtos()).build()
    }

    @PUT
    @Path("/hours-per-day")
    @Consumes(MediaType.APPLICATION_JSON)
    @RolesAllowed("ADMIN")
    @Operation(summary = "Admin: set the hours of a working day (converts accompanying work's hours to person-days)")
    @APIResponse(responseCode = "204", description = "Stored")
    @APIResponse(responseCode = "400", description = "Not greater than 0 and at most 24")
    @APIResponse(responseCode = "403", description = "Not an administrator")
    fun updateHoursPerDay(body: SystemSettingsHoursPerDayDto): Response {
        Log.info("Hours per working day set to ${body.hoursPerDay} by ${currentUserProvider.get().subjectId}")
        systemSettingsService.updateHoursPerDay(body.hoursPerDay)
        return Response.noContent().build()
    }

    @PUT
    @Path("/mcp")
    @Consumes(MediaType.APPLICATION_JSON)
    @RolesAllowed("ADMIN")
    @Operation(summary = "Admin: switch the read-only MCP interface on or off")
    @APIResponse(responseCode = "204", description = "Stored")
    @APIResponse(responseCode = "401", description = "Not authenticated")
    @APIResponse(responseCode = "403", description = "Not an administrator")
    fun updateMcpEnabled(body: SystemSettingsMcpDto): Response {
        val state = if (body.enabled) "enabled" else "disabled"
        Log.info("MCP interface $state by ${currentUserProvider.get().subjectId}")
        systemSettingsService.updateMcpEnabled(body.enabled)
        return Response.noContent().build()
    }

    @GET
    @Path("/version")
    @Produces(MediaType.APPLICATION_JSON)
    @Authenticated
    @Operation(summary = "The running application's version (signed-in users)")
    @APIResponse(
        responseCode = "200",
        content = [Content(schema = Schema(implementation = ApplicationVersionDto::class))]
    )
    @APIResponse(responseCode = "401", description = "Not signed in")
    fun getApplicationVersion(): ApplicationVersionDto {
        Log.debug("Application version requested: $applicationVersion")
        return ApplicationVersionDto(applicationVersion)
    }

    private fun toDto(): SystemSettingsDto {
        val s = systemSettingsService.settings()
        return SystemSettingsDto(
            displayName = s.displayName,
            hasCustomCss = s.customCss != null,
            customCssFilename = s.customCssFilename,
            customCssUpdatedAt = s.customCssUpdatedAt?.toString(),
            hoursPerDay = s.hoursPerDay,
            mcpEnabled = s.mcpEnabled
        )
    }

    private fun driverDtos(): List<EffortDriverDto> =
        systemSettingsService.standardDrivers().map {
            EffortDriverDto(id = it.id, description = it.description, factor = it.factor, comment = it.comment)
        }
}
