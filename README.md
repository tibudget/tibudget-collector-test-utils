# Tibu Collector Test Utils

Java tools for developing and testing [Tibu collectors](https://github.com/tibudget/tibudget-api).
Record a real HTTP scenario once, replay it without a network connection, and compare
accounts, transactions and recurring payments with a JSON reference.

This library runs in your development and test environment. Add it with Maven
`test` scope so it is not included in the collector delivered to the application.
It does not reproduce the application's sandbox or domain restrictions.

## Requirements and installation

Use **Java 21** and **Maven 3.9 or later**. The build uses the public
`com.github.tibudget:tibudget-api:0.69` API with `provided` scope. Your collector
must declare its own compatible API dependency; do not add two copies of the API
under different Maven group IDs.

For JitPack, add this repository and dependency to your collector's `pom.xml`:

```xml
<repositories>
    <repository>
        <id>jitpack.io</id>
        <url>https://jitpack.io</url>
    </repository>
</repositories>

<dependencies>
    <dependency>
        <groupId>com.github.tibudget</groupId>
        <artifactId>tibudget-collector-test-utils</artifactId>
        <version>GIT_TAG_OR_COMMIT</version>
        <scope>test</scope>
    </dependency>
    <dependency>
        <groupId>org.junit.jupiter</groupId>
        <artifactId>junit-jupiter</artifactId>
        <version>5.13.4</version>
        <scope>test</scope>
    </dependency>
</dependencies>
```

Replace `GIT_TAG_OR_COMMIT` with a tag or commit containing these changes.
`0.14-SNAPSHOT` is the current source version, not a promise that a JitPack release
already exists. To try a local build first, run `mvn install` here and use
`com.tibudget:tibudget-collector-test-utils:0.14-SNAPSHOT` in your collector.

## JavaScript plugins

The same simulator also runs an unpacked JavaScript plugin directory. It reads
`main.js`, `manifest.json`, `logo.png` and `_locales/<locale>/messages.json`
automatically. No Java service declaration or Node.js runtime is needed.

The SDK and its bundled LinkeDOM parser come from the published npm package
`@tibudget/collector-sdk`. Set `tibu.collector.sdk.version` in `pom.xml` to choose
its version, then run `mvn verify` and restart the simulator. Maven downloads and
packages it automatically; Node.js, npm and a local SDK checkout are not needed.
The npm archive is cached under `target/collector-sdk/` until `mvn clean`.
See [SDK version and runtime details](docs/javascript-plugins.md#runtime-parity-and-limits).

From this repository on Linux or macOS, launch the desktop simulator with your plugin:

```sh
./simulate --plugin-dir /path/to/collector
```

The launcher uses the Maven wrapper to compile the project and prepare all dependencies,
including JavaFX and the API, before starting Java. It also works after `mvn clean`.
Use Java 21; set `JAVA_HOME` to select the same JDK for Maven and the simulator.

Open **Settings** to enter the manifest inputs, then start a collect. The simulator
uses its existing HTTP inspector, cookies, HAR recording, OTP dialog, counterparty
lookup and PDF provider. Java collectors keep their existing launch command.

For metadata inspection without a window or execution:

```sh
./simulate --headless describe --plugin-dir /path/to/collector
```

See [JavaScript plugins](docs/javascript-plugins.md) for the lifecycle, providers,
input formats and headless commands. A skeleton that only exports an empty class
can be inspected, but must implement `initialize(context)` and `collect()` before
it can perform a collect.

## Packages and migration

Implementation names start with the interface name, followed by the implementation detail:
`InternetProviderOkHttp`, `CookieJarPersistent`, `OTPProviderConsole` and `PDFToolsProviderPDFBox`.

| Package | Purpose |
| --- | --- |
| `com.tibudget.test` | Public test providers, result checks and JSON settings storage |
| `com.tibudget.test.runner` | Collect execution, inputs, saved state and resume checks |
| `com.tibudget.test.scenario` | HAR scenario reading, audit and copies |
| `com.tibudget.test.diagnostics` | Masking secrets in diagnostic text |
| `com.tibudget.test.javascript` | JavaScript package metadata, QuickJS runtime and provider bridge |
| `com.tibudget.test.cli` | Command-line arguments and JSON responses |
| `com.tibudget.test.simulator` | JavaFX desktop window and HTTP previews |

When updating from an earlier version, replace `OkHttpInternetProvider` with
`InternetProviderOkHttp`, `AdvancedCookieJar` with `CookieJarPersistent`, and
`StringMapSerializer` with `JsonSettingsStore`. The CLI main class is now
`com.tibudget.test.cli.CollectorCli`. Update imports, launch commands and the Maven
dependency together. The desktop main class remains `com.tibudget.test.simulator.TibuSimulator`.

HAR recordings, state JSON, encrypted inputs and serialized cookies keep their existing formats.
`SerializableCookie` keeps its class name and package so saved cookie files still load.

## Record and replay

Configure one provider per scenario, before the first request. Requests in a
scenario must run in sequence. A custom `OkHttpClient` is optional.

```java
import com.tibudget.test.InternetProviderOkHttp;

var recording = new InternetProviderOkHttp()
        .htmlDir("target/http-html")
        .harDir("target/http-har")
        .downloadDir("target/downloads")
        .cookiesFile("target/local/cookies.bin")
        .rateLimiter(2); // Requests per second.

// Pass recording to your collector's init(...), then run collect().
// The getter returns the actual dated session directory.
var scenarioDirectory = recording.getHarDir();

var replay = new InternetProviderOkHttp().replayDir(scenarioDirectory);
// Initialize a fresh collector with replay, then run collect().
replay.assertReplayComplete();
```

The second collect uses recorded responses, without network requests or rate
limiting. `assertReplayComplete()` fails if recorded requests remain unused.
See [the scenario guide](docs/scenarios.md) for the complete record/test workflow,
initial settings, result checks and replay limits.

| Configuration | Behavior |
| --- | --- |
| `htmlDir(File or String)` | Save readable response bodies for debugging. |
| `harDir(File or String)` | Save one HAR 1.2 file per provider call, including downloads. |
| `downloadDir(File or String)` | Set the download output directory; default: `target/downloads`. |
| `cookiesFile(File or String)` | Install a persistent `CookieJarPersistent`; create its parent directory. |
| `replayDir(File or String)` | Read an existing session directory and skip all network calls. |
| `stopAfterRequest(int, Runnable)` | During replay, call `collector::stop` after the selected successful response (numbered from one). |
| `rateLimiter(double or RateLimiter)` | Set requests per second, or share a limiter across providers; default: 2. |
| `okHttpClient(OkHttpClient)` | Replace the client; set it before `cookiesFile`. A constructor also accepts a client. |

Recording is disabled unless an HTML or HAR base directory is set.
Each base gets a `yyyy-MM-dd_HH-mm-ss_SSS` session subdirectory. If that name
exists, `_1`, `_2`, etc. is added. The same provider reuses its session when
HTML and HAR have the same base. With different bases, suffixes are chosen
independently. There is no UUID in directory names.

`getHtmlDir()` and `getHarDir()` return the actual session directories.
`getDownloadDir()`, `getCookiesFile()` and `getReplayDir()` return the configured
paths. Unset optional paths are `null`. Passing `null` to `htmlDir` or `harDir`
disables that format. Setting `replayDir` takes priority over recording.

The default client follows redirects and keeps cookies in memory. A supplied
client keeps its own options and cookie jar. `cookiesFile` replaces that jar on
a copy of the client's configuration. Replacing the client later clears the
provider's cookies-file setting.

## Compare collect results

```java
import com.tibudget.test.CollectorResultJson;
import java.io.File;

File reference = new File(recording.getHarDir(), "collect-result.json");

// After the real collect, when creating or updating the scenario:
CollectorResultJson.save(reference, collector);

// After the offline collect, in the automated test:
CollectorResultJson.assertMatches(reference, offlineCollector);
replay.assertReplayComplete();

// Get JSON without writing a file, or keep the original UUIDs:
String json = CollectorResultJson.toJson(collector);
String rawJson = CollectorResultJson.toJson(collector, false);
```

The reference contains `accounts`, `transactions` and `recurringPayments`, with
nested DTOs, sorted object keys, UTC dates and explicit null values. List order
is preserved. Attached files are included as base64 content, so temporary paths
can change between runs. Reading a missing attachment fails serialization.

By default, account UUIDs use `UUID.nameUUIDFromBytes` with UTF-8 `account:<id>`;
recurring-payment UUIDs use `recurringPayment:<id>`. A shared ID such as `4`
therefore produces different UUIDs for these two types. Exact references to the
old UUIDs are replaced throughout the JSON, including metadata keys and values.
Stable `id` fields and `counterpartyUuid` fields are preserved. DTOs are never
modified. Missing/blank IDs or conflicting mappings for one old UUID fail with
`IllegalArgumentException`. IDs must identify entities unambiguously within
each result type, including recurring payments across accounts, when using this
ID-only normalization.

`save` and `assertMatches` use the same normalization; both also accept a final
`boolean` to disable it. `assertMatches` ignores JSON whitespace and object key
order, but reports different data as a JUnit assertion failure. It never creates
or updates the reference. Settings, credentials and collector configuration are
not included. Dates, counterparty UUIDs and all other business data still need
to be repeatable; see [the scenario guide](docs/scenarios.md#make-the-test-repeatable).

## Other tools

| Class | Purpose |
| --- | --- |
| `CookieJarPersistent` | In-memory cookies with optional local file persistence. `clear()` also saves the empty jar. |
| `JsonSettingsStore` | Save/load collector settings as UTF-8 JSON. Missing, unreadable or malformed files load as an empty map. |
| `OTPProviderConsole` | Read an OTP interactively during manual development. Use a fixed provider in automated tests. |
| `PDFToolsProviderPDFBox` | Extract text from PDFs with PDFBox; does not provide OCR for scanned images. |

HAR, HTML, cookie files, result JSON and settings may contain personal data or
login tokens. Use synthetic or redacted test data before committing a scenario.
Cookie files use Java serialization: only load files you created and trust.

Diagnostic views and logs mask sensitive fields and remembered secret values.
Values made only of digits are not remembered for global masking, so ordinary
numbers such as recurrence intervals stay visible. Sensitive fields such as
`password`, `token` and `otp` remain masked by name, including numeric values.

## Build and contribute

```sh
mvn verify
```

The tests use synthetic data and do not require a bank account, credentials or a
running HTTP service. Dependency downloads still need network access on a fresh
machine. The build produces the library JAR, sources JAR and Javadoc JAR under
`target/`. See [contributing and release instructions](CONTRIBUTING.md).

Licensed under the [MIT License](LICENSE).


## JitPack build

JitPack uses Java 21 and the Maven Wrapper to run the tests and install the JAR,
sources, and Javadoc. The wrapper pins Maven 3.9.16 because the build plugins
require a newer Maven than the default JitPack image provides.

Run the same build locally with `./mvnw -B -ntp install`.
After publishing build changes, use a new tag containing them; an existing tag
still points to its original build configuration.

For a recording interrupted after request 45, configure `replay.stopAfterRequest(45, collector::stop)` before running the collect. Check that `collect()` returns `false`, then compare the saved partial result and call `assertReplayComplete()`. The selected response is returned normally; this requests a graceful stop rather than throwing a network error.

## Desktop simulator

Run `mvn test-compile exec:exec@simulate` from a collector with the simulator launch
configured. The interface follows the system display language: French for French locales,
English otherwise. Collector messages use the collector’s own translations; technical logs keep
their original text. The collector logo fits a 72 × 72 area without padding or a border,
including upscaling smaller images while keeping their proportions.

The simulator uses the Tibu background and triangle application icon. The About dialog shows
the Tibu icon. These assets are packaged with the simulator; PNG copies of the background and
the SVG icon allow JavaFX to load them directly. The original icon SVG is kept alongside its PNG copy.

**Collect** resumes the local session; **Collect from scratch** resets cookies
and collect state. **Collect & Record** resumes the session and records HAR files in
`target/com/tibudget/test/<collector-class>/scenarios/<dated-scenario>/`.
The red status and blinking indicator show when recording is active. After completion, a pause, a stop or an
error, a highlighted banner below the controls shows the scenario name and opens its folder.
Recording only includes requests made during that run; a resumed session can
start after login. HAR files can contain credentials and personal data and are
not encrypted or redacted. Keep them local or redact them before sharing.

The **About** button explains the controls, local storage paths, recording,
input encryption and inspector limits. It stays available during a collect.

Validated input settings, including login and password, are saved automatically
under `~/.config/tibudget/simulator/`, separately for each collector class. They
are restored and validated at startup, without another login form. Values use
AES-256-GCM with a new random nonce on every save and a local `settings.key`.
The dedicated directory is restricted to its owner (`700`); keys and encrypted
files use `600`. Storage requires POSIX permissions; if encryption, permissions
or decryption fails, the simulator reports it and lets you enter inputs again.
Settings remain available in memory when saving fails.

The key is outside the repository and survives `mvn clean`. It protects against
accidentally sharing project files, but a process with access to your OS account
can also read the key. This does not encrypt existing cookies, collect state or
HAR files. Delete the collector's `.enc` file to forget its saved inputs; deleting
`settings.key` makes every saved input file unreadable. Collect from scratch keeps
saved input settings.

## Automated checks

Use the [headless tools](docs/agent-tools.md) to run or record a collect, replay HAR
scenarios offline, request a graceful stop, validate DTOs, compare results, test
every stop/resume boundary and prepare scenario copies for review. Run
`com.tibudget.test.cli.CollectorCli help` with your collector test classpath,
or pass `--headless` and a command to `TibuSimulator`. The desktop launch is unchanged.

### Preview an HTTP HTML response

In **HTTP requests**, select a request, choose **Inspect exchange**, then open
**Preview**. This tab formats JSON responses and renders captured,
redacted response using JavaFX WebView. It does not fetch the current website or
share the collector session with a browser. Scripts, navigation, forms and external
resources are disabled; inline styles are preserved. The HTML page title is shown even when its body is empty. **Open URL in browser**
opens a GET URL in your default browser using its own session. This button is
disabled for other methods and URLs containing masked authentication values.
The inspector captures up to 8 MiB of decoded response content. A truncation notice
is shown only when the response exceeds this limit. Previously captured responses
remain truncated; run the collect again to capture them with the new limit. Previews remain
in memory and no separate HTML snapshot is written to disk.
