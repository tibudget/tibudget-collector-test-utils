# JavaScript plugins in the simulator

The simulator accepts an unpacked plugin directory with the package structure
used by the Android application:

```text
collector/
├── main.js
├── manifest.json
├── logo.png
└── _locales/
    ├── en/messages.json
    └── fr/messages.json
```

No ZIP installation, Java service or JavaScript-to-Java compilation is needed.
The plugin is read from its directory; a new collect reads `main.js` again.
Restart the simulator after changing the manifest, translations or icon.
Paths, including symbolic link targets, must remain inside the plugin directory.

## Launch

Use Java 21. From the test-utils repository:

```sh
./simulate --plugin-dir /path/to/collector
```

On Linux and macOS, this launcher compiles the project and prepares the classpath
before each run, including after `mvn clean`. It stops if Maven fails.
Set `JAVA_HOME` to select the same Java 21 JDK for Maven and the simulator.

On Windows, prepare the classpath with Maven, then launch Java with `;` as the separator:

```bat
mvnw.cmd test-compile dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile=target/simulator-classpath.txt
set /p SIMULATOR_CLASSPATH=<target\simulator-classpath.txt
java -cp "target/classes;%SIMULATOR_CLASSPATH%" com.tibudget.test.simulator.TibuSimulator --plugin-dir C:\path\to\collector
```

The classpath includes the API that this library declares as `provided`.
Node.js is not needed to run a plugin.
If you use npm packages or additional source modules, bundle them into `main.js`
first; the runtime exposes `tibu` and the compatibility alias `linkedom`, not Node.js module resolution.

The existing Java collector launch path still uses `ServiceLoader`; headless
commands also retain `--collector com.example.MyCollector`.

## Manifest and translations

```json
{
  "sdk_version": "0.1.0",
  "version": "1.0.0",
  "author": "Tibu",
  "default_locale": "en",
  "host_permissions": ["example.test"],
  "inputs": [
    {"name": "login", "type": "STRING", "maxLength": 254, "order": 1},
    {"name": "password", "type": "STRING", "password": true, "order": 2},
    {"name": "withOtp", "type": "BOOLEAN", "required": false, "defaultValue": false, "order": 3}
  ]
}
```

`sdk_version` is a required, nonempty string that declares the plugin SDK version.
It replaces the former `manifest_version` property. The simulator SDK is selected
with `tibu.collector.sdk.version` in `pom.xml`.

`main.js`, `logo.png` and the message paths are fixed. There is no entry point,
logo path or technology field. Messages are flat JSON maps with string values,
using the Java collectors' existing keys:

```json
{
  "title": "Example",
  "description": "Example collector",
  "form.label.login": "Login",
  "form.label.password": "Password",
  "form.tooltip.login": "Your account identifier"
}
```

Message lookup falls back per key: full display locale, language, then
`default_locale`. The default locale's messages file is required.

The form understands `required` (default true), `size`, `maxLength`, `order`,
`password`, `fieldset`, `hideFieldset` and `showFieldset`. Boolean fields control
the visibility of fieldsets in the same way as Java `@Input` declarations.
Inputs are ordered by `order` (default -1), retaining declaration order for ties.

| Manifest type | Input value |
| --- | --- |
| `STRING` | String; password fields are masked |
| `INTEGER` | Integer within the signed 32-bit range |
| `BOOLEAN` | Boolean |
| `CHOICE` | String from the nonempty `choices` array; shown as a dropdown |
| `DATE` | Epoch milliseconds; entered as a number in the desktop form |
| `FILE` | Explicit host file path in the form or input JSON; passed to JS as an opaque reference |
| `ACCOUNT` | Account DTO object; entered as JSON in the desktop form |

`defaultValue` uses the corresponding JSON type and is applied when a value is
not supplied. FILE and ACCOUNT inputs cannot declare non-null manifest defaults.
`0` and `false` remain explicit values. Hidden fields do not block
required-field checks. Optional unset values are passed as null.
The collector's optional `validate()` method remains responsible for business
validation. During form validation it receives empty previous state and providers
that reject calls: do not perform HTTP or OTP requests in `initialize()` or
`validate()`. Perform those operations in `collect()`.

## Collector contract

```javascript
import { parseHTML } from 'tibu';
import { ParameterError } from 'tibu';

export default class ExampleCollector {
  initialize(context) {
    this.context = context;
    this.settings = context.settings;
    this.accounts = context.previousAccounts;
  }

  validate() {
    return []; // Message DTOs: type, messageKey, optional fieldName/messageArguments.
  }

  async collect() {
    const { configuration, internetProvider } = this.context;
    if (!configuration.login) {
      throw new ParameterError('login', 'error.login.required');
    }
    const response = await internetProvider.get('https://example.test/account');
    const { document } = parseHTML(response.body);
    this.settings.accountTitle = document.querySelector('h1').textContent;
    this.progress = 100;
    return true;
  }
}
```

The default export may be a class or an object. Both `initialize(context)` and
`collect()` are required. Lifecycle methods may be asynchronous. `collect()` must
return a boolean: true when complete, false when a later collect must resume.
No `fetch`, Node.js APIs or browser window are supplied. Use the provider API for
network and files, and LinkeDOM for DOM parsing and CSS selectors.

The context contains:

- `configuration`: manifest inputs, including defaults.
- `internetProvider`, `counterpartyProvider`, `otpProvider`, `pdfToolsProvider`.
- `settings`: string map restored from the previous collect.
- `previousAccounts`, `previousRecurringPayments`: API DTO arrays.
- `isStopRequested()`: cooperative stop flag.

Every provider method returns a Promise and must be awaited:

```javascript
await internetProvider.get(url, headers = null);
await internetProvider.post(url, body, contentType, headers = null);
await internetProvider.downloadFile(url, headers = null, forceContentType = null);
await internetProvider.downloadFile(url, headers, forceContentType, body, bodyContentType);
await counterpartyProvider.find(key, stringOrNumber);
await otpProvider.getCode('SMS', keyword, pattern, prompt); // SMS, EMAIL, TOTP
await pdfToolsProvider.extractText(downloadResponse.body);
```

Responses and DTOs have the fields documented by the Tibu API. Dates cross the
bridge as epoch milliseconds, enum values as their exact API names, and files as
`tibu-file:...` references. Download references can be passed to PDF extraction
or returned in DTO file fields. Plugins cannot supply arbitrary host file paths.
Use the app's SDK contract for field names and lifecycle conventions.

The runtime reads synchronous getters (`getAccounts()`, `getTransactions()`,
`getRecurringPayments()`, `getSettings()`, `getConfigurationName()`,
`getConfigurationIdHash()`, `getProgress()`, `getOpenIdJSONConfiguration()`,
`getDatadomeClientId()`) or the corresponding properties (`accounts`,
`transactions`, `recurringPayments`, `settings`, `configurationName`,
`configurationIdHash`, `progress`, `openIdJSONConfiguration`, `datadomeClientId`).
Getters must not return Promises. DTO lists default to empty, settings to the
initial map, progress to 0, and metadata to null. Progress must be an integer
between 0 and 100; settings must contain strings.

The `tibu` module uses `tibudget-collector-sdk` and exports `CollectorUtils`,
`NextJSUtils`, `DOMParser`, `parseHTML` and `SDK_VERSION`. LinkeDOM is bundled
inside the SDK. Existing imports of `DOMParser` and `parseHTML` from `linkedom`
use the same parser through a compatibility alias. The simulator also keeps the earlier helper imports
`md5`, `hash`, `nameUUIDFromString`, `maskEmail` and `encodeForm` as aliases for
`CollectorUtils` methods. Error exports include `CollectError`, `AccessDeny`, `ConnectionFailure`,
`TemporaryUnavailable` and `ParameterError`. Their constructors take a message
key and optional arguments; `ParameterError` takes a field name before the key.
Provider failures preserve these error names. An optional
`initConnection(callbackUriString)` returns a title, but interactive OpenID
sign-in is not implemented for JavaScript in this simulator.

## Headless runs and replay

On Linux and macOS, use the same launcher with `--headless`:

```sh
./simulate --headless describe --plugin-dir /path/to/collector

./simulate --headless run --plugin-dir /path/to/collector --inputs /private/inputs.json --workspace target/js-check --record

./simulate --headless replay --plugin-dir /path/to/collector --inputs /private/inputs.json \
  --scenario /private/scenario --workspace target/js-replay --fresh
```

`describe` reads metadata, messages and the icon location without executing the
plugin. An empty starter can be inspected this way; it cannot collect until its
lifecycle methods are implemented. Input defaults and passwords are not printed.

The existing `--counterparties`, `--otp-env`, `--saved-inputs`, `--stop-after`,
`--fail-at`, `resume-check` and result comparison options also work with
`--plugin-dir`. See [automated collector checks](agent-tools.md).

Each plugin directory gets a separate workspace and encrypted-input key based
on its canonical path. State and cookies can be resumed using the same workspace.
Moving the plugin directory changes its default workspace and saved-input key.

## Runtime parity and limits

This module remains Java 21 and Maven. It uses `quickjs-kt-jvm:1.0.5`, the desktop
JNI variant of the app's QuickJS binding. Maven downloads the published
[`@tibudget/collector-sdk`](https://www.npmjs.com/package/@tibudget/collector-sdk)
package, whose standalone script already includes LinkeDOM. There is no separate
DOM script or simulator implementation of the JavaScript lifecycle or utilities.

Set the desired published version in `pom.xml`:

```xml
<tibu.collector.sdk.version>0.1.0</tibu.collector.sdk.version>
```

Then run `mvn verify` and restart the simulator. You can also select a version
for one build with `mvn -Dtibu.collector.sdk.version=0.1.0 verify`.
The version must contain the standalone script and the runtime exports used here.
An unavailable version fails the build; Maven does not fall back to another SDK.
Keep the selected SDK version synchronized with Android.

During `generate-resources`, Maven downloads the versioned npm archive into
`target/collector-sdk/<version>/` and prepares the bundle under
`target/generated-resources/collector-sdk/`. Downloads are reused until
`mvn clean` removes this cache. A clean build needs access to the npm registry.
No Node.js, npm installation or local SDK checkout is required to build or run
this project. The JAR includes the script under `javascript/` and the SDK license,
third-party notices and npm package metadata under `META-INF/tibu-collector-sdk/`.

Do not edit generated SDK files. Change SDK behavior in the
`tibudget-collector-sdk` source project, publish a new npm version, then select
that version here. SDK updates never write generated files into `src/`.

The bundled SDK also preserves JavaScript error stacks and explicit `cause`
chains (up to eight levels) for diagnostics. This behavior is implemented in
the source SDK project. Simulator exception logs include script locations such as `main.js`
as suppressed exceptions while preserving API error types and translated messages.
Request headers, bodies and configuration values are not added to these diagnostics.

The Java host implements the SDK's `runtimeTools.randomUUID()`,
`runtimeTools.startOfDay(date, timeZoneId)` and `runtimeTools.sleep(milliseconds)`.
Dates use the Java timezone database; delays accept integers from 0 to 60000 and
suspend through Kotlin coroutines, allowing cancellation without blocking the
JavaScript thread. Native HTTP, OTP, PDF and DTO handling remain in Java.

SDK 0.1.1 adds `pdfToolsProvider.createFile(base64)`. It validates a standard base64
PDF (header and decoded size up to 50 MiB), creates a temporary file and returns an
opaque capability for text extraction and attachments. Unused created files are
removed on close; files returned in DTOs remain available for import. The desktop
bridge adapts this operation while its pinned Java API predates the default
`PDFToolsProvider.createFile(String)` method in API 0.70-SNAPSHOT.
The SDK 0.1.1 archive is currently built locally; npm publication is a separate step.

The desktop host resolves native calls without a payload, then reads each JSON
response through a synchronous binding. This avoids a `quickjs-kt` 1.0.5 JNI
leak when strings are passed directly to asynchronous promise resolvers. HTTP
and delay calls still suspend normally, and concurrent calls keep separate
response references. A native regression test transfers 96 MB of synthetic
responses within the unchanged 64 MiB limit.

All native access runs on one dedicated daemon thread. A runtime is closed after
each collect or form validation. The last complete lifecycle snapshot supplies
UI and result getters after it closes. Memory is limited to 64 MiB and stack to
512 KiB, matching the app. Stop is cooperative: the runtime delivers the optional
`stop()` hook after provider calls and lifecycle calls. A synchronous infinite
loop cannot be interrupted by this pinned binding. A CLI timeout can exit the
process; it does not safely terminate such a loop in a reusable JVM.

As with Java collectors, the simulator's InternetProvider does not enforce the
app's domain restrictions. Declared `host_permissions` describe the plugin's
requirements; simulator success does not verify those restrictions or store
publication policies.

## Download diagnostics

The Java HTTP provider logs each download with its request number, HTTP method
and host. Live responses include the HTTP status, received content type,
declared byte count, whether the final URL changed, and the saved byte count.
The received content type is logged even when `forceContentType` sets the file
extension. Failures include the current step and the original Java exception
with its causes, before the plugin can replace it with a general error.
Replay downloads log their HTTP status and any Java failure as well.
Request paths, query values, headers and bodies are not added to these messages.

Unexpected JavaScript input validation failures are logged with their full Java
exception, causes and available JavaScript stack before the form displays the
validation error. Normal validation messages remain in the form.


### Generic temporary files (SDK 0.1.2)

`PDFToolsProvider.createFile(base64)` also accepts non-PDF bytes, including UTF-8 text
attachments. The host decodes standard base64 without a data URL prefix, enforces
50 MiB and returns an opaque reference to a temporary file. It does not infer or
convert a document format; the file DTO must declare the real MIME type. Only PDF
content can be passed to `extractText`. Unused created files are cleaned up on close;
returned attachments remain available for import. The 0.1.1 local archive remains
unchanged for PDF-only consumers. SDK 0.1.2 is built locally and not published.
