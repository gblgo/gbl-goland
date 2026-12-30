# GBL GoLand Plugin

This GoLand plugin runs the [standalone GBL CLI](https://github.com/gblgo/cli)
by absolute path. Your application's Go module selects the
[GBL framework](https://github.com/gblgo/gbl), including local replacements.

## Requirements

- GoLand 2024.1 through 2026.3 with bundled Go support enabled
- A Go SDK compatible with the CLI and the framework (Go 1.27 or later)
- A trusted project containing an application main package and a module that selects GBL

The plugin uses GoLand's native debugger. Older IDEs may have limited support
for debugging newer Go toolchains. GoLand supplies the Java runtime.

## Install and use

Choose **Settings → Plugins → Install Plugin from Disk** and select the
`gbl-goland` ZIP. The installed plugin is named **gbl**.
Open a trusted Go project and configure its Go SDK. GoLand saves files before
explicit application and test operations.

A trusted project with one GBL main package gets two native run configurations.
For example, **gbl Run goDemo** supports both Run and Debug. **gbl Test goDemo**
runs tests in the application directory. Choose **Tools > GBL > Create Run
Configurations** to select an application in a multi-command project or restore
missing entries. A relative directory distinguishes nested applications.

GoLand keeps these entries in its local run manager. Existing CLI configurations
in `.run/` are reused. Custom configurations and their arguments are preserved.
Ordinary Go builds and tests do not require the CLI. On upgrade, the plugin
removes preparation steps inherited from 0.1.0 and restores the previous
GOFLAGS only when the value still matches the one injected by that version.

In **Settings → GBL**, set any of the following options as needed.

- **Application directory** selects a main package relative to the project.
  Leave it empty for discovery, including packages under `cmd/`. Commands prefer
  the application containing the active file and prompt when several remain.
- **Build tags** accepts a comma-separated list for discovery, checks and execution.
- **Go executable** overrides the project SDK for discovery and CLI commands.
- **GBL executable** pins an absolute path to a standalone binary, useful for
  offline or locally built tools. A wrong path fails without automatic installation.

## Application configuration

With GoLand's bundled YAML support enabled, open `application.yaml`,
`application.yml` or a profile such as `application-dev.yaml`. Use
**Code Completion** in a block mapping under `gbl` for keys in that section.
After a colon and a space, completion offers known values such as log levels
and booleans. The catalog covers Boot, Cloud, Alibaba and Contrib. Existing
sibling keys and user-defined business settings are left alone.

## Debug several services

Open a project containing at least two GBL main packages. Assign distinct
listening ports and configure dependencies before starting the services.
Choose **Tools > GBL > Debug Services**, use Ctrl/Cmd or Shift to select
packages and press Enter. This action searches nested modules independently
of the single-application directory setting.

Each service uses a native Go debugger, its own working directory and a
separate generated source overlay. Switch sessions in the Debug window
to inspect breakpoints in different services. **Tools > GBL > Stop Debugging
Services** stops the group and preserves independently launched sessions.

## Standalone CLI

In a trusted GBL application the status widget and annotation checks can trigger
automatic setup. Unless a path is pinned, the plugin searches `PATH`, `GOBIN`
and the `bin` directories of `GOPATH`. It verifies package identity with
`go version -m` before running a candidate and rechecks replaced binaries.
An existing standalone CLI is reused without a version upgrade.

When no standalone CLI is found, the plugin runs the following command with
workspace mode disabled and project build flags cleared.

```sh
go install github.com/gblgo/cli/cmd/gbl@latest
```

This can replace a recognized legacy GBL launcher in the Go install directory.
An unrelated file, directory or link at the destination blocks installation.
Resolve the conflict or configure a verified binary, then reopen the project.
The status bar tooltip shows the path or the setup error.

When the plugin first verifies an existing or newly installed CLI in a Go
bin directory, it automatically adds that directory to your user PATH if missing.
On Windows it updates the user environment. On macOS and Linux it
updates your shell profile (Bash, Zsh, Fish or a sh login profile). Restart
your terminal or GoLand for integrated terminals, then run `gbl -v`.

Pinned executables never change PATH. If the update fails, the plugin reports
the problem and continues using the absolute executable path. It leaves module
dependencies and `.run/` configurations alone and never calls `gbl init`.

## Annotation editing

Type `// @` in a Go line comment above a handler to complete `Get`, `Post`, `Put`,
`Patch`, `Delete`, `Head` or `Options`, with an editable path argument:

```go
// @Get("/hello")
func hello() string {
    return "Hello, GBL!"
}
```

The CLI automatically discovers the entire entry package and eligible subpackages
in the same module. Completion offers `Group` above a package declaration.
It offers no directives above `func main()`, in tests, strings or block comments.
Supported directives and their quoted arguments receive theme-aware highlighting.

Live templates include `gblGet`, `gblPost`, `gblPut`, `gblPatch`, `gblDelete`,
`gblHead`, `gblOptions` and `gblGroup`.

## Microservice annotations

Complete `@Client` or `@Mapper` above an interface. Inside a client, HTTP methods
take a path. Inside a mapper, `@Select`, `@Insert`, `@Update` and `@Delete` take
SQL with named parameters. Above a package function, choose `@BeforeRequest`,
`@Consumer`, `@Async`, `@Worker`, `@Transactional` or `@GlobalTransactional`. On a struct, `@TCC("inventory.reserve")` registers a Seata action with the GBL CLI.

For RocketMQ, use `github.com/gblgo/contrib/mq/rocketmq` and complete
`gbl.mq.rocketmq` in `application.yaml`. Use the matching CLI from source
until v0.2.1 is published. The CLI generates subscriptions for `@Consumer`
handlers. Existing `gbl.cloud.rocketmq` sections retain field completion
for applications pinned to the legacy Cloud Alibaba adapter.

In `application.yaml`, the plugin completes `gbl.cloud.seata.mode` and the related `postgres-dsn`, `saga-config` and `saga-resources` keys.
Completing a name preserves existing arguments, including a Seata timeout.

HTTP handler comments also support `@Operation`, `@Description`, `@Tag`,
`@Param("id", "User number")`, `@Response(200, "Success")` and `@Hidden`.
The Swagger adapter reads `doc` and `example` directly from struct fields.
Use `@Async` for custom task submission and `@Worker` for dedicated consumer
loops. See the [queue example](https://github.com/gblgo/examples/tree/main/microservices/governance/order-service).

Start from `gblClient`, `gblMapper`, `gblConsumer`, `gblTransactional` or
`gblGlobalTransactional`, then adapt the model, SQL and service names. Use the
matching GBL CLI and import the corresponding adapter in the application.
The CLI generates the implementation during build and debug preparation.

## Application commands

| Tools → GBL command | Behavior |
| --- | --- |
| Create Run Configurations | Adds missing launchers and selects the application for Run or Debug |
| Run Application | Runs `gbl run .` in GoLand's Run window |
| Debug Application | Starts a native GoLand debugging session with generated routes |
| Build Application | Builds `app` (`app.exe` on Windows) in the application directory |
| Run Tests | Runs `gbl test ./...` for the chosen application |
| Test Explorer | Opens the native GBL test tree |
| Check Annotations | Checks saved route declarations and reports source diagnostics |

The gutter beside `main` and ordinary Go test functions offers GBL Run and
Debug actions. Native configurations run a preparation task before launch.
The Go tool arguments already contain a stable `-overlay` path before launch.
The preparation task calls `test-source` and refreshes the manifest atomically.
Run and test builds use separate manifests outside the application checkout.

Saved Go source and module changes trigger annotation checks using
`test-source`. They do not start a server or run tests. Diagnostics clear when
inputs change. Fix the first discovery error to see subsequent errors.
The framework checks route conflicts, handler types and binding at startup.

## Test Explorer

Open **Tools → GBL → Test Explorer**. Packages and ordinary `Test` functions are
discovered from saved source; files are loaded lazily without executing tests.
`TestMain`, benchmarks and fuzz targets are not individual entries. Runtime
subtests appear after execution.

Select an application, package, test or discovered subtest and use **Run** or
**Debug**. **Run All** runs all packages, and **Exclude/Include** selects known
remaining leaf tests. Run a parent first to discover its subtests. Normal runs
report pass, fail and skip results through GoLand's native test runner; debugging
is marked **Debugged (no verdict)** rather than passed.

## Development

Use JDK 21 and the Gradle Wrapper. The default build compiles against GoLand
2024.1 and targets Java 17 bytecode and Kotlin 1.9 APIs for builds `241` through
`263.*`. To reuse an extracted 2024.1 SDK, supply `-PgolandHome=/path/to/GoLand`.

```sh
./gradlew --no-daemon buildPlugin
./gradlew verifyPlugin
./gradlew runIde
```

On Windows use `.\gradlew.bat`. The distribution ZIP is under
`build/distributions/`. The [JetBrains Plugin Verifier](https://plugins.jetbrains.com/docs/intellij/verifying-plugin-compatibility.html)
checks binary compatibility against GoLand 2024.1, 2024.2, 2025.2 and 2026.3.1.
Exercise the debugger and native test tree in an IDE before release.

## GitHub Actions publishing

The [publishing workflow](.github/workflows/publish.yml) uses Java 21 and the
committed Wrapper. Manual runs only build a downloadable plugin ZIP artifact.
Publishing a non-prerelease GitHub Release also uploads that build to JetBrains
Marketplace's default channel.

1. For the first publication, run the workflow manually or build locally, then
   upload the distribution ZIP using **Add new plugin** on
   [JetBrains Marketplace](https://plugins.jetbrains.com). The plugin ID is
   `com.github.gblgo`; keep it unchanged for future updates.
2. Create a personal access token in Marketplace's **My Tokens** page using an
   account allowed to update this plugin. Add it as the repository Actions secret
   `JETBRAINS_MARKETPLACE_TOKEN`. GitHub organization ownership alone does not
   grant Marketplace publishing permission.
3. For each update, increase `version` in `build.gradle.kts` and publish a GitHub
   Release tagged `v<version>`, for example `v0.1.1`. The workflow rejects tags
   that do not match the built ZIP. Gradle patches the distribution's plugin
   descriptor with this version automatically.

Commits, tag pushes and draft releases do not publish. Prereleases only build an
artifact and must also match the plugin version. Manual runs need no Marketplace
token. Marketplace review still applies after upload; availability is not
immediate. Never commit tokens or private signing keys.

The workflow uploads the standard `buildPlugin` ZIP without author signing;
JetBrains Marketplace adds its own signature. See the
[official publishing guide](https://plugins.jetbrains.com/docs/intellij/publishing-plugin.html)
for initial publication and signing details.

## License

MIT
