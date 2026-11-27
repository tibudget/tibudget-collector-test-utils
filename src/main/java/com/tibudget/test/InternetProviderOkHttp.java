package com.tibudget.test;

import com.tibudget.api.InternetProvider;
import com.google.gson.*;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * HTTP provider for local collector development and repeatable offline tests.
 * Configure one instance per scenario and make requests in sequence.
 * This provider does not apply the application's domain restrictions.
 */
public class InternetProviderOkHttp implements InternetProvider {

    private static final Logger LOGGER = Logger.getLogger(InternetProviderOkHttp.class.getName());

    private OkHttpClient client;
    private File downloadDir = new File("target/downloads/");
    private RateLimiter rateLimiter = new RateLimiter(2);
    private File replayDir;
    private boolean verifyReplayBody;
    private int failReplayRequest;
    private boolean replayFailureUsed;
    private int stopAfterRequest;
    private Runnable stopAction;
    private File htmlDir;
    private File harDir;
    private File cookiesFile;
    private final String recordingSession = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss_SSS"));
    private final Map<File, File> recordingDirectories = new HashMap<>();
    private final AtomicInteger requestCount = new AtomicInteger();
    private final AtomicInteger trafficIndex = new AtomicInteger(0);

    /**
     * Creates a client with redirects and in-memory cookies enabled.
     */
    public InternetProviderOkHttp() {
        this.client = new OkHttpClient.Builder()
                .cookieJar(new CookieJarPersistent())
                .followRedirects(true)
                .followSslRedirects(true)
                .build();
    }

    /**
     * Uses the supplied {@link OkHttpClient}, including its cookie jar and redirect settings.
     */
    public InternetProviderOkHttp(OkHttpClient okHttpClient) {
        this.client = java.util.Objects.requireNonNull(okHttpClient, "okHttpClient");
    }

    /**
     * Replaces the client and clears the configured cookies-file path. Configure before requests.
     */
    public InternetProviderOkHttp okHttpClient(OkHttpClient client) {
        this.client = java.util.Objects.requireNonNull(client, "client");
        this.cookiesFile = null;
        return this;
    }

    /**
     * Sets this provider's rate limiter. The default allows two requests per second.
     */
    public InternetProviderOkHttp rateLimiter(RateLimiter rateLimiter) {
        this.rateLimiter = java.util.Objects.requireNonNull(rateLimiter, "rateLimiter");
        return this;
    }

    /**
     * Configures the maximum request rate in requests per second.
     */
    public InternetProviderOkHttp rateLimiter(double requestsPerSecond) {
        return rateLimiter(new RateLimiter(requestsPerSecond));
    }

    /**
     * Records HTML in a dated session subdirectory of this directory. Null disables recording. Configure before requests.
     */
    public InternetProviderOkHttp htmlDir(File directory) {
        this.htmlDir = directory == null ? null : createRecordingDirectory(directory);
        return this;
    }

    /**
     * String-path form of {@link #htmlDir(File)}.
     */
    public InternetProviderOkHttp htmlDir(String directory) {
        return htmlDir(directory == null ? null : new File(directory));
    }

    /**
     * Records HAR in a dated session subdirectory of this directory. Null disables recording. Configure before requests.
     */
    public InternetProviderOkHttp harDir(File directory) {
        this.harDir = directory == null ? null : createRecordingDirectory(directory);
        return this;
    }

    /**
     * String-path form of {@link #harDir(File)}.
     */
    public InternetProviderOkHttp harDir(String directory) {
        return harDir(directory == null ? null : new File(directory));
    }

    /**
     * Sets the download directory, creating it if needed. Defaults to target/downloads.
     */
    public InternetProviderOkHttp downloadDir(File directory) {
        this.downloadDir = initDownloadDir(java.util.Objects.requireNonNull(directory, "downloadDir"));
        return this;
    }

    /**
     * String-path form of {@link #downloadDir(File)}.
     */
    public InternetProviderOkHttp downloadDir(String directory) {
        return downloadDir(new File(java.util.Objects.requireNonNull(directory, "downloadDir")));
    }

    /**
     * Installs a persistent {@link CookieJarPersistent} on a copy of the supplied client's configuration.
     */
    public InternetProviderOkHttp cookiesFile(File file) {
        java.util.Objects.requireNonNull(file, "cookiesFile");
        if (file.isDirectory()) {
            throw new IllegalArgumentException("Cookies file is a directory: " + file);
        }
        initDownloadDir(file.getAbsoluteFile().getParentFile());
        this.client = client.newBuilder().cookieJar(new CookieJarPersistent(file)).build();
        this.cookiesFile = file;
        return this;
    }

    /**
     * String-path form of {@link #cookiesFile(File)}.
     */
    public InternetProviderOkHttp cookiesFile(String file) {
        return cookiesFile(new File(java.util.Objects.requireNonNull(file, "cookiesFile")));
    }

    /**
     * Replays an existing scenario without network requests. Configure before requests.
     */
    public InternetProviderOkHttp replayDir(File directory) {
        if (directory == null || !directory.isDirectory()) {
            throw new IllegalArgumentException("Replay directory does not exist: " + directory);
        }
        this.replayDir = directory;
        return this;
    }

    /**
     * String-path form of {@link #replayDir(File)}.
     */
    public InternetProviderOkHttp replayDir(String directory) {
        return replayDir(new File(java.util.Objects.requireNonNull(directory, "replayDir")));
    }

    /**
     * Calls the stop action after successfully reading the given replay response, numbered from one.
     * Example: {@code stopAfterRequest(45, collector::stop)}. Configure before requests.
     * Only applies to replay. The response is returned normally so the collector can save its progress.
     * Later requests remain available if needed to finish the collector's first transaction.
     */
    public InternetProviderOkHttp stopAfterRequest(int requestNumber, Runnable stopAction) {
        if (requestNumber < 1) {
            throw new IllegalArgumentException("Stop request number must be at least 1");
        }
        this.stopAction = java.util.Objects.requireNonNull(stopAction, "stopAction");
        this.stopAfterRequest = requestNumber;
        return this;
    }

    /**
     * Returns the actual dated HTML session directory, or null if disabled.
     */
    public File getHtmlDir() {
        return htmlDir;
    }

    /**
     * Returns the actual dated HAR session directory, or null if disabled.
     */
    public File getHarDir() {
        return harDir;
    }

    /**
     * Check POST bodies against HAR postData as well as method and URL. Disabled by default for compatibility.
     * Legacy HTML recordings do not support this check and are rejected when it is enabled for POST.
     */
    public InternetProviderOkHttp verifyReplayRequestBody(boolean enabled) {
        verifyReplayBody = enabled;
        return this;
    }

    /**
     * Fail once before reading the selected offline response. A retry can then read the same recording.
     */
    public InternetProviderOkHttp failReplayRequest(int requestNumber) {
        if (requestNumber < 1) throw new IllegalArgumentException("Failure request number must be at least 1");
        failReplayRequest = requestNumber;
        replayFailureUsed = false;
        return this;
    }

    /**
     * Return the number of request attempts, including failed network calls and injected replay failures.
     */
    public int getRequestCount() {
        return requestCount.get();
    }

    /**
     * Returns the configured download directory (target/downloads by default).
     */
    public File getDownloadDir() {
        return downloadDir;
    }

    /**
     * Returns the replay directory, or null if replay is disabled.
     */
    public File getReplayDir() {
        return replayDir;
    }

    /**
     * Returns the cookies file configured on this provider, or null if none was configured.
     */
    public File getCookiesFile() {
        return cookiesFile;
    }

    /**
     * Fails if recorded requests remain after the test. Call after {@link com.tibudget.api.CollectorPlugin#collect()}.
     * Only available when {@link #replayDir(File)} is configured.
     *
     * @throws IOException if a recording remains or the replay directory cannot be read
     */
    public void assertReplayComplete() throws IOException {
        if (replayDir == null) {
            throw new IllegalStateException("Replay directory is not configured");
        }
        try (java.util.stream.Stream<java.nio.file.Path> files = Files.list(replayDir.toPath())) {
            for (java.nio.file.Path file : files.toList()) {
                java.util.regex.Matcher name = java.util.regex.Pattern.compile("^(\\d+)_(get|post|dl_post|dl)_.+\\.(har|html)$").matcher(file.getFileName().toString());
                if (name.matches() && Long.parseLong(name.group(1)) > trafficIndex.get()) {
                    throw new IOException("Scenario replay is incomplete: request " + name.group(1) + " was not replayed");
                }
            }
        }
    }

    private synchronized File createRecordingDirectory(File baseDirectory) {
        initDownloadDir(baseDirectory);
        try {
            File key = baseDirectory.getCanonicalFile();
            File existing = recordingDirectories.get(key);
            if (existing != null) {
                return existing;
            }
            for (int index = 0; ; index++) {
                String name = recordingSession + (index == 0 ? "" : "_" + index);
                File sessionDirectory = new File(baseDirectory, name);
                try {
                    Files.createDirectory(sessionDirectory.toPath());
                    recordingDirectories.put(key, sessionDirectory);
                    return sessionDirectory;
                } catch (java.nio.file.FileAlreadyExistsException e) {
                    // Try the next index without reusing another session's directory.
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Unable to create recording directory in " + baseDirectory, e);
        }
    }

    private static File initDownloadDir(File dir) {
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("Unable to create download directory: " + dir.getAbsolutePath());
        }
        if (!dir.isDirectory()) {
            throw new IllegalStateException("Not a directory: " + dir.getAbsolutePath());
        }
        return dir;
    }

    private String formatIndex(int index) {
        return String.format("%04d", index);
    }

    private String trafficFileName(int index, String method, String url) {
        String normalizedUrl = normalizeUrl(url);
        if (normalizedUrl.length() > 160) {
            // Keep long query strings below the usual filesystem filename limit.
            String hash = java.util.UUID.nameUUIDFromBytes(url.getBytes(StandardCharsets.UTF_8)).toString();
            normalizedUrl = normalizedUrl.substring(0, 120) + "_" + hash;
        }
        return formatIndex(index) + "_" + method.toLowerCase(Locale.ROOT) + "_" + normalizedUrl + ".html";
    }

    private void recordIfEnabled(String method, Request original, Response response, File download) throws IOException {
        if (htmlDir == null && harDir == null) {
            return;
        }
        String url = original.url().toString();
        String fileName = trafficFileName(trafficIndex.incrementAndGet(), method, url);
        if (htmlDir != null) {
            try {
                Files.writeString(new File(htmlDir, fileName).toPath(), response.body, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IOException("Unable to record HTML response at request " + trafficIndex.get(), e);
            }
        }
        if (harDir == null) {
            return;
        }
        try {
            File out = new File(harDir, fileName
                    .replaceFirst("\\.html$", ".har"));
            JsonObject request = new JsonObject();
            request.addProperty("method", "dl".equals(method) ? "GET" : "dl_post".equals(method) ? "POST" : method);
            request.addProperty("url", url);
            request.addProperty("httpVersion", response.protocol);
            request.add("cookies", new JsonArray());
            JsonArray requestHeaders = new JsonArray();
            for (int i = 0; i < original.headers().size(); i++) {
                JsonObject header = new JsonObject();
                header.addProperty("name", original.headers().name(i));
                header.addProperty("value", original.headers().value(i));
                requestHeaders.add(header);
            }
            request.add("headers", requestHeaders);
            JsonArray query = new JsonArray();
            for (int i = 0; i < original.url().querySize(); i++) {
                JsonObject parameter = new JsonObject();
                parameter.addProperty("name", original.url().queryParameterName(i));
                String value = original.url().queryParameterValue(i);
                parameter.addProperty("value", value == null ? "" : value);
                query.add(parameter);
            }
            request.add("queryString", query);
            if (original.body() != null) {
                okio.Buffer buffer = new okio.Buffer();
                original.body().writeTo(buffer);
                JsonObject postData = new JsonObject();
                postData.addProperty("mimeType", original.body().contentType() == null
                        ? "application/octet-stream" : original.body().contentType().toString());
                postData.addProperty("text", buffer.readUtf8());
                request.add("postData", postData);
            }
            request.addProperty("headersSize", -1);
            request.addProperty("bodySize", -1);

            JsonArray headers = new JsonArray();
            response.headers.forEach((name, value) -> {
                JsonObject header = new JsonObject();
                header.addProperty("name", name);
                header.addProperty("value", value);
                headers.add(header);
            });
            byte[] bytes = download == null ? response.body.getBytes(StandardCharsets.UTF_8)
                    : Files.readAllBytes(download.toPath());
            JsonObject content = new JsonObject();
            content.addProperty("size", bytes.length);
            String mimeType = "application/octet-stream";
            for (Map.Entry<String, String> header : response.headers.entrySet()) {
                if ("Content-Type".equalsIgnoreCase(header.getKey())) mimeType = header.getValue();
            }
            content.addProperty("mimeType", mimeType);
            content.addProperty("text", Base64.getEncoder().encodeToString(bytes));
            content.addProperty("encoding", "base64");
            JsonObject recorded = new JsonObject();
            recorded.addProperty("status", response.code);
            recorded.addProperty("statusText", response.message);
            recorded.addProperty("httpVersion", response.protocol);
            recorded.add("headers", headers);
            recorded.add("cookies", new JsonArray());
            recorded.add("content", content);
            recorded.addProperty("redirectURL", "");
            recorded.addProperty("headersSize", -1);
            recorded.addProperty("bodySize", bytes.length);
            recorded.addProperty("_location", response.location);
            JsonObject entry = new JsonObject();
            entry.addProperty("startedDateTime", java.time.OffsetDateTime.now().toString());
            entry.addProperty("time", 0);
            entry.add("request", request);
            entry.add("response", recorded);
            entry.add("cache", new JsonObject());
            JsonObject timings = new JsonObject();
            timings.addProperty("send", 0);
            timings.addProperty("wait", 0);
            timings.addProperty("receive", 0);
            entry.add("timings", timings);
            JsonArray entries = new JsonArray();
            entries.add(entry);
            JsonObject log = new JsonObject();
            log.addProperty("version", "1.2");
            JsonObject creator = new JsonObject();
            creator.addProperty("name", "InternetProviderOkHttp");
            creator.addProperty("version", "1.0");
            log.add("creator", creator);
            log.add("entries", entries);
            JsonObject har = new JsonObject();
            har.add("log", log);
            Files.writeString(out.toPath(), new GsonBuilder().setPrettyPrinting().create().toJson(har));
        } catch (IOException | RuntimeException e) {
            throw new IOException("Unable to record HAR response at request " + trafficIndex.get(), e);
        }
    }

    private Response replay(String method, String url, String forceContentType, String requestBody) throws IOException {
        if (!replayFailureUsed && failReplayRequest == trafficIndex.get() + 1) {
            replayFailureUsed = true;
            throw new IOException("Injected offline failure at request " + failReplayRequest);
        }
        Response response = readReplay(method, url, forceContentType, requestBody);
        if (trafficIndex.get() == stopAfterRequest && stopAction != null) {
            stopAction.run();
        }
        return response;
    }

    private Response readReplay(String method, String url, String forceContentType, String requestBody) throws IOException {
        int index = trafficIndex.incrementAndGet();
        File legacy = new File(replayDir, trafficFileName(index, method, url));
        File file = new File(replayDir, legacy.getName().replaceFirst("\\.html$", ".har"));
        if (!file.isFile()) {
            if (legacy.isFile()) {
                if (verifyReplayBody && ("POST".equals(method) || "dl_post".equals(method))) throw new ReplayMismatchException(index, "BODY_NOT_RECORDED");
                String body = Files.readString(legacy.toPath(), StandardCharsets.UTF_8);
                if (("dl".equals(method) || "dl_post".equals(method)) && !new File(body).isFile()) {
                    throw new IOException("Downloaded file from legacy recording is missing: " + body);
                }
                return new Response(200, "OK", "dl".equals(method) ? "GET" : "dl_post".equals(method) ? "POST" : method,
                        url, "http/1.1", body, new HashMap<>());
            }
            throw missingReplay(index, method, url);
        }
        try {
            JsonObject log = JsonParser.parseString(Files.readString(file.toPath())).getAsJsonObject().getAsJsonObject("log");
            JsonArray entries = log.getAsJsonArray("entries");
            if (!"1.2".equals(log.get("version").getAsString()) || entries.size() != 1) {
                throw new IOException("Expected HAR 1.2 with exactly one entry: " + file);
            }
            JsonObject entry = entries.get(0).getAsJsonObject();
            JsonObject request = entry.getAsJsonObject("request");
            String httpMethod = "dl".equals(method) ? "GET" : "dl_post".equals(method) ? "POST" : method;
            if (!url.equals(request.get("url").getAsString())
                    || !httpMethod.equals(request.get("method").getAsString())) {
                throw new ReplayMismatchException(index, "METHOD_OR_URL");
            }
            if (verifyReplayBody && ("POST".equals(method) || "dl_post".equals(method))) {
                JsonObject postData = request.getAsJsonObject("postData");
                if (postData == null || !postData.has("text")) throw new ReplayMismatchException(index, "BODY_NOT_RECORDED");
                if (!java.util.Objects.equals(requestBody, postData.get("text").getAsString())) throw new ReplayMismatchException(index, "BODY");
            }
            JsonObject response = entry.getAsJsonObject("response");
            Map<String, String> headers = new HashMap<>();
            for (JsonElement element : response.getAsJsonArray("headers")) {
                JsonObject header = element.getAsJsonObject();
                headers.put(header.get("name").getAsString(), header.get("value").getAsString());
            }
            JsonObject content = response.getAsJsonObject("content");
            String text = content.has("text") ? content.get("text").getAsString() : "";
            if (content.has("encoding") && !"base64".equals(content.get("encoding").getAsString())) {
                throw new IOException("Unsupported HAR content encoding: " + file);
            }
            byte[] bytes = content.has("encoding") && "base64".equals(content.get("encoding").getAsString())
                    ? Base64.getDecoder().decode(text) : text.getBytes(StandardCharsets.UTF_8);
            String body;
            if ("dl".equals(method) || "dl_post".equals(method)) {
                File download = File.createTempFile("dl_", "." + guessExtension(forceContentType != null
                        ? forceContentType : content.get("mimeType").getAsString()), initDownloadDir(downloadDir));
                Files.write(download.toPath(), bytes);
                body = download.getAbsolutePath();
            } else {
                body = new String(bytes, StandardCharsets.UTF_8);
            }
            String location = response.has("_location") ? response.get("_location").getAsString() : url;
            return new Response(response.get("status").getAsInt(), response.get("statusText").getAsString(),
                    httpMethod, location, response.get("httpVersion").getAsString(), body, headers);
        } catch (RuntimeException e) {
            throw new IOException("Invalid HAR recording: " + file, e);
        }
    }

    private ReplayMismatchException missingReplay(int index, String method, String url) throws IOException {
        String prefix = String.format(Locale.ROOT, "%04d_", index);
        try (var files = Files.list(replayDir.toPath())) {
            for (var file : files.filter(path -> path.getFileName().toString().startsWith(prefix) && path.getFileName().toString().endsWith(".har")).sorted().toList()) {
                try {
                    JsonObject request = JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonObject("log")
                            .getAsJsonArray("entries").get(0).getAsJsonObject().getAsJsonObject("request");
                    boolean sameMethod = ("dl".equals(method) ? "GET" : "dl_post".equals(method) ? "POST" : method).equals(request.get("method").getAsString());
                    boolean sameUrl = url.equals(request.get("url").getAsString());
                    String reason = "OPERATION";
                    if (!sameMethod && !sameUrl) reason = "METHOD_AND_URL";
                    else if (!sameMethod) reason = "METHOD";
                    else if (!sameUrl) reason = "URL";
                    return new ReplayMismatchException(index, reason);
                } catch (RuntimeException invalid) {
                    return new ReplayMismatchException(index, "RECORDING_INVALID");
                }
            }
        }
        return new ReplayMismatchException(index, "RECORDING_MISSING");
    }

    private String normalizeUrl(String url) {
        return url
                .replace("https://", "")
                .replace("http://", "")
                .replaceAll("[^a-zA-Z0-9\\.\\-_/]", "_")
                .replace("/", "_");
    }

    /* =========================
     * GET
     * ========================= */

    @Override
    public Response get(
            String url,
            Map<String, String> headers
    ) throws IOException {
        Request request = buildRequest("GET", url, null, headers);
        return execute(request, "GET");
    }

    /* =========================
     * POST
     * ========================= */

    @Override
    public Response post(
            String url,
            String body,
            String contentType,
            Map<String, String> headers
    ) throws IOException {

        RequestBody requestBody = RequestBody.create(
                body,
                MediaType.parse(contentType)
        );

        Map<String, String> hdrs = headers == null ? new HashMap<>() : new HashMap<>(headers);
        hdrs.put("Content-Type", contentType);

        Request request = buildRequest("POST", url, requestBody, hdrs);
        return execute(request, "POST");
    }

    /* =========================
     * DOWNLOAD
     * ========================= */

    @Override
    public Response downloadFile(
            String url,
            Map<String, String> headers,
            String forceContentType
    ) throws IOException {

        Request request = buildRequest("GET", url, null, headers);

        return executeDownload(request, "dl", forceContentType, null);
    }

    @Override
    public Response downloadFile(String url, Map<String, String> headers, String forceContentType, String body, String bodyContentType) throws IOException {
        RequestBody requestBody = RequestBody.create(body, MediaType.parse(bodyContentType));
        Map<String, String> requestHeaders = headers == null ? new HashMap<>() : new HashMap<>(headers);
        requestHeaders.entrySet().removeIf(header -> "Content-Type".equalsIgnoreCase(header.getKey()));
        requestHeaders.put("Content-Type", bodyContentType);
        Request request = buildRequest("POST", url, requestBody, requestHeaders);
        return executeDownload(request, "dl_post", forceContentType, body);
    }

    private Response executeDownload(Request request, String operation, String forceContentType, String requestBody) throws IOException {
        int requestNumber = requestCount.incrementAndGet();
        String context = "Download request " + requestNumber + " (" + request.method() + ", host " + request.url().host() + ")";
        String step = replayDir == null ? "HTTP request" : "replay";
        try {
            if (replayDir != null) {
                Response result = replay(operation, request.url().toString(), forceContentType, requestBody);
                LOGGER.info(context + ": replay HTTP " + result.code);
                return result;
            }

            rateLimiter.acquire();
            try (okhttp3.Response response = client.newCall(request).execute()) {
                MediaType receivedType = response.body() == null ? null : response.body().contentType();
                String contentType = receivedType == null ? "unknown" : receivedType.type() + "/" + receivedType.subtype();
                LOGGER.info(context + ": HTTP " + response.code() + ", content type " + contentType
                        + ", declared bytes " + (response.body() == null ? 0 : response.body().contentLength())
                        + ", redirected " + !request.url().equals(response.request().url()));
                if (!response.isSuccessful()) {
                    throw new IOException("HTTP " + response.code());
                }
                if (response.body() == null) {
                    throw new IOException("Download response has no body");
                }

                step = "create download file";
                String extension = guessExtension(forceContentType != null ? forceContentType : response.header("Content-Type"));
                File out = File.createTempFile("dl_", "." + extension, initDownloadDir(downloadDir));

                step = "read response and save download file";
                long bytes;
                try (InputStream in = response.body().byteStream(); OutputStream os = new FileOutputStream(out)) {
                    bytes = in.transferTo(os);
                }
                LOGGER.info(context + ": saved " + bytes + " bytes");

                step = "record download";
                Response result = buildResponse(response, request.method(), out.getAbsolutePath());
                recordIfEnabled(operation, request, result, out);
                return result;
            }
        } catch (IOException | RuntimeException failure) {
            // Log before a collector can replace the provider failure with a general document error.
            LOGGER.log(Level.WARNING, context + " failed during " + step, failure);
            throw failure;
        }
    }

    /* =========================
     * CORE EXECUTION
     * ========================= */

    private Response execute(Request request, String method) throws IOException {
        requestCount.incrementAndGet();
        if (replayDir != null) {
            String body = null;
            if (verifyReplayBody && request.body() != null) {
                okio.Buffer buffer = new okio.Buffer();
                request.body().writeTo(buffer);
                body = buffer.readUtf8();
            }
            return replay(method, request.url().toString(), null, body);
        }
        rateLimiter.acquire();
        try (okhttp3.Response response = client.newCall(request).execute()) {
            String body = response.body() != null
                    ? response.body().string()
                    : "";
            Response result = buildResponse(response, method, body);
            recordIfEnabled(method, request, result, null);
            return result;
        }
    }

    /* =========================
     * REQUEST BUILDING
     * ========================= */

    private Request buildRequest(
            String method,
            String url,
            RequestBody body,
            Map<String, String> headers
    ) {

        Request.Builder builder = new Request.Builder().url(url);

        // Let OkHttp manage compression and exclude response-only cookie headers.
        Map<String, String> requestHeaders = headers == null ? Map.of() : headers;
        for (Map.Entry<String, String> e : requestHeaders.entrySet()) {
            if (!e.getKey().equalsIgnoreCase("Accept-Encoding")
                    && !e.getKey().equalsIgnoreCase("Set-Cookie")) {
                builder.addHeader(e.getKey(), e.getValue());
            }
        }

        if ("POST".equals(method)) {
            builder.post(body != null ? body : RequestBody.create(new byte[0]));
        } else {
            builder.get();
        }

        return builder.build();
    }

    /* =========================
     * RESPONSE BUILDING
     * ========================= */

    private Response buildResponse(
            okhttp3.Response response,
            String method,
            String body
    ) {
        // Extract the last known location (URL) from all possible redirections.
        // If no redirection then the location is the URL we provided
        String location = extractLastLocationFromResponseChain(response);
        if (location == null || location.isBlank()) {
            location = response.request().url().toString();
        }

        // Simply keep one value
        Map<String, String> headers = new HashMap<>();
        for (String name : response.headers().names()) {
            String value = response.header(name);
            headers.put(name, value != null ? value : "");
        }

        return new InternetProvider.Response(
                response.code(),
                response.message(),
                method,
                location,
                response.protocol().toString(),
                body,
                headers
        );
    }

    /* =========================
     * HELPERS
     * ========================= */

    private static String extractLastLocationFromResponseChain(okhttp3.Response response) {
        okhttp3.Response current = response;
        while (current != null) {
            String location = current.header("Location");
            if (location != null && !location.isBlank()) {
                return location;
            }
            current = current.priorResponse();
        }
        return null;
    }

    private String guessExtension(String contentType) {
        if (contentType == null) return "bin";
        if (contentType.contains("pdf")) return "pdf";
        if (contentType.contains("json")) return "json";
        if (contentType.contains("html")) return "html";
        return "bin";
    }
}
