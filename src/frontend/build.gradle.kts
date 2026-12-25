import com.github.gradle.node.npm.task.NpmTask
import com.github.gradle.node.task.NodeTask
import com.google.cloud.tools.jib.api.Containerizer
import com.google.cloud.tools.jib.api.DockerDaemonImage
import com.google.cloud.tools.jib.api.ImageReference
import com.google.cloud.tools.jib.api.Jib
import com.google.cloud.tools.jib.api.LogEvent
import com.google.cloud.tools.jib.api.RegistryImage
import com.google.cloud.tools.jib.api.buildplan.AbsoluteUnixPath
import com.google.cloud.tools.jib.api.buildplan.FileEntriesLayer
import com.google.cloud.tools.jib.api.buildplan.Platform
import com.google.cloud.tools.jib.api.buildplan.Port
import com.google.cloud.tools.jib.frontend.CredentialRetrieverFactory
import java.nio.file.Files

// jib-core assembles the frontend image in-process, like Quarkus/Jib does for the
// backend: no Docker daemon to build or push (task-195). Maven Central only.
buildscript {
    repositories { mavenCentral() }
    dependencies { classpath("com.google.cloud.tools:jib-core:0.28.2") }
}

plugins {
    base
    id("com.github.node-gradle.node")
}

node {
    // The build's one Node.js version, shared with Kotlin/JS (gradle.properties).
    version.set(providers.gradleProperty("nodeVersion"))
    npmVersion.set("10.9.2")
    download.set(true)
    nodeProjectDir.set(layout.projectDirectory)
    // CI installs EXACTLY the lockfile (task-195). The image used to be built by
    // the Dockerfile's `npm ci`, which guaranteed that; `npm install` may resolve
    // differently and rewrite package-lock.json. `CI` is set by GitHub Actions and
    // GitLab CI alike, the same signal `openApiGate` uses. Local work keeps
    // `install`.
    npmInstallCommand.set(if (providers.environmentVariable("CI").isPresent) "ci" else "install")
}

// Consume the :domain project's packaged TypeScript library (the KMP/JS
// output + .d.ts), replacing the former Maven `zip:typescript` artifact.
val domainTypescript = configurations.create("domainTypescript") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

// Consume the backend's generated OpenAPI document (task-114) so the committed
// copy — and the typed client generated from it — can never drift from the
// actual REST contract.
val backendOpenapi = configurations.create("backendOpenapi") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    domainTypescript(project(mapOf("path" to ":domain", "configuration" to "typescriptDist")))
    backendOpenapi(
        project(mapOf("path" to ":backend:implementation", "configuration" to "openapiSchema"))
    )
}

// Unpack the domain TypeScript zip into src/lib/domain so the SvelteKit app
// can import it (adapter.ts). Lazy `from` keeps the dependency on
// :domain:packageTypescript via the resolved configuration.
val unpackDomainTypescript = tasks.register<Sync>("unpackDomainTypescript") {
    from(domainTypescript.elements.map { locs -> locs.map { zipTree(it.asFile) } })
    into(layout.projectDirectory.dir("src/lib/domain"))
}

tasks.npmInstall {
    args.set(listOf("--legacy-peer-deps"))
}

// Refresh the committed OpenAPI document from the backend build. Deliberately a
// `Copy`, NOT a `Sync`: `src/lib/api` also holds hand-written `fetch.ts` /
// `types.ts` and the generated `schema.d.ts`, all of which a `Sync` would delete.
val syncBackendOpenapi = tasks.register<Copy>("syncBackendOpenapi") {
    description = "Copies the backend-generated OpenAPI document into src/lib/api."
    from(backendOpenapi.elements.map { locs -> locs.map { it.asFile } })
    into(layout.projectDirectory.dir("src/lib/api"))
    rename { "openapi.json" }
}

// `gen:api` regenerates schema.d.ts FROM the committed openapi.json, so it must
// run after the sync. This couples :frontend:check to the backend's
// quarkusBuild, which is accepted: it gives correct ordering for free, and when
// the backend is unchanged quarkusBuild is UP-TO-DATE and costs ~nothing.
val genApi = tasks.register<NpmTask>("genApi") {
    dependsOn(tasks.npmInstall, syncBackendOpenapi)
    args.set(listOf("run", "gen:api"))
}

val npmBuild = tasks.register<NpmTask>("npmBuild") {
    dependsOn(tasks.npmInstall, unpackDomainTypescript, genApi)
    args.set(listOf("run", "build"))
    // rollup-plugin-sbom (vite.config.ts) writes its SBOM into the build output,
    // and SvelteKit copies it into build/cyclonedx/: the directory the image is
    // made from, so nginx would serve every dependency version publicly. Remove it
    // in the SAME task, so build/ is never observable with it (task-206). The
    // SBOM's source is the client copy under .svelte-kit/output/client/.
    val bundledSbom = layout.projectDirectory.dir("build/cyclonedx").asFile
    doLast { bundledSbom.deleteRecursively() }
}

val npmCheck = tasks.register<NpmTask>("npmCheck") {
    dependsOn(tasks.npmInstall, unpackDomainTypescript, genApi)
    args.set(listOf("run", "check"))
}

// Static analysis: ESLint over ts/svelte/html. `lint:report` always exits 0,
// so the report alone never fails the build. `lintSrc` and `lintE2e` below run
// ESLint again over `src/` and `e2e/` and DO fail it.
val npmLintReport = tasks.register<NpmTask>("npmLintReport") {
    dependsOn(tasks.npmInstall)
    args.set(listOf("run", "lint:report"))
}

// Consolidate detekt (Kotlin) + ESLint (frontend) reports into one HTML plus a
// merged SARIF, via a dependency-free Node script run through the managed Node.
val sarifHtmlReport = tasks.register<NodeTask>("sarifHtmlReport") {
    dependsOn(":domain:detekt", ":backend:implementation:detekt", npmLintReport)
    script.set(rootProject.file("scripts/sarif-to-html.mjs"))
    val outDir = rootProject.layout.buildDirectory.dir("reports/static-analysis")
    args.set(
        listOf(
            "--out", outDir.get().file("static-analysis.html").asFile.absolutePath,
            "--sarif", outDir.get().file("static-analysis.sarif").asFile.absolutePath,
            "--detekt", rootProject.file("src/domain/build/reports/detekt/detekt.sarif").absolutePath,
            "--detekt", rootProject.file("src/backend/implementation/build/reports/detekt/detekt.sarif").absolutePath,
            "--eslint", rootProject.file("src/frontend/reports/eslint.json").absolutePath
        )
    )
}

tasks.named("assemble") {
    dependsOn(npmBuild)
}

// Drift gate (task-114): fail when the committed OpenAPI client differs from
// what the backend just produced. Compares against HEAD, not the index — a bare
// `git diff` would be satisfied by `git add`-ing a stale schema.
val verifyOpenApiSchemaCommitted = tasks.register<Exec>("verifyOpenApiSchemaCommitted") {
    group = "verification"
    description = "Fails if the committed OpenAPI client has drifted from the backend contract."
    dependsOn(genApi)
    workingDir = rootProject.projectDir
    commandLine = listOf(
        "git", "diff", "--exit-code", "--stat", "HEAD", "--",
        "src/frontend/src/lib/api/openapi.json",
        "src/frontend/src/lib/api/schema.d.ts"
    )
    // Skip where there is no git working tree (e.g. a source-tarball build).
    // Must be `onlyIf`: disabling inside `doFirst` would be too late.
    onlyIf { rootProject.file(".git").exists() }
    doFirst {
        logger.lifecycle(
            "Verifying the committed OpenAPI client is in sync with the backend; " +
                "on failure run `./gradlew build` and commit " +
                "src/lib/api/openapi.json + src/lib/api/schema.d.ts."
        )
    }
}

// OPT-IN only. Wiring this into `check` unconditionally would deadlock ordinary
// development: any change to a REST DTO regenerates the two files, so the build
// would fail until they were committed — while the task workflow requires a
// green build BEFORE the commit. CI builds an already-committed tree, so there
// the gate is exactly the right check.
val openApiGate = providers.environmentVariable("CI").isPresent ||
    providers.gradleProperty("openApiGate").isPresent

// Design-token gate (task-149). Deliberately UNLIKE npmLintReport/detekt, which
// are informational and always exit 0: this one FAILS the build on an arbitrary
// colour value (`bg-[#abc]`), because a token rule that only warns decays. It is
// enforceable only because task-149 first brought the count to zero. The script
// resolves its own scan root, so it behaves identically under Gradle's cwd and
// a manual run from the repo root.
// Pythia's ONE application SBOM, build/sbom/pythia.cdx.json (task-206): the
// backend part trimmed to the jars Quarkus packages, the frontend part from the
// SPA bundle plus the Kotlin/JS code compiled into domain.mjs. See
// scripts/sbom-finalize.mjs. Run on the managed Node like the other scripts.
val finalizeSbom = tasks.register<NodeTask>("finalizeSbom") {
    description = "Assembles build/sbom/pythia.cdx.json from the raw CycloneDX outputs."
    dependsOn(
        ":backend:implementation:cyclonedxDirectBom",
        ":backend:implementation:quarkusBuild",
        ":domain:cyclonedxDirectBom",
        // The klibs' own licence files, for the copyright holders (task-210).
        ":domain:writeJsRuntimeJarList",
        npmBuild
    )
    script.set(rootProject.file("scripts/sbom-finalize.mjs"))
    val backendDir = project(":backend:implementation").layout.buildDirectory
    val domainDir = project(":domain").layout.buildDirectory
    args.set(
        listOf(
            "--backend", backendDir.file("reports/cyclonedx-direct/bom.json").get().asFile.path,
            "--lib-dir", backendDir.dir("quarkus-app/lib").get().asFile.path,
            "--frontend", file(".svelte-kit/output/client/cyclonedx/bom.json").path,
            "--domain", domainDir.file("reports/cyclonedx-direct/bom.json").get().asFile.path,
            "--version", project.version.toString(),
            "--out", rootProject.layout.buildDirectory.file("sbom/pythia.cdx.json").get().asFile.path,
            // Where each component's own licence and notice files are, for its
            // `copyright` (task-210); the backend jars come from --lib-dir.
            "--node-modules", file("node_modules").path,
            "--klib-list", domainDir.file("third-party/js-runtime-jars.txt").get().asFile.path
        )
    )
    // Reads build outputs of three projects; cheap, so always rerun rather than
    // declare every input.
    outputs.upToDateWhen { false }
}

// Unit tests of the finalize step, part of :frontend:check.
val testSbomFinalize = tasks.register<NodeTask>("testSbomFinalize") {
    description = "Runs the node --test suite of scripts/sbom-finalize.mjs."
    dependsOn(tasks.npmInstall)
    options.set(listOf("--test"))
    script.set(rootProject.file("scripts/sbom-finalize.test.mjs"))
    outputs.upToDateWhen { false }
}

// Each image carries its own part of the SBOM in /licenses/pythia/ (task-219),
// cut by scripts/sbom-part.mjs. Both cuts run HERE, on the build's pinned Node,
// the backend's included: :backend:implementation has no Node of its own, and a
// system `node` would bypass the pin. Like finalizeSbom, cheap and always rerun.
fun registerSbomPart(name: String, part: String, out: Provider<RegularFile>) =
    tasks.register<NodeTask>(name) {
        description = "Cuts the $part part out of build/sbom/pythia.cdx.json (task-219)."
        dependsOn(finalizeSbom)
        script.set(rootProject.file("scripts/sbom-part.mjs"))
        args.set(
            listOf(
                "--sbom", rootProject.layout.buildDirectory.file("sbom/pythia.cdx.json").get().asFile.path,
                "--part", part,
                "--out", out.get().asFile.path
            )
        )
        outputs.upToDateWhen { false }
    }

// Into the BACKEND's build dir; :backend:implementation:stageImageLicenses picks it up.
registerSbomPart(
    "writeBackendImageSbomPart", "pythia-backend",
    project(":backend:implementation").layout.buildDirectory.file("image-licenses/sbom.cdx.json")
)
// ROOT build/, not this project's: that is the SPA the image is made from.
val writeImageSbomPart = registerSbomPart(
    "writeImageSbomPart", "pythia-frontend",
    rootProject.layout.buildDirectory.file("frontend-image/sbom.cdx.json")
)

// Each image's /licenses/pythia/THIRD-PARTY-LICENSES.txt (task-208): every
// shipped component, grouped by licence, with the licence texts and the
// packages' own licence and notice files. scripts/generate-third-party-licenses.mjs
// runs HERE for both parts, on the build's pinned Node, like registerSbomPart.
// Written under the ROOT build dir, never this project's SPA build/.
val thirdPartyLicensesDir = rootProject.layout.buildDirectory.dir("third-party-licenses")
fun registerThirdPartyLicenses(name: String, part: String, configure: NodeTask.(MutableList<String>) -> Unit) =
    tasks.register<NodeTask>(name) {
        description = "Generates THIRD-PARTY-LICENSES.txt for the $part part (task-208)."
        dependsOn(finalizeSbom)
        script.set(rootProject.file("scripts/generate-third-party-licenses.mjs"))
        inputs.dir(rootProject.file("compliance/license-texts"))
        inputs.file(rootProject.file("compliance/oss-policy.json"))
        val extra = mutableListOf<String>()
        configure(extra)
        args.set(
            listOf(
                "--sbom", rootProject.layout.buildDirectory.file("sbom/pythia.cdx.json").get().asFile.path,
                "--part", part,
                "--first-party-group", "io.pythia",
                "--license-texts", rootProject.file("compliance/license-texts").path,
                "--policy", rootProject.file("compliance/oss-policy.json").path,
                "--out", thirdPartyLicensesDir.get().file("$part/THIRD-PARTY-LICENSES.txt").asFile.path
            ) + extra
        )
        // Reads other projects' outputs; cheap, so always rerun like finalizeSbom.
        outputs.upToDateWhen { false }
    }

val generateThirdPartyLicenses = registerThirdPartyLicenses("generateThirdPartyLicenses", "pythia-frontend") { extra ->
    // The Kotlin/JS libraries compiled into the SPA; :domain resolves them itself.
    dependsOn(":domain:writeJsRuntimeJarList")
    val jarList = project(":domain").layout.buildDirectory.file("third-party/js-runtime-jars.txt").get().asFile
    extra += listOf("--node-modules", file("node_modules").path, "--jars", jarList.path)
}

// For the BACKEND image; :backend:implementation:stageImageLicenses picks it up.
registerThirdPartyLicenses("generateBackendThirdPartyLicenses", "pythia-backend") { extra ->
    val libDir = project(":backend:implementation").layout.buildDirectory.dir("quarkus-app/lib").get().asFile
    val jarList = thirdPartyLicensesDir.get().file("backend-jars.txt").asFile
    extra += listOf("--jars", jarList.path)
    // finalizeSbom already depends on quarkusBuild, which writes these jars.
    doFirst {
        jarList.parentFile.mkdirs()
        val jars = libDir.walkTopDown().filter { it.isFile && it.name.endsWith(".jar") }.map { it.absolutePath }.sorted()
        jarList.writeText(jars.joinToString("\n", postfix = "\n"))
    }
}

// The frontend image's /licenses/pythia/ (task-219), staged under the ROOT build
// dir next to jib-image.digest and added by imageBuild as its own layer.
val frontendImageLicensesDir = rootProject.layout.buildDirectory.dir("frontend-image/licenses")
val stageImageLicenses = tasks.register<Sync>("stageImageLicenses") {
    description = "Stages /licenses/pythia/ for the frontend image (task-219)."
    dependsOn(writeImageSbomPart, generateThirdPartyLicenses)
    from(rootProject.files("LICENSE", "NOTICE", "CONTRIBUTORS"))
    from(rootProject.layout.buildDirectory.file("frontend-image/sbom.cdx.json"))
    from(thirdPartyLicensesDir.map { it.file("pythia-frontend/THIRD-PARTY-LICENSES.txt") })
    into(frontendImageLicensesDir)
}

// The "Open-Source-Lizenzen" dialog (task-210). Two generated files the SPA
// serves next to index.html:
//   - third-party-notices.json, the dialog's component list, projected from the
//     SBOM by scripts/generate-oss-notices.mjs (no versions, by design);
//   - THIRD-PARTY-LICENSES.txt, the full licence texts of BOTH parts: task-208's
//     two generated files combined by scripts/combine-third-party-licenses.mjs.
// The persistent copies live in the ROOT build/oss-notices/, because every
// npmBuild empties this project's build/ (adapter-static); the dev server's
// `pythia-oss-notices-dev` plugin (vite.config.ts) serves them from there.
// Consequence, accepted as for imageBuild: through finalizeSbom, :frontend:build
// now builds the backend (:backend:implementation:quarkusBuild) first.
val ossNoticesDir = rootProject.layout.buildDirectory.dir("oss-notices")
val combineThirdPartyLicenses = tasks.register<NodeTask>("combineThirdPartyLicenses") {
    description = "Combines both parts' THIRD-PARTY-LICENSES.txt into the web copy (task-210)."
    dependsOn(generateThirdPartyLicenses, "generateBackendThirdPartyLicenses")
    script.set(rootProject.file("scripts/combine-third-party-licenses.mjs"))
    args.set(
        listOf(
            "--frontend", thirdPartyLicensesDir.get().file("pythia-frontend/THIRD-PARTY-LICENSES.txt").asFile.path,
            "--backend", thirdPartyLicensesDir.get().file("pythia-backend/THIRD-PARTY-LICENSES.txt").asFile.path,
            "--out", ossNoticesDir.get().file("THIRD-PARTY-LICENSES.txt").asFile.path
        )
    )
    // Reads other tasks' always-rerun outputs; cheap, so always rerun too.
    outputs.upToDateWhen { false }
}
val generateOssNotices = tasks.register<NodeTask>("generateOssNotices") {
    description = "Generates third-party-notices.json from the SBOM and puts both dialog files into the SPA (task-210)."
    dependsOn(finalizeSbom, combineThirdPartyLicenses)
    // finalizeSbom already runs after npmBuild; this states the reason the copy
    // below needs it: npmBuild empties the SPA directory.
    mustRunAfter(npmBuild)
    script.set(rootProject.file("scripts/generate-oss-notices.mjs"))
    val notices = ossNoticesDir.get().file("third-party-notices.json").asFile
    val licensesTxt = ossNoticesDir.get().file("THIRD-PARTY-LICENSES.txt").asFile
    val spaDir = layout.projectDirectory.dir("build").asFile
    args.set(
        listOf(
            "--sbom", rootProject.layout.buildDirectory.file("sbom/pythia.cdx.json").get().asFile.path,
            "--policy", rootProject.file("compliance/oss-policy.json").path,
            "--out", notices.path
        )
    )
    outputs.file(notices)
    // Must never be skipped: an up-to-date skip after npmBuild emptied build/
    // would leave the SPA without its copies.
    outputs.upToDateWhen { false }
    doLast {
        spaDir.mkdirs()
        notices.copyTo(spaDir.resolve("third-party-notices.json"), overwrite = true)
        licensesTxt.copyTo(spaDir.resolve("THIRD-PARTY-LICENSES.txt"), overwrite = true)
    }
}
tasks.named("assemble") {
    dependsOn(generateOssNotices)
}

// Every CycloneDX fixture under scripts/fixtures/ against the official 1.6
// schema (compliance/cyclonedx-schema/), part of :frontend:check. The scripts
// under test read only a few fields, so an invalid fixture would otherwise pass.
val testSbomSchema = tasks.register<NodeTask>("testSbomSchema") {
    description = "Validates the CycloneDX test fixtures against the CycloneDX 1.6 JSON schema."
    dependsOn(tasks.npmInstall)
    options.set(listOf("--test"))
    script.set(rootProject.file("scripts/sbom-schema.test.mjs"))
    outputs.upToDateWhen { false }
}

// Unit tests of the third-party licence generator, part of :frontend:check.
// Unit tests of the dialog's two generators (task-210), part of :frontend:check.
val testOssNotices = tasks.register<NodeTask>("testOssNotices") {
    description = "Runs the node --test suite of scripts/generate-oss-notices.mjs."
    dependsOn(tasks.npmInstall)
    options.set(listOf("--test"))
    script.set(rootProject.file("scripts/generate-oss-notices.test.mjs"))
    outputs.upToDateWhen { false }
}
val testCombineThirdPartyLicenses = tasks.register<NodeTask>("testCombineThirdPartyLicenses") {
    description = "Runs the node --test suite of scripts/combine-third-party-licenses.mjs."
    dependsOn(tasks.npmInstall)
    options.set(listOf("--test"))
    script.set(rootProject.file("scripts/combine-third-party-licenses.test.mjs"))
    outputs.upToDateWhen { false }
}

val testThirdPartyLicenses = tasks.register<NodeTask>("testThirdPartyLicenses") {
    description = "Runs the node --test suite of scripts/generate-third-party-licenses.mjs."
    dependsOn(tasks.npmInstall)
    options.set(listOf("--test"))
    script.set(rootProject.file("scripts/generate-third-party-licenses.test.mjs"))
    outputs.upToDateWhen { false }
}

// Unit tests of the part cut, part of :frontend:check.
val testSbomPart = tasks.register<NodeTask>("testSbomPart") {
    description = "Runs the node --test suite of scripts/sbom-part.mjs."
    dependsOn(tasks.npmInstall)
    options.set(listOf("--test"))
    script.set(rootProject.file("scripts/sbom-part.test.mjs"))
    outputs.upToDateWhen { false }
}

val checkDesignTokens = tasks.register<NodeTask>("checkDesignTokens") {
    dependsOn(tasks.npmInstall)
    script.set(file("scripts/check-design-tokens.mjs"))
    // Deliberately NO declared inputs/outputs: the scanned `src` tree also holds
    // generated output (`src/lib/api` from syncBackendOpenapi, `src/lib/domain`
    // from unpackDomainTypescript), so declaring it as an input makes Gradle
    // demand a dependency on every generator. The scan takes ~50 ms, so always
    // running it is cheaper than the coupling.
    outputs.upToDateWhen { false }
}

// e2e lint gate (task-191). Deliberately UNLIKE npmLintReport, which is
// informational and always exits 0: this one FAILS the build on any ESLint
// finding under `e2e/`, which is what makes the translated-label ban (task-189,
// task-191) actually enforced rather than a report entry nobody reads. It is
// enforceable because the e2e baseline is zero; `lintSrc` below does the same for
// `src/`. Every rule
// configured for `e2e/**` is gated, not only the ban — one config, one source
// of truth for the e2e rules.
val lintE2e = tasks.register<NpmTask>("lintE2e") {
    dependsOn(tasks.npmInstall)
    args.set(listOf("run", "lint:e2e"))
}

// App-source lint gate (task-226), the same policy for `src/`: any ESLint error
// FAILS the build. It is what enforces the untranslated-error-text ban.
val lintSrc = tasks.register<NpmTask>("lintSrc") {
    dependsOn(tasks.npmInstall)
    args.set(listOf("run", "lint:src"))
}

// OpenAPI lint gate (task-204). BLOCKING with a zero baseline, like lintE2e and
// checkDesignTokens: the drift gate proves the committed document equals what
// the backend generates, this proves what it generates is any good — every
// operation declares an operationId, its security and its 4xx responses.
// Redocly's `recommended-strict` (redocly-lint.yaml) makes every rule an error;
// accepted exceptions live, with their reasons, in .redocly.lint-ignore.yaml.
// It lints the SAME file the client is generated from, after the sync, so it
// never checks a stale copy. Telemetry and the update notice are off here as
// well as in the npm script, so the gate does not depend on that script.
val lintOpenApi = tasks.register<NpmTask>("lintOpenApi") {
    description = "Lints the generated OpenAPI document with Redocly (blocking)."
    dependsOn(tasks.npmInstall, syncBackendOpenapi)
    args.set(listOf("run", "lint:openapi"))
    environment.set(
        mapOf("REDOCLY_TELEMETRY" to "off", "REDOCLY_SUPPRESS_UPDATE_NOTICE" to "true")
    )
    inputs.file("src/lib/api/openapi.json")
    inputs.file("redocly-lint.yaml")
    inputs.file(".redocly.lint-ignore.yaml")
    inputs.file("package-lock.json")
    // Under the ROOT build/: src/frontend/build IS the SPA the image is made from,
    // so a marker there would ship (and `vite build` would wipe it).
    val marker = rootProject.layout.buildDirectory.file("lint-openapi/ok")
    outputs.file(marker)
    doLast { marker.get().asFile.writeText("ok\n") }
}

// Open-source compliance gate (task-207). BLOCKING, like checkDesignTokens: every
// third-party component in the application SBOM (task-206) must carry a license
// that compliance/oss-policy.json allows, or an exception there with a reason.
// It reads the SBOM `build` already produces, so it cannot disagree with it. It
// lives here only because the Node plugin does; it is not frontend-specific.
// Deliberately NOT part of the root `staticAnalysis`: through :sbom it needs the
// whole application built. docs/oss-compliance.md explains the policy.
val checkOssCompliance = tasks.register<NodeTask>("checkOssCompliance") {
    description = "Checks the application SBOM against compliance/oss-policy.json (blocking)."
    dependsOn(tasks.npmInstall, ":sbom")
    script.set(rootProject.file("scripts/check-oss-compliance.mjs"))
    inputs.file(rootProject.file("scripts/check-oss-compliance.mjs"))
    inputs.file(rootProject.file("compliance/oss-policy.json"))
    inputs.file(rootProject.layout.buildDirectory.file("sbom/pythia.cdx.json"))
    // ROOT build/, not src/frontend/build — that is the SPA, see lintOpenApi.
    val marker = rootProject.layout.buildDirectory.file("check-oss-compliance/ok")
    outputs.file(marker)
    doLast { marker.get().asFile.writeText("ok\n") }
}

// Unit tests of the compliance checker, part of :frontend:check.
val testOssCompliance = tasks.register<NodeTask>("testOssCompliance") {
    description = "Runs the node --test suite of scripts/check-oss-compliance.mjs."
    dependsOn(tasks.npmInstall)
    options.set(listOf("--test"))
    script.set(rootProject.file("scripts/check-oss-compliance.test.mjs"))
    outputs.upToDateWhen { false }
}

tasks.named("check") {
    dependsOn(
        npmCheck, npmLintReport, checkDesignTokens, lintSrc, lintE2e, lintOpenApi, testSbomFinalize,
        testOssNotices, testCombineThirdPartyLicenses,
        testSbomPart, testThirdPartyLicenses, testSbomSchema, testOssCompliance, checkOssCompliance
    )
    if (openApiGate) dependsOn(verifyOpenApiSchemaCommitted)
}

tasks.named<Delete>("clean") {
    delete(
        layout.projectDirectory.dir(".svelte-kit"),
        layout.projectDirectory.dir("build"),
        layout.projectDirectory.dir("src/lib/domain")
    )
}

// The frontend container image, built with jib-core (task-195): no Docker daemon,
// no second `npm run build` inside a container, a digest-pinned base, and a direct
// registry push. Named after `:backend:implementation:imageBuild`.
//
// The image takes no build-time configuration (task-162). VITE_* used to be
// inlined into the bundle, which made the IMAGE the configuration — a stage
// needed its own build and an image could not be promoted. The auth coordinates
// now arrive at runtime from /config.json, so one image serves every stage.

// Pinned by digest like the backend's Jib base (`quarkus.jib.base-jvm-image`): a
// tag floats, so the same commit could otherwise ship a different nginx. This is
// the multi-arch index of nginx 1.27.5-alpine; upgrading nginx is a deliberate
// edit of this line, never a side effect of rebuilding.
val frontendBaseImage =
    "nginx:1.27-alpine@sha256:65645c7bb6a0661892a8b03b89d0743208a18dd2f3f17a54ef4b76fb8e2f2a10"

// Targets come from Gradle properties without dots, so each can also be given as
// ORG_GRADLE_PROJECT_<name> — which keeps a password off the command line.
val frontendImagePush = providers.gradleProperty("frontendImagePush").map(String::toBoolean).orElse(false)
val frontendImageRegistry = providers.gradleProperty("frontendImageRegistry")
val frontendImageTag = providers.gradleProperty("frontendImageTag").orElse(project.version.toString())
val frontendImageUsername = providers.gradleProperty("frontendImageUsername")
val frontendImagePassword = providers.gradleProperty("frontendImagePassword")
// Optional OCI `org.opencontainers.image.source` label (task-199). Only the
// release `publish` job sets it, so GHCR links the package to the repository;
// every other build leaves the image exactly as before. Constant per
// repository, so it does not touch the build's independence of when and where
// it runs.
val frontendImageSourceUrl = providers.gradleProperty("frontendImageSourceUrl")

tasks.register("imageBuild") {
    group = "build"
    description = "Builds the frontend image with jib-core: into the local Docker daemon, " +
        "or straight to a registry with -PfrontendImagePush=true."
    dependsOn(npmBuild)
    // /licenses/pythia/ (task-219). Consequence, accepted: through finalizeSbom,
    // which needs :backend:implementation:quarkusBuild, building the frontend
    // image now builds the backend first. No cycle: no backend IMAGE is involved.
    dependsOn(stageImageLicenses)
    // The "Open-Source-Lizenzen" dialog's files in the SPA (task-210).
    dependsOn(generateOssNotices)
    val licensesDir = frontendImageLicensesDir.get().asFile.toPath()
    inputs.files(rootProject.files("LICENSE", "NOTICE", "CONTRIBUTORS"))
    // The image is a side effect, not a declared output, so this task must never
    // be up to date or cached — the same trap ci.yaml describes for the backend's
    // augmentation.
    outputs.upToDateWhen { false }
    val spaDir = layout.projectDirectory.dir("build").asFile.toPath()
    // Where the pushed digest is recorded, like Quarkus' backend `jib-image.digest`.
    // For a push it is the multi-arch INDEX's digest, which the release job
    // cross-checks against what the registry serves (task-199). NOT under this
    // project's build/: that directory IS the SPA the image is made from, so a
    // file written there would ship in the next image.
    val digestFile = rootProject.layout.buildDirectory.file("frontend-image/jib-image.digest").get().asFile.toPath()
    val nginxConf = layout.projectDirectory.file("nginx.conf").asFile.toPath()
    doLast {
        val push = frontendImagePush.get()
        val registry = frontendImageRegistry.orNull
        check(Files.isRegularFile(spaDir.resolve("index.html"))) {
            "No SPA build at $spaDir — npmBuild should have produced build/index.html"
        }
        // Without these the dialog would say "not available" in production, and
        // nginx's `try_files … /index.html` would answer the JSON URL with HTML (task-210).
        for (name in listOf("third-party-notices.json", "THIRD-PARTY-LICENSES.txt")) {
            check(Files.isRegularFile(spaDir.resolve(name))) {
                "No $name in $spaDir — :frontend:generateOssNotices should have put it there"
            }
        }
        // The bundler's SBOM must never ship (task-206); npmBuild removes it, this
        // refuses an image if anything ever puts it back.
        check(!Files.exists(spaDir.resolve("cyclonedx"))) {
            "$spaDir/cyclonedx exists: an SBOM would be served publicly by nginx"
        }
        check(!push || registry != null) {
            "-PfrontendImagePush=true needs -PfrontendImageRegistry=<host[/prefix]>"
        }
        val ref = listOfNotNull(registry, "pythia/pythia-frontend:${frontendImageTag.get()}").joinToString("/")
        val log: (LogEvent) -> Unit = { logger.info(it.message) }

        // Where the Dockerfile put it: the base image's entrypoint renders
        // /etc/nginx/templates/*.template (and sets NGINX_LOCAL_RESOLVERS).
        val configLayer = FileEntriesLayer.builder().setName("nginx-config")
            .addEntry(nginxConf, AbsoluteUnixPath.get("/etc/nginx/templates/default.conf.template"))
            .build()
        val htmlRoot = AbsoluteUnixPath.get("/usr/share/nginx/html")
        val spaLayer = FileEntriesLayer.builder().setName("spa")
        Files.walk(spaDir).use { paths ->
            paths.filter { Files.isRegularFile(it) }.sorted().forEach { file ->
                val rel = spaDir.relativize(file)
                // `npm run dev`'s predev writes static/config.json = {"authProvider":
                // "dev"} (task-162), and Vite copies static/ into build/. Baking it in
                // would ship a dev-auth config that wins wherever no ConfigMap mounts
                // over it. Before task-195 the Docker ignore file guarded this; now
                // this line does — do not undo it.
                if (rel.toString() == "config.json") return@forEach
                spaLayer.addEntry(file, htmlRoot.resolve(rel.joinToString("/")))
            }
        }
        // Pythia's licence and this image's SBOM part (task-219), outside the web
        // root: an image layer, never served by nginx.
        val licensesRoot = AbsoluteUnixPath.get("/licenses/pythia")
        val licensesLayer = FileEntriesLayer.builder().setName("licenses")
        Files.list(licensesDir).use { files ->
            files.filter { Files.isRegularFile(it) }.sorted().forEach { file ->
                licensesLayer.addEntry(file, licensesRoot.resolve(file.fileName.toString()))
            }
        }

        val target = if (push) {
            val image = RegistryImage.named(ref)
            val user = frontendImageUsername.orNull
            val password = frontendImagePassword.orNull
            if (user != null && password != null) {
                image.addCredential(user, password)
            } else {
                val credentials = CredentialRetrieverFactory.forImage(ImageReference.parse(ref), log)
                image.addCredentialRetriever(credentials.dockerConfig())
                image.addCredentialRetriever(credentials.wellKnownCredentialHelpers())
            }
            Containerizer.to(image)
        } else {
            Containerizer.to(DockerDaemonImage.named(ref))
        }
        // jib-core has NO localhost exception: plain HTTP needs this flag. Allow it
        // for a local registry only (a throwaway registry:2 in a test), never for a
        // real one. Credentials over HTTP stay off, which is Jib's default.
        val registryHost = ImageReference.parse(ref).registry.substringBefore(':')
        target.setAllowInsecureRegistries(push && registryHost in setOf("localhost", "127.0.0.1"))
            .setToolName("pythia")
            .addEventHandler(LogEvent::class.java) { logger.info(it.message) }

        // A registry holds a multi-platform index, so a push builds amd64 + arm64
        // (task-196) and every consumer pulls its native variant. A daemon load
        // takes one image, so that path stays linux/amd64 — a fixed platform, not
        // the host's, so the image never depends on the machine that built it.
        val platforms = if (push) {
            setOf(Platform("amd64", "linux"), Platform("arm64", "linux"))
        } else {
            setOf(Platform("amd64", "linux"))
        }
        val platformList = platforms.joinToString { "${it.os}/${it.architecture}" }
        logger.lifecycle("Building frontend image $ref on $frontendBaseImage (push=$push, platforms=$platformList)")
        // Entrypoint and CMD are deliberately NOT set: inheriting nginx's
        // /docker-entrypoint.sh is what renders the template and runs the
        // local-resolvers script. Creation and modification times stay at Jib's
        // fixed defaults, so the image does not depend on WHEN it is built.
        val builder = Jib.from(frontendBaseImage)
            .setPlatforms(platforms)
            .setFileEntriesLayers(listOf(configLayer, spaLayer.build(), licensesLayer.build()))
            .addEnvironmentVariable("NGINX_ENTRYPOINT_LOCAL_RESOLVERS", "1")
            .addExposedPort(Port.tcp(80))
            // The OCI standard key; its value is an SPDX expression, not a path (task-219).
            .addLabel("org.opencontainers.image.licenses", "Apache-2.0")
        frontendImageSourceUrl.orNull?.let { builder.addLabel("org.opencontainers.image.source", it) }
        val container = builder.containerize(target)
        Files.createDirectories(digestFile.parent)
        Files.writeString(digestFile, container.digest.toString())
        logger.lifecycle("Frontend image $ref: ${container.digest}")
    }
}
