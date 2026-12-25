# Development

## Prerequisites

- Java 21 (managed via jenv)
- Node.js (downloaded automatically by the Gradle build)
- Docker (required — local dev and the test suite start PostgreSQL via Quarkus Dev Services)
- Minikube
- kubectl

Gradle itself is **not** a prerequisite — the repo ships a Gradle wrapper
(`./gradlew` and `./gradlew.bat` at the repo root, with the version pinned by
`gradle/wrapper/gradle-wrapper.properties`). On first run `./gradlew`
downloads the right Gradle version; subsequent runs reuse it.

## Building

The project is a single Gradle multi-project build covering domain, backend,
and frontend.

```bash
# Full build (domain + backend + frontend, all tests)
./gradlew build

# Build, skipping tests
./gradlew build -x test

# Domain (KMP) build + tests only
./gradlew :domain:build

# Backend unit + @QuarkusTest (PostgreSQL via Dev Services — Docker required)
./gradlew :backend:implementation:test

# Frontend type-check + ESLint
./gradlew :frontend:check

# Run end-to-end tests (requires a running backend)
./gradlew :backend:end2end:e2eTest
```

CI does **not** run `:backend:end2end:e2eTest`. `HealthEndpointIT` reads
`System.getProperty("backend.url", "http://localhost:8080")` — it defaults to
8080, while the `dev` backend serves 8090 — and the `e2eTest` task in
`src/backend/end2end/build.gradle.kts` declares no `systemProperty`, so a
`-Dbackend.url=…` on the Gradle command line never reaches the forked test JVM.
Wiring `systemProperty("backend.url", …)` into that task is the prerequisite for
putting the suite into the pipeline; until then its single test only asserts
`/q/health` is UP, which the pipeline's readiness poll already proves.

## Continuous integration

`.github/workflows/ci.yaml` is the public quality gate. It runs on every pull
request and every push to `main`, needs no secrets, and deploys nothing.

| Job | When | What it does |
|-----|------|--------------|
| `build` | PR + `main` | Validates the committed Gradle wrapper jar against Gradle's published checksums, then `./gradlew build` — domain (JVM + Kotlin/JS), backend `@QuarkusTest`, `:frontend:check`. Then `./gradlew staticAnalysis` and an upload of the consolidated report plus the JUnit XML. |
| `e2e` | PR + `main` | Starts the dev stack with `./scripts/dev.sh` and runs the Playwright suite against it. |
| `images` | `main` only | Builds both container images (with `--no-build-cache`, or a cached augmentation skips the Jib side effect and no image is produced), asserts both exist, checks the Jib timestamp flags and digest-pinned base image, and scans the backend with Trivy. **Pushes nothing.** |
| `security` | PR + `main` | `npm audit --audit-level=high` and a Trivy filesystem scan, both **including dev dependencies**. The audit prints every finding and exits non-zero only at high or above. Reports only — it does not gate. See [Dependency vulnerabilities](#dependency-vulnerabilities). |

To reproduce the gate locally, run what the pipeline runs:

```bash
./gradlew build
./gradlew staticAnalysis
```

The runner needs Docker: the `%test` profile starts a throwaway PostgreSQL 16
through Quarkus Dev Services, and the `e2e` job's dev stack does the same.

**Deployment is not here.** It runs on a separate internal pipeline whose
coordinates are deliberately kept out of this repository (task-028).

### If CI fails on `verifyOpenApiSchemaCommitted`

That is the OpenAPI drift gate (task-114). It is opt-in via the `CI`
environment variable — which GitHub Actions sets automatically — so it fires in
the pipeline but not during ordinary local development. A failure means the
committed API client no longer matches the backend's REST contract, usually
because a DTO changed. The fix is never to disable the gate:

```bash
./gradlew build
git add src/frontend/src/lib/api/openapi.json src/frontend/src/lib/api/schema.d.ts
```

## Gradle 10 readiness

The build runs on the Gradle **9.6.1** wrapper. Our own build scripts are
deprecation-free (`./gradlew build -x test --warning-mode all` reports nothing
from any `*.gradle.kts` in this repo). The wrapper is intentionally **not**
advanced to Gradle 10 yet, because one deprecation remains, emitted **inside a
third-party plugin** with no released fix (re-verified 2026-10-11 with
`./gradlew build -x test --warning-mode all` on Quarkus 3.40.1 / Kotlin 2.4.10,
task-198; Gradle 10 turns it into a hard error):

### Known upstream deprecations (Gradle 10)

| Deprecated API | Emitted by | Status |
|----------------|-----------|--------|
| `ReportingExtension.file(String)` | detekt (`io.gitlab.arturbosch.detekt`) `DetektPlugin.apply` | **1.23.8 is the latest stable release** and still calls it; the only newer detekt is `dev.detekt` 2.0.0-alpha.6 (a new plugin id, alpha). An earlier note here claimed 1.23.8 "caps the supported Kotlin version" and would break on a newer Kotlin: task-198 disproved that for Kotlin 2.4.10. detekt parses with its own embedded compiler (2.0.21), and it runs cleanly on the 2.4.10 build. |

**Resolved by task-198:**
- **`Project.getProperties`** (Quarkus Gradle plugin): Quarkus 3.40.1 no longer
  calls it. The fix has a consequence that bit this repo: the plugin **no longer
  reads `quarkus.*` keys from a sub-project's `gradle.properties`**, so the
  container-image and Jib settings moved to the backend's
  `src/main/resources/application.properties` (see `src/backend/CLAUDE.md`).
- **`Configuration.getTaskDependencyFromProjectDependency`** (Kotlin Multiplatform
  plugin): no longer emitted, neither on Kotlin 2.4.10 nor on the previous
  Kotlin 2.3 line by 2026-10.
- The project previously STAYED on the Quarkus 3.35 line because bumping "gave no
  benefit". It moved to 3.40.1 / Kotlin 2.4.10 together, because the Kotlin
  version must equal the `kotlin-stdlib` the Quarkus BOM enforces (task-197/198).

**When to revisit:** once detekt ships a stable, Gradle-10-compatible release,
switch to it, run `./gradlew build -x test --warning-mode fail` to confirm zero
deprecations, then advance the wrapper to Gradle 10. Any Kotlin or Quarkus bump
stays in lockstep: Kotlin = the BOM's `kotlin-stdlib`.

## Static code analysis

`./gradlew staticAnalysis` is the single goal that runs **every** static-analysis
tool across all modules in one invocation: detekt over every Kotlin module
(`:domain` and its three sub-projects, plus `:backend:implementation`) and
svelte-check + ESLint over the frontend (via the `lint:report` script). It runs
no tests and needs no Docker.

It also produces a **consolidated, project-wide report** at
`build/reports/static-analysis/static-analysis.html` (plus a merged
`static-analysis.sarif`) covering detekt and ESLint together. This is generated
by a dependency-free Node script (`scripts/sarif-to-html.mjs`) run through the
gradle-node plugin's managed Node — so it needs no extra install (no Python, no
Docker). `svelte-check` has no machine-readable report and stays a console-only
gate, so it is not part of the consolidated report.

As per-layer alternatives, `./gradlew detekt` (Kotlin only) and
`./gradlew :frontend:check` (frontend svelte-check + ESLint) cover one layer
each; all of these also run as part of `./gradlew build`. The reports are
currently **informational** — the build stays green regardless of how many
findings each tool produces — except ESLint over the frontend's own code: the
`lintE2e` (task-191) and `lintSrc` (task-226) tasks fail `:frontend:check` on
any ESLint error under `src/frontend/e2e/` and `src/frontend/src/`, because
both baselines are zero and the translated-label and untranslated-error-text
bans would otherwise decay unnoticed. A follow-up task can
flip the remaining gates to enforcing once the existing backlog has been
triaged.

**The OpenAPI document is linted, and that gate blocks** (task-204).
`:frontend:lintOpenApi` (part of `:frontend:check` and `staticAnalysis`) runs
Redocly CLI — an exact-pinned devDependency, so the verdict cannot change
without a commit — over `src/frontend/src/lib/api/openapi.json` right after
`syncBackendOpenapi`, i.e. the same file the client is generated from. The
ruleset is `recommended-strict` (`src/frontend/redocly-lint.yaml`): plain
`recommended` reports most rules as warnings, and Redocly exits 0 on warnings.
The baseline is zero; the two accepted exceptions (public reads that cannot
return a 4xx) are listed with their reasons in
`src/frontend/.redocly.lint-ignore.yaml`, which is hand-maintained —
`--generate-ignore-file` would overwrite it and drop the reasons. The config is
deliberately not called `redocly.yaml`: openapi-typescript auto-discovers that
name for `gen:api` but ignores the ignore file. Telemetry and the update notice
are switched off (`REDOCLY_TELEMETRY=off`, `REDOCLY_SUPPRESS_UPDATE_NOTICE=true`)
in both the npm script and the Gradle task. Redocly has no SARIF output, so it is
not part of the consolidated report.

### Tools and report locations

| Layer              | Tool   | Task                  | Reports                                                       |
|--------------------|--------|-----------------------|---------------------------------------------------------------|
| Kotlin — backend   | detekt | `:backend:implementation:detekt` | `src/backend/implementation/build/reports/detekt/detekt.{xml,html}` |
| Kotlin — domain (aggregator) | detekt | `:domain:detekt` | `src/domain/build/reports/detekt/detekt.{xml,html}`  |
| Kotlin — domain core | detekt | `:domain:core:detekt` | `src/domain/core/build/reports/detekt/detekt.{xml,html}` |
| Kotlin — three-point method | detekt | `:domain:method-threepoint:detekt` | `src/domain/method-threepoint/build/reports/detekt/detekt.{xml,html}` |
| Kotlin — bucket-sampled method | detekt | `:domain:method-bucketsampled:detekt` | `src/domain/method-bucketsampled/build/reports/detekt/detekt.{xml,html}` |
| TS / Svelte / HTML | ESLint | `:frontend:npmLintReport` | `src/frontend/reports/eslint.{json,html}`                 |
| All (consolidated) | Node   | `:frontend:sarifHtmlReport` | `build/reports/static-analysis/static-analysis.{html,sarif}` |

Both detekt scopes share `config/detekt/detekt.yml` (top-level config
with `buildUponDefaultConfig: true`). The frontend's ESLint flat config
lives at `src/frontend/eslint.config.js` and composes
`typescript-eslint` (non-type-checked), `eslint-plugin-svelte`
(parses `<script lang="ts">` blocks via `tseslint.parser`), and
`@html-eslint`'s flat-recommended set for plain `*.html`.

### Running a single tool in isolation

Fastest iteration loops during a focused fix:

```bash
# Backend Kotlin only
./gradlew :backend:implementation:detekt

# Domain Kotlin only (the aggregator; add :core / :method-* for one sub-project)
./gradlew :domain:detekt :domain:core:detekt \
          :domain:method-threepoint:detekt :domain:method-bucketsampled:detekt

# Frontend (TS + Svelte + HTML)
cd src/frontend && npm run lint          # console output, exits non-zero on findings
cd src/frontend && npm run lint:report   # writes reports/eslint.{json,html}, always exits 0
```

### Skipping static analysis on quick runs

The static-analysis tasks add a few seconds per layer. For most workflows this
is fine; if you need a faster loop (e.g. you're iterating on a single test and
don't care about lint output), the per-tool tasks above let you run just what
you need instead of the full `./gradlew build`.

Several task validation blocks gate their heaviest checks behind the
environment variable `staticCodeAnalysis`. Set it to `1` before
running a validation pass when you want detekt/ESLint included; leave
it unset (the default) when you just want the cheap structural greps:

```bash
# Cheap validation only (file-exists, grep — milliseconds)
./scripts/task.sh ...

# Include the heavy static-analysis runs
export staticCodeAnalysis=1
./scripts/task.sh ...
```

This convention was introduced in `task-056` and applies to the
validation blocks of any task whose work spans the lint pipeline.

## The SBOM

`./gradlew sbom` builds and checks Pythia's **one application SBOM**,
`build/sbom/pythia.cdx.json` (CycloneDX 1.6, task-206). `./gradlew build` runs it
too, and a release attaches it (`docs/deployment.md` → "The SBOM"). It has two
parts, `pythia-backend` and `pythia-frontend`, each listing exactly what ships:

- **Backend:** the CycloneDX Gradle plugin on
  `quarkusProdRuntimeClasspathConfiguration`, trimmed by
  `scripts/sbom-finalize.mjs` to the jars in `build/quarkus-app/lib`. No
  configuration matches the package exactly. BOM and Kotlin Multiplatform
  umbrella entries (`type=pom`) have no jar, Quarkus strips some artifacts, and
  our own modules ship as `<name>-jvm` jars. A jar that no component describes
  fails the build. Quarkus' own `quarkus-cyclonedx` extension was rejected: in
  a Gradle build it emits no license data.
- **Frontend:** `rollup-plugin-sbom` (3.2.3) lists the npm packages Vite
  actually bundles. `npm ls` would be wrong both ways: SvelteKit's runtime is a
  devDependency yet ships, while ESLint and Playwright never do. The Kotlin
  libraries compiled into `src/lib/domain/domain.mjs` are invisible to any npm
  tool, so they come from the Gradle plugin on `:domain`
  (`jsRuntimeClasspath`) and are merged in.
- **Pinned to 3.2.3, not 4.x:** `rollup-plugin-sbom` 4 depends on
  `normalize-package-data` 9 and `hosted-git-info` 10, which require Node
  `^22.22.2`. That used to block it: the project's Node pin was older than
  that, and `engine-strict=true` refused the install. Since task-224 the build runs Node
  22.23.4 (`nodeVersion`), so Node no longer blocks 4.x. The upgrade is still
  its own decision, because it changes the SBOM, which `scripts/check-sbom.sh`
  and `checkOssCompliance` gate.
- **Never in the image:** the bundler writes its SBOM into the build output,
  and SvelteKit copies it to `src/frontend/build/cyclonedx/`, the directory the
  frontend image is made from. nginx would then serve every dependency version
  publicly. `npmBuild` deletes it in the same task, and `:frontend:imageBuild`
  refuses to package an SPA that still contains it.

**Copyright holders (task-210):** every third-party component carries
CycloneDX's `copyright` (newline-separated lines) when its own licence or notice
files name a holder. `sbom-finalize.mjs` reads them through
`scripts/lib/package-license-files.mjs`, the lookup the THIRD-PARTY-LICENSES
generator uses, so `finalizeSbom` also gets `--node-modules` and `--klib-list`
(`:domain:writeJsRuntimeJarList`); the backend jars come from `--lib-dir`. The
line rule and today's coverage are in `docs/oss-compliance.md` → "In the
application"; `check-sbom.sh` prints the coverage as information, not as a gate.
The field feeds the "Open-Source-Lizenzen" dialog.

The output is deterministic (no serial number, no timestamp, sorted), so two
builds of the same commit give the same file. `scripts/check-sbom.sh` verifies
it against the build: jars, bundled packages, unique references, a resolvable
graph, and Apache-2.0 on our own components. The finalize step is unit-tested
(`node --test scripts/sbom-finalize.test.mjs`, part of `:frontend:check`).

The SBOM scripts are tested on hand-written CycloneDX fixtures under
`scripts/fixtures/`. The scripts read only a few fields, so an invalid fixture
(a component without its required `type`) would still let every test pass.
`scripts/sbom-schema.test.mjs` (`:frontend:testSbomSchema`, part of
`:frontend:check`) therefore validates every fixture whose `bomFormat` is
`CycloneDX` against the official CycloneDX 1.6 JSON schema. The schema files are
committed in `compliance/cyclonedx-schema/`. The validator is `ajv`, a pinned
devDependency of the frontend. A new fixture is picked up automatically; write
it valid.

## Dependency vulnerabilities

`./gradlew staticAnalysis` analyses **our** code (detekt, ESLint,
svelte-check). It does not check dependencies against a vulnerability
database, and neither does `./gradlew build`. The only dependency scan is the
CI `security` job: `npm audit` over `src/frontend` plus a Trivy filesystem
scan. The job reports and never gates, so a CVE published overnight cannot
turn unrelated PRs red. Read its log when a dependency changes.

**Dev dependencies are in scope** (task-192). The scan used to run
`npm audit --omit=dev`, on the assumption that a dev dependency never ships.
For this app that is false. SvelteKit's convention puts `svelte`,
`@sveltejs/kit` and `vite` in `devDependencies`, yet under `adapter-static`
the Svelte runtime, Kit's client runtime and `devalue` are compiled into the
bundle users download. `--omit=dev` hid exactly those findings. The audit
uses `--audit-level=high`: that sets only the exit code, and every finding,
moderates and lows included, is still printed. `moderate` would make every run
fail on the accepted esbuild advisory below.

**What does not apply to this app, and why:**

- **No SSR.** `src/frontend/src/routes/+layout.ts` sets `ssr = false`, so
  Svelte's SSR advisories (e.g. XSS via spread attributes or promise
  serialisation during SSR) are unreachable.
- **No SvelteKit server.** With `@sveltejs/adapter-static`, production is
  nginx serving static files (the image `:frontend:imageBuild` assembles in
  `src/frontend/build.gradle.kts`). Server-side Kit
  advisories (content-negotiation ReDoS, remote-function forms,
  `query.batch`, cookie handling) have nothing to attack.
- **vite and esbuild are dev and build only.** Their dev-server advisories
  concern a developer running `vite dev`, not production.

What *can* apply is the client-side runtime: Svelte's DOM-clobbering XSS and
`<svelte:element>` ReDoS, and `devalue`. Those are upgraded rather than argued
away.

**The frontend is on SvelteKit 3 since task-224.** Kit 2 carried four high
advisories that no Kit 2 release fixes: GHSA-pfhg-q3qv-9q6r and
GHSA-27mw-82g8-phjj (fixed in 3.0.0), GHSA-3r8g-jcqq-3p5j and
GHSA-6cf5-gc4q-fm3x (fixed after 3.1.0). This app probably reaches none of
them. But accepting a high keeps `--audit-level=high` red for good, and a red
job nobody reads is how that failure went unnoticed from at least 2026-10-23
until task-224. Kit 3 also depends on `cookie` 2.x, so the old low-severity
`cookie <0.7.0` finding went with it.

**Accepted findings.** These remain in the audit on purpose. Anything else in
the log is new:

| Advisory | Package (path) | Severity | Why it is accepted |
|---|---|---|---|
| GHSA-67mh-4wv8-2f99 | `esbuild <=0.24.2` (via `svelte-i18n`) | moderate | A dev-server flaw, and `svelte-i18n` uses esbuild only for its build-time CLI. npm's only "fix" is a major *downgrade* of `svelte-i18n`. Accepted until `svelte-i18n` updates its esbuild. |

**Applying a fix** (task-205). Run `npm audit fix` in `src/frontend`. Never add
`--force`: it applies whatever major "fix" npm proposes for an accepted finding,
today a downgrade of `svelte-i18n`. Then check that only the accepted advisories
remain and run the full build and Playwright suite.

An `ERESOLVE` from `npm audit fix`, `npm update` or `npm install <pkg>` means a
**peer-dependency mismatch in `package.json`**. CI never sees one, because
`npm ci` installs the lockfile without re-resolving peers, so it can sit there
unnoticed until someone needs to change a dependency. Fix it where it is:

- **Align the versions** when two packages are simply out of step.
  `@eslint/js` must stay on `eslint`'s major: it is ESLint's own
  recommended-config package. `@eslint/js` 10 next to `eslint` 9 is what blocked
  every fix until task-205. When the pair moves to ESLint 10, drop the three
  rules `eslint.config.js` re-enables after `js.configs.recommended`; they are
  in 10's recommended set.
- **Add a targeted `overrides` entry** only when a package's declared peer
  range is merely stale and the package demonstrably works. There is exactly
  one: `"openapi-typescript": { "typescript": "$typescript" }`.
  `openapi-typescript` 7.13.0 (its latest release) declares TypeScript `^5`, but
  it runs on our TypeScript 6 in every build (`:frontend:genApi`), and the
  OpenAPI drift gate would catch any change in what it generates. Remove the
  override once `openapi-typescript` declares TypeScript 6 support.
  `package.json` cannot carry a comment, so this paragraph is its documentation.
- **Never `--legacy-peer-deps` or `--force`.** They switch off EVERY peer check
  and write a lockfile the next person trips over.

npm 11 also prints an `install-scripts` warning for `esbuild` and `fsevents`:
it no longer runs install scripts it has not been told to approve. Neither
matters here. That `esbuild` is used only by `svelte-i18n`'s command-line tool,
which the build never calls, and `fsevents` is an optional macOS
file-watching helper.

**An IDE can show findings CI does not.** IntelliJ's dependency inspection
uses Mend.io data, while `npm audit` uses the GitHub Advisory Database, so
the two lists differ. Kit's Mend-only "Insufficient Information" CVEs are an
example. An IDE finding is worth a look even when CI is quiet.

## Contributors

`NOTICE` names Pythia's copyright holder as "Pythia Contributors". The
`CONTRIBUTORS` file at the repository root defines who that is: the people
listed in it (task-209). It is not an acknowledgements page and does not list
third-party authors. It ships in the release bundle next to `LICENSE` and
`NOTICE`, so `NOTICE` stays meaningful wherever it goes.

**Add yourself in your first pull request**: one line, `Name <email>`, sorted by
name. The email must be the one your commits are authored under — check with
`git log --format='%aN <%aE>' -1`. With GitHub that is usually your noreply
address (`<id>+<user>@users.noreply.github.com`). Do not add a company name or
a corporate address.

**CI checks it.** The `build` job runs `scripts/check-contributors.sh`, which
fails when the author of any non-merge commit is not listed and prints the
missing lines ready to paste. Run it locally the same way:

```bash
./scripts/check-contributors.sh
```

It needs the full history and refuses to run in a shallow clone (CI's checkout
uses `fetch-depth: 0`). A `.mailmap`, should one ever be added, is honoured.

**Not listed, deliberately:** bot accounts (`*[bot]@users.noreply.github.com`,
`noreply@github.com`) and AI assistants named in `Co-Authored-By:` trailers.
They are tools, not copyright holders. Merge commits are ignored: they carry no
authored content.

**Known limitation:** only commit **authors** are compared. A person named only
in a `Co-authored-by:` trailer — GitHub adds those when it squashes a pull
request with several authors — is not seen by the check and has to be added by
hand. Someone who contributed without commits (design, review) may be listed by
hand too; the check never flags a listed person.

Whether a contribution's copyright belongs to the contributor or to their
employer is a legal question this file does not answer. It lists people.

## Development Profiles

### Authentication per profile

Each build contains exactly one auth module, chosen at **build time**
(Quarkus augmentation) from the `app.auth.provider` value present then
(task-194). The dev beans are `@IfBuildProperty(... "dev")`, so they need the
explicit value. The Entra beans are `@UnlessBuildProperty(... "dev",
enableIfMissing = true)`, so they are present in every build that is not
explicitly a dev build:

| `app.auth.provider` at augmentation | Where | dev beans | Entra beans |
|---|---|---|---|
| `dev` | `%dev`, `%test` | yes | no |
| `entra` | `%dev-minikube`, a dev run with `APP_AUTH_PROVIDER=entra` | no | yes |
| missing | `%prod`, i.e. every image build | **no** | **yes** |

`%prod` deliberately bakes **no** provider (task-161): `APP_AUTH_PROVIDER` is a
stage coordinate that arrives at runtime from the `backend-config` ConfigMap.
Because a missing value selects Entra, a production build needs no
`APP_AUTH_PROVIDER` and can never contain the forgeable dev module.
`AuthProviderGuard` closes the remaining gap at startup: it refuses to boot when
the runtime provider names no module in the build, and when `dev` is active
under a NORMAL launch. The profile → provider mapping is regression-guarded by
`AuthProviderProfileTest`, and CI asserts that a default build contains
`EntraAuthModule_Bean` and no `DevAuthModule_Bean`.

**A Gradle trap when building with different providers.** `APP_AUTH_PROVIDER`
is not an input of `quarkusBuild`, and `--no-build-cache` does not bypass the
up-to-date check. So changing the variable between two local builds reuses
the previous augmentation silently. Force a fresh one by rerunning
`quarkusAppPartsBuild`, the task where the augmentation actually runs.
`quarkusBuild --rerun` is NOT enough: it only re-assembles the previous
augmentation's output.

```bash
APP_AUTH_PROVIDER=dev ./gradlew :backend:implementation:quarkusAppPartsBuild --rerun :backend:implementation:quarkusBuild
```

Then rebuild the same way without the variable before any image build, so
`build/quarkus-app` is not left containing the dev module.

The **frontend** no longer takes an auth provider at build time: the
`VITE_AUTH_PROVIDER` / `VITE_ENTRA_*` variables are gone (task-162). The SPA
image is stage-independent and fetches `/config.json`, which in a cluster comes
from the `frontend-config` ConfigMap and locally from the `predev`-generated
`src/frontend/static/config.json`. `config.json`'s `authProvider` **must match**
the backend's `APP_AUTH_PROVIDER`; if they disagree the SPA sends a `Dev` header
to an Entra backend and every call 401s.

### dev — Local with PostgreSQL via Dev Services

Backend and frontend run locally on your machine. The backend uses PostgreSQL
started automatically as a throwaway container by Quarkus Dev Services, so
**Docker must be running**.

Quick start (runs both backend and frontend):
```bash
./scripts/dev.sh
```

Or start them individually:

Start the backend:
```bash
QUARKUS_PROFILE=dev ./gradlew :backend:implementation:quarkusDev
```

Start the frontend (in a second terminal):
```bash
cd src/frontend
npm run dev
```

The backend is available at **http://localhost:8090**, the frontend at
http://localhost:5173. The frontend proxies API requests to the locally running
backend.

**:8090, not Quarkus' default 8080** (`%dev.quarkus.http.port`, task-137). 8080
is deliberately left free for `kubectl -n estimation port-forward svc/frontend
8080:80`: both can bind at once (the port-forward takes `127.0.0.1`, Quarkus
`0.0.0.0`), the loopback binding wins for `localhost`, and the Vite proxy plus
the Playwright suite would then silently reach the **cluster** — which rejects
`Authorization: Dev …` with a 401 while both stacks look healthy. Do not move it
back. The setting is profile-scoped on purpose: only the local dev run moves,
while the container (`prod`, `dev-minikube`) keeps 8080, which the in-cluster
ports (`k8s/base/backend/*`) expect. The OpenAPI document does not depend on the
port: its `servers` block is a fixed relative `/` (task-203), so Swagger UI
calls whatever origin served it.

The SPA reads its auth coordinates from `/config.json` at boot (task-162), so
`npm run dev` has a `predev` script that writes `src/frontend/static/config.json`
with `{"authProvider":"dev"}`. The file is git-ignored and never baked into the
image; `static/config.example.json` documents the shape. A bare `npx vite dev`
skips `predev` and the SPA then fails closed with a "configuration could not be
loaded" error rather than silently defaulting to dev auth.

The authentication is done using a static authentication provider described in [authentication.md](./authentication.md).

Every start re-creates the schema and seeds the demo data (`TestDataSeeder`), and
that data is **identical on every fresh start**, node `logicalId`s and bucket ids
included: they come from a fixed-seed generator, `SeededIds` (task-212), so an id
seen in one fresh stack, an export or a screenshot is the same in any other.
Database primary keys (projects, estimations, versions, users) are generated by
Hibernate and still differ between starts; they appear only in URLs.



### dev-minikube — Full stack on Minikube

Backend, frontend, and PostgreSQL run as pods on your local Minikube cluster.

Authentication uses the **Entra** module here (production-like), not the dev
static provider. Export `ENTRA_TENANT_ID`, `ENTRA_API_CLIENT_ID`, and
`ENTRA_SPA_CLIENT_ID` before `./scripts/minikube-deploy.sh` — it fails fast if
any is missing. See [entra-setup.md](./entra-setup.md) for how to obtain the
values and [authentication.md](./authentication.md) for module behaviour.

**How images reach the cluster** (task-196): `minikube-setup.sh` enables
minikube's registry (`minikube addons enable registry`), and `minikube-deploy.sh` builds both images for
`linux/amd64` + `linux/arm64` and pushes them into it. The host reaches that
registry through a port-forward on `localhost:5005`, because macOS's AirPlay
Receiver holds 5000. Pods pull it as `localhost:5000`, the addon's proxy on the
node, and the node pulls its native variant: arm64 on Apple Silicon, so nothing
runs under emulation. This is the verified primary path; the `$(minikube ip):5000`
fallback was not needed. The registry lives inside the cluster, so
`minikube-reset.sh` deletes it with every image, and every deploy pushes again,
which is why the script forces the backend build with `--rerun`.

All cluster settings (CPUs, memory, driver, namespace, registry ports, image
tag) live in **`scripts/minikube-env.sh`**, which the three scripts source.
Override one for a single run without editing the file:

```bash
MINIKUBE_MEMORY=12288 ./scripts/minikube-setup.sh
```

Quick start (setup, build, and deploy):
```bash
./scripts/minikube-setup.sh
./scripts/minikube-deploy.sh
```

Or step by step:

1. Set up Minikube with addons:
   ```bash
   ./scripts/minikube-setup.sh
   ```

2. Build and deploy everything:
   ```bash
   ./scripts/minikube-deploy.sh
   ```

3. Access the backend:
   ```bash
   kubectl -n estimation port-forward svc/backend 8080:8080
   ```
   Then open http://localhost:8080/q/health or http://localhost:8080/q/swagger-ui

4. Reset (stop and delete Minikube):
   ```bash
   ./scripts/minikube-reset.sh
   ```

### Smoke tests (minikube)

A **read-only** smoke suite (task-087) checks a running stack. It sends GET
requests only, assumes no data exists (minikube has no seed data) and is
**never part of `./gradlew build`**: it runs only when you trigger it.

```bash
./scripts/minikube-smoke.sh                       # against the local minikube
SMOKE_TOKEN=<bearer> ./scripts/minikube-smoke.sh  # plus an authenticated read
```

The script port-forwards `svc/backend` and `svc/frontend` (context `minikube`,
namespace `MINIKUBE_NAMESPACE` from `scripts/minikube-env.sh`) and runs two
layers:

- the JUnit suite `:backend:end2end:smokeTest`
  (`src/backend/end2end/src/test/java/io/pythia/e2e/smoke/MinikubeSmokeIT.java`):
  - health, readiness and liveness are UP and `/q/openapi` is served;
  - an anonymous `/api/projects` gets 401;
  - the frontend serves the SPA, and its `/api/system` proxy reaches the
    backend and its database;
  - with `SMOKE_TOKEN` set, `/api/projects` returns a list (the test skips
    itself without a token);
- `scripts/smoke.sh`, the release smoke test the deploy pipeline runs, against
  the forwarded frontend.

The forwards use ports **18080/18081** (`SMOKE_BACKEND_PORT`,
`SMOKE_FRONTEND_PORT`), not 8080. 8080 stays free for the port-forward above,
and 8081 is the staging forward in `docs/deployment.md`. The script refuses to
start when either port is already bound, because whatever holds it would
silently be tested instead.

The JUnit suite runs against any stack, including `./scripts/dev.sh`. The dev
auth module also answers 401 to an anonymous call:

```bash
./gradlew :backend:end2end:smokeTest -Dbackend.url=http://localhost:8090 -Dfrontend.url=http://localhost:5173
```

`e2eTest` excludes the `smoke` tag, so the two suites never mix.
`scripts/smoke.sh` stays the pipeline's post-deploy gate, because it needs only
bash and curl. The JUnit suite adds the direct backend checks and needs a JDK
and the source tree.

### Viewing backend logs on Minikube

Minikube runs the dedicated **`dev-minikube`** profile — the overlay sets
`QUARKUS_PROFILE: dev-minikube` in the `backend-config` ConfigMap
(`k8s/overlays/minikube/backend-oidc.yaml`). That profile gives **plain-text**
console logs (JSON is only enabled under `%prod`) and **DEBUG** for the
application package. Fetch logs from the `estimation` namespace and the
`backend` deployment:

```bash
kubectl -n estimation logs -f deploy/backend            # follow
kubectl -n estimation logs deploy/backend --previous     # after a crash-loop
```

The DEBUG level lives in `application.properties`, not in a k8s env var, and it
takes **two** properties:

```properties
%dev-minikube.quarkus.log.category."io.pythia".level=DEBUG
quarkus.log.category."io.pythia".min-level=DEBUG   # unprofiled — see below
```

**Why `min-level` too?** `.level` is a runtime property, but `min-level` is the
build-time floor below which a category can never log, and it is fixed under the
profile active when the image is **packaged** — which is `prod`, not
`dev-minikube`. Without an **unprofiled** `min-level=DEBUG`, the runtime
`.level=DEBUG` gets clamped back up to the `prod`-baked INFO floor and DEBUG
lines never appear (this is why `%dev` works — dev mode augments and runs under
the same profile — but the packaged `dev-minikube` image did not). Keeping
`min-level` unprofiled lowers the floor at build time; `prod` still logs at INFO
because its `.level` stays INFO.

**Why not an env var?** `quarkus.log.category."io.pythia".level` has
dots inside the quoted category name, and an environment variable turns every
dot into `_` — Quarkus then can't tell `io.pythia` from
`io_pythia`, so `QUARKUS_LOG_CATEGORY__IO_PYTHIA__LEVEL` is
silently ignored. (Simple keys like `QUARKUS_LOG_CONSOLE_JSON_ENABLED` map fine.)
Selecting the profile via the dot-free `QUARKUS_PROFILE` env var and keeping the
dotted category level in `application.properties` sidesteps the limitation.

Since the level is baked into the image, changing it means a rebuild + redeploy
(`./scripts/minikube-deploy.sh`). A running pod also won't pick up a changed
ConfigMap until it restarts:

```bash
kubectl -n estimation rollout restart deploy/backend
kubectl -n estimation exec deploy/backend -- printenv | grep QUARKUS_PROFILE   # verify dev-minikube
```
## Generated assets

Two sets of committed files are generated by scripts rather than edited by hand. Both
drive Playwright's bundled Chromium so the repository needs no image dependency, and both
outputs are committed so a plain `npm run build` never needs a browser.

| Command | Generates | Re-run when |
|---|---|---|
| `npm run gen:icons` | the app icons and `site.webmanifest` in `src/frontend/static/` | `src/lib/assets/logo.svg` changes |
| `npm run gen:screenshots` | the README screenshots in `docs/images/` | the screens they show change materially |

`gen:screenshots` (`src/frontend/scripts/capture-screenshots.mjs`) needs a **running dev
stack** — start `./scripts/dev.sh` first, or the script exits non-zero with a message
rather than writing blank images. It captures against the seeded demo data, switches the
capture user's UI language to English first (the README is English, the seed content is
German), and seeds one collaborative session through the REST API so the session shot shows
a revealed round rather than an empty room.

It **restores the language preference it found** when it finishes, failures included, so
`gen:screenshots` is safe to run before the Playwright suite. Without that the suite meets
an English UI and fails 28 of its German text assertions, with nothing in the output
pointing back at the screenshots (task-180).

**Capture from a freshly started stack, and nothing else first.** The shots are
reproducible byte for byte from ANY fresh dev stack (task-181 proved it across two
restarts): the seed is deterministic, ids included (task-212), and the levelled schedule
follows the tree order rather than random ids (task-211). A long-lived dev database is
not: edits made through the UI, or an e2e run, change what the screens show, and the
e2e reset `DELETE /api/dev/test-data` keeps the seeded projects including those edits.
So stop the stack, make sure :8090, :5173 and :5432 are free — otherwise a new
`dev.sh` cannot bind PostgreSQL and the capture silently runs against whatever stack
holds the ports — start `./scripts/dev.sh`, and run `npm run gen:screenshots` before
anything else.
