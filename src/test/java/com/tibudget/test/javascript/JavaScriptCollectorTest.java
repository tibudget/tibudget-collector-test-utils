package com.tibudget.test.javascript;

import com.google.gson.*;
import com.tibudget.api.*;
import com.tibudget.api.exceptions.*;
import com.tibudget.dto.AccountDto;
import com.tibudget.test.*;
import com.tibudget.test.cli.CollectorCli;
import com.tibudget.test.runner.CollectorInputs;
import com.tibudget.test.runner.HeadlessCollectRunner;
import okhttp3.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.*;

import static org.junit.jupiter.api.Assertions.*;

class JavaScriptCollectorTest {
    @TempDir Path temporary;

    @Test
    void createsInlinePdfCapabilitiesAndCleansOnlyUnusedFiles() throws Exception {
        byte[] content;
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument(); var bytes = new ByteArrayOutputStream()) {
            document.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            document.save(bytes);
            content = bytes.toByteArray();
        }
        Path directory = plugin("""
                export default {
                  initialize(context) { Object.assign(this, context); },
                  async collect() {
                    const file = await this.pdfToolsProvider.createFile(this.configuration.login);
                    await this.pdfToolsProvider.extractText(file);
                    const unused = await this.pdfToolsProvider.createFile(this.configuration.login);
                    await this.pdfToolsProvider.extractText(unused);
                    const text = await this.pdfToolsProvider.createFile('TmV0ZmxpeCAxNCw5OSDigqw=');
                    let rejected = false;
                    try { await this.pdfToolsProvider.createFile('invalid-base64!'); } catch { rejected = true; }
                    if (!rejected) throw new Error('Invalid PDF accepted');
                    this.transactions = [{ id: 'invoice', accountUuid: 'account', type: 'PURCHASE', state: 'COMPLETED',
                      dateTransaction: 1735689600000, dateValue: 1735689600000, amount: -12, currencyCode: 'EUR',
                      files: [{ type: 'INVOICE', label: 'Synthetic invoice', contentType: 'application/pdf', file },
                        { type: 'INVOICE', label: 'Synthetic text', contentType: 'text/plain', file: text }] }];
                    return true;
                  }
                };
                """);
        List<File> observed = new ArrayList<>();
        File textFile;
        try (JavaScriptCollector collector = new JavaScriptCollectorPackage(directory).createCollector()) {
            collector.init(null, null, null, file -> {
                observed.add(file);
                assertArrayEquals(content, Files.readAllBytes(file.toPath()));
                return new PDFToolsProviderPDFBox().extractText(file);
            }, Map.of(), List.of(), List.of());
            collector.configure(Map.of("login", Base64.getEncoder().encodeToString(content), "password", "synthetic"));
            assertTrue(collector.collect());
            assertEquals(observed.getFirst(), collector.getTransactions().getFirst().getFiles().getFirst().getFile());
            textFile = collector.getTransactions().getFirst().getFiles().get(1).getFile();
        }
        assertEquals(2, observed.size());
        assertTrue(observed.getFirst().isFile());
        assertFalse(observed.get(1).exists());
        assertEquals("Netflix 14,99 €", Files.readString(textFile.toPath(), StandardCharsets.UTF_8));
        Files.delete(textFile.toPath());
        Files.delete(observed.getFirst().toPath());
    }

    @Test
    void releasesLargeProviderResponsesWithinTheNativeMemoryLimit() throws Exception {
        Path directory = plugin("""
                import { CollectorUtils } from 'tibu';
                export default {
                  initialize(context) { this.context = context; this.settings = context.settings; },
                  async collect() {
                    for (let index = 0; index < 48; index++) {
                      const responses = await Promise.all([0, 1].map(offset =>
                        this.context.internetProvider.get(`https://example.test/${index * 2 + offset}`)));
                      for (let offset = 0; offset < responses.length; offset++) {
                        const body = responses[offset].body;
                        if (body.length !== 1000000 + String(index * 2 + offset).length + 2 ||
                            !body.endsWith(`:${index * 2 + offset}é`)) throw new Error('Response mismatch');
                      }
                    }
                    await CollectorUtils.sleep(1);
                    this.settings.responses = '96';
                    return true;
                  }
                };
                """);
        String content = "x".repeat(1_000_000);
        AtomicInteger requests = new AtomicInteger();
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            requests.incrementAndGet();
            String index = chain.request().url().encodedPath().substring(1);
            return new okhttp3.Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ResponseBody.create(content + ":" + index + "é", MediaType.parse("text/plain; charset=utf-8"))).build();
        }).build();
        try (JavaScriptCollector collector = new JavaScriptCollectorPackage(directory).createCollector()) {
            collector.init(new InternetProviderOkHttp(client), null, null, null, Map.of(), List.of(), List.of());
            collector.configure(Map.of("login", "synthetic", "password", "secret"));
            assertTrue(collector.collect());
            assertEquals(96, requests.get());
            assertEquals("96", collector.getSettings().get("responses"));
        }
    }

    @Test
    void reportsMissingManifestPropertiesByName() throws Exception {
        Path directory = plugin("export default class Empty {}");
        Path path = directory.resolve("manifest.json");
        JsonObject original = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        for (String name : List.of("sdk_version", "version", "author", "default_locale", "host_permissions", "inputs")) {
            for (boolean explicitNull : List.of(false, true)) {
                JsonObject manifest = original.deepCopy();
                if (explicitNull) {
                    manifest.add(name, JsonNull.INSTANCE);
                } else {
                    manifest.remove(name);
                }
                Files.writeString(path, manifest.toString());
                IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new JavaScriptCollectorPackage(directory));
                assertEquals("Plugin manifest.json is missing required property '" + name + "'", failure.getMessage());
            }
        }
    }

    @Test
    void reportsInvalidManifestStructureAndVersion() throws Exception {
        Path directory = plugin("export default class Empty {}");
        Path path = directory.resolve("manifest.json");
        JsonObject original = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        for (String document : List.of("[]", "null", "1")) {
            Files.writeString(path, document);
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new JavaScriptCollectorPackage(directory));
            assertEquals("Plugin manifest.json must contain a JSON object", failure.getMessage());
        }
        for (String version : List.of("1", "true", "[]", "{}", "\"\"", "\" \"")) {
            JsonObject manifest = original.deepCopy();
            manifest.add("sdk_version", JsonParser.parseString(version));
            Files.writeString(path, manifest.toString());
            assertThrows(IllegalArgumentException.class, () -> new JavaScriptCollectorPackage(directory));
        }
        original.addProperty("manifest_version", 1);
        Files.writeString(path, original.toString());
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new JavaScriptCollectorPackage(directory));
        assertEquals("Unknown plugin manifest.json properties: manifest_version", failure.getMessage());
    }

    @Test
    void loadsManifestMessagesAndInputsWithoutStartingTheCollector() throws Exception {
        Path directory = plugin("export default class Empty {}");
        Files.createDirectories(directory.resolve("_locales/fr"));
        Files.writeString(directory.resolve("_locales/fr/messages.json"), "{\"title\":\"Titre\"}");
        JavaScriptCollectorPackage plugin = new JavaScriptCollectorPackage(directory);
        assertEquals("Titre", plugin.messages(Locale.FRANCE).getString("title"));
        assertEquals("Login", plugin.messages(Locale.FRANCE).getString("form.label.login"));
        CollectorInputs inputs = new CollectorInputs(plugin::createCollector, plugin.messages(Locale.ENGLISH));
        assertEquals(List.of("login", "password", "withOtp", "region"), inputs.properties().stream().map(CollectorInputs.Property::name).toList());
        assertEquals(List.of("FR", "GB"), inputs.properties().getLast().choices());
        assertEquals(false, inputs.properties().get(2).defaultValue());
        assertEquals(directory.resolve("logo.png").toRealPath(), plugin.resource("logo.png"));
        assertNotEquals(plugin.identity(), new JavaScriptCollectorPackage(plugin("export default {};")).identity());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertEquals(0, CollectorCli.execute(new String[]{"describe", "--plugin-dir", directory.toString()}, new PrintStream(output)));
        JsonObject description = JsonParser.parseString(output.toString(StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals("JAVASCRIPT", description.get("technology").getAsString());
        assertEquals(4, description.getAsJsonArray("inputs").size());
    }

    @Test
    void validatesWithSharedSdkUtilitiesAndRunsNativeRuntimeTools() throws Exception {
        Path directory = plugin("""
                import { CollectorUtils, NextJSUtils, SDK_VERSION, md5, hash, nameUUIDFromString, maskEmail, encodeForm } from 'tibu';
                const counterpartyUuid = nameUUIDFromString('tibu:maison-demo');
                export default class Collector {
                  initialize(context) {
                    this.context = context;
                    this.settings = context.settings;
                  }
                  validate() {
                    this.settings.uuid = counterpartyUuid;
                    this.settings.digest = md5('abc');
                    this.settings.classDigest = CollectorUtils.md5('abc');
                    this.settings.sdkVersion = SDK_VERSION;
                    this.settings.contextSdkVersion = this.context.sdkVersion;
                    this.settings.nextJsChannels = String(NextJSUtils.extractNextFlightPushes(null).size);
                    this.settings.hash = hash('abc');
                    this.settings.masked = maskEmail('synthetic@example.test');
                    this.settings.form = encodeForm({ note: 'a b~!*', empty: null });
                    return [];
                  }
                  async collect() {
                    const tools = this.context.runtimeTools;
                    this.settings.randomUuid = await CollectorUtils.randomUUID();
                    this.settings.nextUuid = await tools.randomUUID();
                    this.settings.startOfDay = String(await CollectorUtils.startOfDay('2026-03-29', 'Europe/Paris'));
                    await CollectorUtils.sleep(5);
                    return true;
                  }
                }
                """);
        JavaScriptCollectorPackage plugin = new JavaScriptCollectorPackage(directory);
        Map<String, Object> values = Map.of("login", "synthetic", "password", "synthetic");
        new CollectorInputs(plugin::createCollector, null).validate(values);
        try (JavaScriptCollector collector = plugin.createCollector()) {
            collector.configure(values);
            assertTrue(collector.validate().isEmpty());
            assertEquals("9cf79555-9ec2-364a-884d-b6b1cf01b152", collector.getSettings().get("uuid"));
            assertEquals("900150983cd24fb0d6963f7d28e17f72", collector.getSettings().get("digest"));
            assertEquals(collector.getSettings().get("digest"), collector.getSettings().get("hash"));
            assertEquals(collector.getSettings().get("digest"), collector.getSettings().get("classDigest"));
            try (Reader metadata = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream("/META-INF/tibu-collector-sdk/package.json")), StandardCharsets.UTF_8)) {
                JsonObject sdkPackage = JsonParser.parseReader(metadata).getAsJsonObject();
                assertEquals("@tibudget/collector-sdk", sdkPackage.get("name").getAsString());
                assertEquals(sdkPackage.get("version").getAsString(), collector.getSettings().get("sdkVersion"));
            }
            assertEquals(collector.getSettings().get("sdkVersion"), collector.getSettings().get("contextSdkVersion"));
            assertEquals("0", collector.getSettings().get("nextJsChannels"));
            assertEquals("synthetic@***.**", collector.getSettings().get("masked"));
            assertEquals("note=a+b%7E%21*&empty=", collector.getSettings().get("form"));
            assertTrue(collector.collect());
            UUID uuid = UUID.fromString(collector.getSettings().get("randomUuid"));
            assertEquals(4, uuid.version());
            assertEquals(2, uuid.variant());
            assertNotEquals(uuid.toString(), collector.getSettings().get("nextUuid"));
            assertEquals("1774738800000", collector.getSettings().get("startOfDay"));
        }
    }

    @Test
    void usesTheSdkDomParserForBothTibuAndLegacyImports() throws Exception {
        Path directory = plugin("""
                import { CollectorUtils, DOMParser, parseHTML } from 'tibu';
                import { DOMParser as LegacyDOMParser, parseHTML as legacyParseHTML } from 'linkedom';
                export default {
                  initialize(context) { this.settings = context.settings; },
                  async collect() {
                    if (DOMParser !== LegacyDOMParser || parseHTML !== legacyParseHTML) {
                      throw new Error('DOM imports must use the same SDK parser');
                    }
                    const html = '<html><body><p class="label">A &amp; B</p></body></html>';
                    this.settings.utility = CollectorUtils.parseHTML(html).querySelector('.label').textContent;
                    this.settings.parser = new DOMParser().parseFromString(html, 'text/html').querySelector('.label').textContent;
                    this.settings.parseHtml = parseHTML(html).document.querySelector('.label').textContent;
                    return true;
                  }
                };
                """);
        try (JavaScriptCollector collector = new JavaScriptCollectorPackage(directory).createCollector()) {
            assertTrue(collector.collect());
            assertEquals("A & B", collector.getSettings().get("utility"));
            assertEquals("A & B", collector.getSettings().get("parser"));
            assertEquals("A & B", collector.getSettings().get("parseHtml"));
        }
        assertNotNull(getClass().getResource("/META-INF/tibu-collector-sdk/LICENSE"));
        assertNotNull(getClass().getResource("/META-INF/tibu-collector-sdk/THIRD_PARTY_NOTICES.md"));
    }

    @Test
    void rejectsInvalidRuntimeDelaysAndDates() throws Exception {
        for (String operation : List.of("sleep(-1)", "sleep(60001)", "sleep(1.5)", "sleep('5')", "startOfDay('invalid', 'Europe/Paris')",
                "startOfDay('2026-03-29', 'Invalid/Zone')")) {
            Path directory = plugin("export default { initialize(c) { this.context = c; }, async collect() { await this.context.runtimeTools." + operation + "; return true; } };");
            try (JavaScriptCollector collector = new JavaScriptCollectorPackage(directory).createCollector()) {
                assertThrows(RuntimeException.class, collector::collect, operation);
            }
        }
    }

    @Test
    void runsNativeQuickJsLinkedomAndEveryExistingProvider() throws Exception {
        Path directory = plugin("""
                import { parseHTML, DOMParser } from 'linkedom';
                export default class Collector {
                  initialize(context) {
                    this.context = context;
                    this.settings = context.settings;
                    this.accounts = context.previousAccounts;
                  }
                  validate() { return []; }
                  async collect() {
                    const { internetProvider, counterpartyProvider, otpProvider, pdfToolsProvider, configuration } = this.context;
                    const response = await internetProvider.get('https://example.test/page', { 'X-Test': configuration.login });
                    const document = new DOMParser().parseFromString(response.body, 'text/html');
                    this.settings.title = document.querySelector('#title').textContent;
                    this.settings.fragment = parseHTML('<span>fragment</span>').document.querySelector('span').textContent;
                    this.settings.post = (await internetProvider.post('https://example.test/post', 'payload', 'text/plain')).body;
                    this.settings.counterparty = await counterpartyProvider.find('name', 'shop');
                    this.settings.numericCounterparty = await counterpartyProvider.find('number', 42);
                    this.settings.otp = await otpProvider.getCode(otpProvider.Channel.SMS, null, otpProvider.PATTERN_6_DIGIT, 'Code');
                    const download = await internetProvider.downloadFile('https://example.test/document', null, 'application/pdf');
                    this.settings.reference = download.body;
                    this.transactions = [{ id: 'purchase', accountUuid: this.accounts[0].uuid, type: 'PAYMENT', state: 'COMPLETED',
                      dateTransaction: 1735689600000, dateValue: 1735689600000, amount: -12.5, currencyCode: 'EUR',
                      files: [{ type: 'INVOICE', label: 'Invoice', contentType: 'application/pdf', file: download.body }] }];
                    this.settings.pdf = await pdfToolsProvider.extractText(download.body);
                    const postDownload = await internetProvider.downloadFile('https://example.test/document', null, 'application/pdf', '{}', 'application/json');
                    this.settings.postPdf = await pdfToolsProvider.extractText(postDownload.body);
                    this.settings.region = configuration.region;
                    this.settings.withOtp = String(configuration.withOtp);
                    this.settings.previousDate = String(this.accounts[0].lastUpdate);
                    this.settings.previousRecurring = String(this.context.previousRecurringPayments.length);
                    this.configurationName = 'Synthetic connection';
                    this.configurationIdHash = 'stable';
                    this.progress = 100;
                    return true;
                  }
                }
                """);
        AtomicInteger requests = new AtomicInteger();
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            requests.incrementAndGet();
            String path = chain.request().url().encodedPath();
            String body = path.equals("/page") ? "<h1 id='title'>Example</h1>" : path.equals("/post") ? "posted" : "document";
            return new okhttp3.Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ResponseBody.create(body, MediaType.parse(path.equals("/document") ? "application/pdf" : "text/html"))).build();
        }).build();
        InternetProviderOkHttp internet = new InternetProviderOkHttp(client).downloadDir(temporary.resolve("downloads").toFile());
        AccountDto checkingAccount = new AccountDto(AccountDto.AccountDtoType.PAYMENT, "Checking", "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", "EUR", "Europe/Paris", 0);
        checkingAccount.setLastUpdate(new Date(1_735_689_600_000L));
        JavaScriptCollectorPackage plugin = new JavaScriptCollectorPackage(directory);
        try (JavaScriptCollector collector = plugin.createCollector()) {
            collector.init(internet, new CounterpartyProvider() {
                @Override public String find(String key, String value) { return key + ":" + value; }
                @Override public String find(String key, Double value) { return key + ":" + value; }
            }, (channel, keyword, pattern, prompt) -> {
                assertEquals(OTPProvider.Channel.SMS, channel);
                assertEquals("\\d{6}", pattern);
                return "123456";
            }, file -> {
                assertEquals("document", Files.readString(file.toPath()));
                return "PDF text";
            }, new HashMap<>(Map.of("saved", "yes")), List.of(checkingAccount), List.of());
            new CollectorInputs(plugin::createCollector, null).apply(collector, Map.of("login", "synthetic", "password", "secret"));
            assertTrue(collector.validate().isEmpty());
            assertTrue(collector.collect());
            assertEquals(4, requests.get());
            assertEquals("Example", collector.getSettings().get("title"));
            assertEquals("fragment", collector.getSettings().get("fragment"));
            assertEquals("posted", collector.getSettings().get("post"));
            assertEquals("name:shop", collector.getSettings().get("counterparty"));
            assertEquals("number:42.0", collector.getSettings().get("numericCounterparty"));
            assertEquals("123456", collector.getSettings().get("otp"));
            assertEquals("PDF text", collector.getSettings().get("pdf"));
            assertEquals("PDF text", collector.getSettings().get("postPdf"));
            assertTrue(collector.getSettings().get("reference").startsWith("tibu-file:"));
            assertEquals("1735689600000", collector.getSettings().get("previousDate"));
            assertEquals("0", collector.getSettings().get("previousRecurring"));
            assertEquals("FR", collector.getSettings().get("region"));
            assertEquals("false", collector.getSettings().get("withOtp"));
            assertEquals("yes", collector.getSettings().get("saved"));
            assertEquals(new Date(1_735_689_600_000L), collector.getAccounts().getFirst().getLastUpdate());
            assertEquals(new Date(1_735_689_600_000L), collector.getTransactions().getFirst().getDateTransaction());
            assertEquals("document", Files.readString(collector.getTransactions().getFirst().getFiles().getFirst().getFile().toPath()));
            assertEquals(100, collector.getProgress());
            assertEquals("Synthetic connection", collector.getConfigurationName());
        }
    }

    @Test
    void preservesTypedErrorsAndDoesNotAllowArbitraryHostFiles() throws Exception {
        Path directory = plugin("""
                import { ParameterError } from 'tibu';
                export default {
                  initialize(context) { this.context = context; },
                  validate() { return [{ type: 'ERROR', fieldName: 'login', messageKey: 'invalid.login' }]; },
                  async collect() { throw new ParameterError('login', 'invalid.login', 'argument'); },
                  async initConnection(uri) { return uri; }
                };
                """);
        try (JavaScriptCollector collector = new JavaScriptCollectorPackage(directory).createCollector()) {
            assertEquals("invalid.login", collector.validate().getFirst().getMessageKey());
            assertArrayEquals(new Object[0], collector.validate().getFirst().getMessageArguments());
            ParameterError error = assertThrows(ParameterError.class, collector::collect);
            assertEquals("login", error.getMessages().getAllMessages().getFirst().getFieldName());
            assertEquals("invalid.login", error.getMessage());
            assertEquals("com.tibudget://auth?code=test", collector.initConnection(URI.create("com.tibudget://auth?code=test")));
        }
        Path unsafe = plugin("""
                export default {
                  initialize(context) { this.context = context; },
                  async collect() { await this.context.pdfToolsProvider.extractText('/etc/passwd'); return true; }
                };
                """);
        try (JavaScriptCollector collector = new JavaScriptCollectorPackage(unsafe).createCollector()) {
            collector.init(null, null, null, file -> { fail("Untrusted paths must not reach the provider"); return ""; }, Map.of(), List.of(), List.of());
            assertThrows(IllegalArgumentException.class, collector::collect);
        }
    }

    @Test
    void logsUnexpectedInputValidationFailuresWithTheirCauses() throws Exception {
        Path directory = plugin("""
                export default {
                  initialize(context) {},
                  validate() { throw new TypeError('Validation helper is missing'); },
                  async collect() { return true; }
                };
                """);
        List<LogRecord> records = new ArrayList<>();
        Logger logger = Logger.getLogger(JavaScriptCollector.class.getName());
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(handler);
        try (JavaScriptCollector collector = new JavaScriptCollectorPackage(directory).createCollector()) {
            IllegalStateException error = assertThrows(IllegalStateException.class, collector::validate);
            assertEquals("JavaScript input validation failed", error.getMessage());
            assertEquals("Validation helper is missing", error.getCause().getMessage());
            assertEquals(1, records.size());
            assertSame(error, records.getFirst().getThrown());
            StringWriter log = new StringWriter();
            records.getFirst().getThrown().printStackTrace(new PrintWriter(log));
            assertTrue(log.toString().contains("Validation helper is missing"), log.toString());
        } finally {
            logger.removeHandler(handler);
        }
    }

    @Test
    void preservesJavaScriptLocationsAndCausesInExceptionLogs() throws Exception {
        Path directory = plugin("""
                import { CollectError } from 'tibu';
                function downloadDocument() {
                  const error = new CollectError('Cannot download file', 'document');
                  error.cause = new Error('Unexpected document format');
                  throw error;
                }
                export default {
                  initialize(context) {},
                  async collect() { downloadDocument(); }
                };
                """);
        try (JavaScriptCollector collector = new JavaScriptCollectorPackage(directory).createCollector()) {
            CollectError error = assertThrows(CollectError.class, collector::collect);
            assertEquals("Cannot download file", error.getMessage());
            assertArrayEquals(new Object[]{"document"}, error.getMessages().getAllMessages().getFirst().getMessageArguments());
            StringWriter log = new StringWriter();
            error.printStackTrace(new PrintWriter(log));
            assertTrue(log.toString().contains("downloadDocument"), log.toString());
            assertTrue(log.toString().contains("main.js:"), log.toString());
            assertTrue(log.toString().contains("Unexpected document format"), log.toString());
        }
    }

    @Test
    void replaysFromTheCliAndResumesWithTheExistingRunner() throws Exception {
        Path directory = plugin("""
                import { parseHTML } from 'linkedom';
                export default class Collector {
                  initialize(context) {
                    this.context = context;
                    this.settings = context.settings;
                    this.next = Number(this.settings.next ?? '0');
                    this.progress = this.next * 50;
                  }
                  async collect() {
                    while (this.next < 2) {
                      const response = await this.context.internetProvider.get('https://example.test/item/' + (this.next + 1));
                      this.settings.title = parseHTML(response.body).document.querySelector('h1').textContent;
                      this.settings.next = String(++this.next);
                      this.progress = this.next * 50;
                      if (this.context.isStopRequested()) return this.next === 2;
                    }
                    this.settings.counterparty = await this.context.counterpartyProvider.find('name', 'shop') ?? 'missing';
                    if (this.context.configuration.withOtp) {
                      this.settings.otp = await this.context.otpProvider.getCode('SMS', null, null, null);
                    }
                    return true;
                  }
                }
                """);
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> new okhttp3.Response.Builder()
                .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(ResponseBody.create("<h1>Recorded page</h1>", MediaType.parse("text/html"))).build()).build();
        InternetProviderOkHttp recorder = new InternetProviderOkHttp(client).harDir(temporary.resolve("scenarios").toFile());
        recorder.get("https://example.test/item/1", null);
        recorder.get("https://example.test/item/2", null);
        Path scenario = recorder.getHarDir().toPath();
        Path inputs = temporary.resolve("inputs.json");
        Files.writeString(inputs, "{\"login\":\"synthetic\",\"password\":\"private-password\"}");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Path cliWorkspace = temporary.resolve("cli");
        int exit = CollectorCli.execute(new String[]{"replay", "--plugin-dir", directory.toString(), "--scenario", scenario.toString(),
                "--inputs", inputs.toString(), "--workspace", cliWorkspace.toString()}, new PrintStream(output));
        assertEquals(0, exit, output.toString());
        JsonObject report = JsonParser.parseString(output.toString(StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals(2, report.getAsJsonObject("run").get("requests").getAsInt());
        assertFalse(output.toString().contains("private-password"));
        assertFalse(Files.readString(cliWorkspace.resolve("diagnostics.log")).contains("private-password"));

        Path workspace = temporary.resolve("resumed");
        JsonObject values = JsonParser.parseString(Files.readString(inputs)).getAsJsonObject();
        values.addProperty("withOtp", true);
        JsonObject counterparties = JsonParser.parseString("{\"name\":{\"shop\":\"counterparty-id\"}}").getAsJsonObject();
        JavaScriptCollectorPackage plugin = new JavaScriptCollectorPackage(directory);
        HeadlessCollectRunner runner = new HeadlessCollectRunner(plugin::createCollector);
        InternetProviderOkHttp replay = new InternetProviderOkHttp().replayDir(scenario.toFile());
        HeadlessCollectRunner.Outcome paused = runner.run(new HeadlessCollectRunner.Options(workspace, scenario, false, true, true, 1, 0, 10_000,
                values, counterparties, List.of("123456")), replay);
        assertEquals("PAUSED", paused.status());
        assertEquals(50, paused.progress());
        assertTrue(paused.valid(), paused.toReport().toString());
        HeadlessCollectRunner.Outcome complete = runner.run(new HeadlessCollectRunner.Options(workspace, scenario, false, false, true, 0, 0, 10_000,
                values, counterparties, List.of("123456")), replay);
        assertEquals("COMPLETE", complete.status(), complete.toReport().toString());
        assertEquals(100, complete.progress());
        assertTrue(complete.valid());
        assertEquals(1, complete.otpCodesUsed());
        JsonObject state = JsonParser.parseString(Files.readString(workspace.resolve("state.json"))).getAsJsonObject();
        assertEquals("2", state.getAsJsonObject("settings").get("next").getAsString());
        assertEquals("Recorded page", state.getAsJsonObject("settings").get("title").getAsString());
        assertEquals("counterparty-id", state.getAsJsonObject("settings").get("counterparty").getAsString());
    }

    @Test
    void rejectsInvalidConfigurationAndResourcesOutsideThePlugin() throws Exception {
        Path directory = plugin("export default { initialize() {}, collect() { return true; } };");
        JavaScriptCollectorPackage plugin = new JavaScriptCollectorPackage(directory);
        CollectorInputs inputs = new CollectorInputs(plugin::createCollector, null);
        assertThrows(IllegalArgumentException.class, () -> inputs.validate(Map.of("login", "synthetic")));
        assertThrows(IllegalArgumentException.class, () -> inputs.validate(Map.of("login", "synthetic", "password", "secret", "region", "unknown")));
        Path external = temporary.resolve("external.js");
        Files.writeString(external, "export default {};");
        Files.delete(directory.resolve("main.js"));
        Files.createSymbolicLink(directory.resolve("main.js"), external);
        assertThrows(IOException.class, () -> new JavaScriptCollectorPackage(directory));
    }

    @Test
    void passesExplicitFileInputsToTheExistingPdfProvider() throws Exception {
        Path invoice = temporary.resolve("invoice.pdf");
        try (org.apache.pdfbox.pdmodel.PDDocument document = new org.apache.pdfbox.pdmodel.PDDocument()) {
            org.apache.pdfbox.pdmodel.PDPage page = new org.apache.pdfbox.pdmodel.PDPage();
            document.addPage(page);
            try (org.apache.pdfbox.pdmodel.PDPageContentStream content = new org.apache.pdfbox.pdmodel.PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font.HELVETICA, 12);
                content.newLineAtOffset(40, 700);
                content.showText("Synthetic invoice");
                content.endText();
            }
            document.save(invoice.toFile());
        }
        Path directory = plugin("""
                export default {
                  initialize(context) { this.context = context; this.settings = context.settings; },
                  async collect() {
                    this.settings.text = await this.context.pdfToolsProvider.extractText(this.context.configuration.invoice);
                    this.settings.date = String(this.context.configuration.since);
                    return true;
                  }
                };
                """);
        Path manifestPath = directory.resolve("manifest.json");
        JsonObject manifest = JsonParser.parseString(Files.readString(manifestPath)).getAsJsonObject();
        manifest.getAsJsonArray("inputs").add(JsonParser.parseString("{\"name\":\"invoice\",\"type\":\"FILE\"}"));
        manifest.getAsJsonArray("inputs").add(JsonParser.parseString("{\"name\":\"since\",\"type\":\"DATE\",\"defaultValue\":1735689600000}"));
        Files.writeString(manifestPath, manifest.toString());
        JavaScriptCollectorPackage plugin = new JavaScriptCollectorPackage(directory);
        CollectorInputs inputs = new CollectorInputs(plugin::createCollector, null);
        JsonObject saved = new JsonObject();
        saved.addProperty("login", "synthetic");
        saved.addProperty("password", "secret");
        saved.addProperty("invoice", invoice.toString());
        Map<String, Object> restored = inputs.restore(saved, new com.tibudget.test.diagnostics.DiagnosticRedactor());
        assertEquals(1_735_689_600_000L, inputs.savedValues(restored).get("since").getAsLong());
        try (JavaScriptCollector collector = plugin.createCollector()) {
            collector.init(null, null, null, new PDFToolsProviderPDFBox(), Map.of(), List.of(), List.of());
            inputs.apply(collector, restored);
            assertTrue(collector.collect());
            assertTrue(collector.getSettings().get("text").contains("Synthetic invoice"));
            assertEquals("1735689600000", collector.getSettings().get("date"));
        }
        manifest.getAsJsonArray("inputs").get(4).getAsJsonObject().addProperty("defaultValue", "/etc/passwd");
        Files.writeString(manifestPath, manifest.toString());
        assertThrows(IllegalArgumentException.class, () -> new JavaScriptCollectorPackage(directory));
    }

    @Test
    void rejectsNullAndUndefinedLifecycleResults() throws Exception {
        for (String result : List.of("null", "undefined")) {
            Path directory = plugin("""
                    export default {
                      initialize(context) {
                        const run = globalThis.__tibuRuntime.run.bind(globalThis.__tibuRuntime);
                        globalThis.__tibuRuntime.run = async () => {
                          const response = JSON.parse(await run('validate'));
                          response.value = %s;
                          return JSON.stringify(response);
                        };
                      },
                      async collect() { return true; },
                      async initConnection(uri) { return uri; }
                    };
                    """.formatted(result));
            try (JavaScriptCollector collector = new JavaScriptCollectorPackage(directory).createCollector()) {
                CollectError collectError = assertThrows(CollectError.class, collector::collect);
                assertEquals("JavaScript collector method collect returned null or undefined", collectError.getMessage());

                CollectError connectionError = assertThrows(CollectError.class, () -> collector.initConnection(URI.create("com.tibudget://auth")));
                assertEquals("JavaScript collector method initConnection returned null or undefined", connectionError.getMessage());
            }
        }
    }

    private Path plugin(String main) throws IOException {
        Path directory = Files.createTempDirectory(temporary, "plugin-");
        Files.writeString(directory.resolve("main.js"), main);
        Files.write(directory.resolve("logo.png"), new byte[]{(byte) 137, 80, 78, 71});
        Files.createDirectories(directory.resolve("_locales/en"));
        Files.writeString(directory.resolve("_locales/en/messages.json"), "{\"title\":\"Title\",\"form.label.login\":\"Login\"}");
        Files.writeString(directory.resolve("manifest.json"), """
                {
                  "sdk_version": "0.1.0", "version": "1.0.0", "author": "Test", "default_locale": "en",
                  "host_permissions": ["example.test"],
                  "inputs": [
                    {"name":"login", "type":"STRING", "order":1},
                    {"name":"password", "type":"STRING", "password":true, "order":2},
                    {"name":"withOtp", "type":"BOOLEAN", "required":false, "defaultValue":false, "order":3},
                    {"name":"region", "type":"CHOICE", "choices":["FR","GB"], "defaultValue":"FR", "order":4}
                  ]
                }
                """);
        return directory;
    }
}
