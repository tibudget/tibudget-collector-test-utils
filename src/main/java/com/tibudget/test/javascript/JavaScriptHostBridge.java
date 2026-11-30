package com.tibudget.test.javascript;

import com.google.gson.*;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import com.tibudget.api.*;
import com.tibudget.api.exceptions.*;
import com.tibudget.dto.MessageDto;

import java.io.*;
import java.net.URL;
import java.nio.file.Files;
import kotlin.ResultKt;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.intrinsics.IntrinsicsKt;
import kotlinx.coroutines.DelayKt;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

/**
 * Routes the app's JSON protocol to simulator providers and limits files to explicitly granted references.
 */
final class JavaScriptHostBridge {
    private final Map<String, File> files = new HashMap<>();
    private final Set<File> createdFiles = new HashSet<>();
    private final Set<File> returnedFiles = new HashSet<>();
    final Gson gson;
    private Exception lastProviderFailure;
    private final InternetProvider internet;
    private final CounterpartyProvider counterparties;
    private final OTPProvider otp;
    private final PDFToolsProvider pdf;

    JavaScriptHostBridge(InternetProvider internet, CounterpartyProvider counterparties, OTPProvider otp, PDFToolsProvider pdf) {
        this.internet = internet;
        this.counterparties = counterparties;
        this.otp = otp;
        this.pdf = pdf;
        gson = new GsonBuilder().serializeNulls()
                .registerTypeAdapterFactory(new StrictEnums())
                .registerTypeAdapter(Date.class, (JsonSerializer<Date>) (date, type, context) -> new JsonPrimitive(date.getTime()))
                .registerTypeAdapter(Date.class, (JsonDeserializer<Date>) (value, type, context) -> {
                    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
                        throw new IllegalArgumentException("Collector dates must be epoch milliseconds");
                    }
                    return new Date(value.getAsBigDecimal().longValueExact());
                })
                .registerTypeAdapter(File.class, (JsonSerializer<File>) (file, type, context) -> new JsonPrimitive(grant(file)))
                .registerTypeAdapter(File.class, (JsonDeserializer<File>) (value, type, context) -> {
                    File file = resolve(value.getAsString());
                    returnedFiles.add(file);
                    return file;
                })
                .registerTypeAdapter(URL.class, (JsonSerializer<URL>) (url, type, context) -> new JsonPrimitive(url.toExternalForm()))
                .registerTypeAdapter(URL.class, (JsonDeserializer<URL>) (value, type, context) -> {
                    try {
                        return new URL(value.getAsString());
                    } catch (java.net.MalformedURLException failure) {
                        throw new JsonParseException(failure);
                    }
                }).create();
    }

    /**
     * Routes SDK calls to native services; delays suspend without blocking the runtime thread.
     */
    Object call(String request, Continuation<? super String> continuation) {
        JsonObject response = new JsonObject();
        String method = null;
        try {
            JsonObject invocation = JsonParser.parseString(request).getAsJsonObject();
            method = invocation.get("method").getAsString();
            JsonArray args = invocation.getAsJsonArray("arguments");
            if (method.equals("runtime.sleep")) {
                if (!args.get(0).isJsonPrimitive() || !args.get(0).getAsJsonPrimitive().isNumber()) {
                    throw new IllegalArgumentException("Runtime delay must be an integer");
                }
                long milliseconds = args.get(0).getAsBigDecimal().longValueExact();
                if (milliseconds < 0 || milliseconds > 60_000) {
                    throw new IllegalArgumentException("Runtime delay must be between 0 and 60000 milliseconds");
                }
                // QuickJS expects a JSON response after the coroutine delay completes.
                Object delay = DelayKt.delay(milliseconds, new Continuation<Unit>() {
                    @Override
                    public CoroutineContext getContext() {
                        return continuation.getContext();
                    }

                    @Override
                    public void resumeWith(Object result) {
                        try {
                            ResultKt.throwOnFailure(result);
                        } catch (Throwable failure) {
                            continuation.resumeWith(ResultKt.createFailure(failure));
                            return;
                        }
                        continuation.resumeWith("{\"ok\":true,\"value\":null}");
                    }
                });
                if (delay == IntrinsicsKt.getCOROUTINE_SUSPENDED()) {
                    return delay;
                }
                return "{\"ok\":true,\"value\":null}";
            }
            Object value = switch (method) {
                case "runtime.randomUUID" -> UUID.randomUUID().toString();
                case "runtime.startOfDay" -> LocalDate.parse(string(args, 0)).atStartOfDay(ZoneId.of(string(args, 1))).toInstant().toEpochMilli();
                case "internet.get" -> require(internet).get(string(args, 0), headers(args, 1));
                case "internet.post" -> require(internet).post(string(args, 0), string(args, 1), string(args, 2), headers(args, 3));
                case "internet.downloadFile" -> download(args);
                case "counterparty.find" -> {
                    JsonPrimitive lookup = args.get(1).getAsJsonPrimitive();
                    if (!lookup.isString() && !lookup.isNumber()) {
                        throw new IllegalArgumentException("Counterparty value must be a string or number");
                    }
                    yield lookup.isString() ? require(counterparties).find(string(args, 0), lookup.getAsString())
                            : require(counterparties).find(string(args, 0), lookup.getAsDouble());
                }
                case "otp.getCode" -> require(otp).getCode(OTPProvider.Channel.valueOf(string(args, 0)), optional(args, 1), optional(args, 2), optional(args, 3));
                case "pdf.extractText" -> require(pdf).extractText(resolve(string(args, 0)));
                case "pdf.createFile" -> {
                    require(pdf);
                    yield createTemporaryFile(string(args, 0));
                }
                default -> throw new IllegalArgumentException("Unknown collector provider method");
            };
            response.addProperty("ok", true);
            response.add("value", gson.toJsonTree(value));
        } catch (Exception failure) {
            lastProviderFailure = failure;
            response.addProperty("ok", false);
            JsonObject error = new JsonObject();
            String name = failure instanceof IOException ? method != null && method.startsWith("internet.") ? "ConnectionFailure" : "CollectError" : failure.getClass().getSimpleName();
            MessageDto message = failure instanceof MessagesException messages ? messages.getMessages().getAllMessages().stream().findFirst().orElse(null) : null;
            error.addProperty("name", name);
            error.addProperty("message", failure.getMessage());
            error.addProperty("messageKey", message == null ? failure.getMessage() : message.getMessageKey());
            error.addProperty("fieldName", message == null ? null : message.getFieldName());
            error.add("messageArguments", gson.toJsonTree(message == null ? new Object[0] : message.getMessageArguments()));
            response.add("error", error);
        }
        return gson.toJson(response);
    }

    /**
     * Restores the public API error types instead of exposing a generic JNI exception.
     */
    Exception exception(JsonObject error) {
        String name = error.get("name").getAsString();
        String key = error.get("messageKey").getAsString();
        if (lastProviderFailure != null && lastProviderFailure.getClass().getSimpleName().equals(name) && Objects.equals(lastProviderFailure.getMessage(), key)) {
            addJavaScriptDetails(lastProviderFailure, error);
            return lastProviderFailure;
        }
        Object[] args = gson.fromJson(error.get("messageArguments"), Object[].class);
        Exception failure = switch (name) {
            case "CollectError" -> new CollectError(key, args);
            case "AccessDeny" -> new AccessDeny(key, args);
            case "ConnectionFailure", "IOException" -> new ConnectionFailure(key, args);
            case "TemporaryUnavailable" -> new TemporaryUnavailable(key, args);
            case "ParameterError" -> new ParameterError(error.has("fieldName") && !error.get("fieldName").isJsonNull() ? error.get("fieldName").getAsString() : null, key, args);
            case "TypeError", "IllegalArgumentException" -> new IllegalArgumentException(key);
            default -> new IllegalStateException(name + ": " + key);
        };
        addJavaScriptDetails(failure, error);
        return failure;
    }

    private void addJavaScriptDetails(Exception failure, JsonObject error) {
        if (error.has("stack") && !error.get("stack").isJsonNull()) {
            // Keep API messages unchanged while making script locations visible in existing exception logs.
            Exception details = new Exception("JavaScript " + error.get("name").getAsString() + ": " + error.get("message").getAsString() + "\n" + error.get("stack").getAsString());
            details.setStackTrace(new StackTraceElement[0]);
            failure.addSuppressed(details);
        }
        if (error.has("cause") && error.get("cause").isJsonObject()) {
            failure.addSuppressed(exception(error.getAsJsonObject("cause")));
        }
    }

    /**
     * Releases capabilities after the native runtime stops; returned DTO files remain valid host objects.
     */
    void close() {
        for (File file : createdFiles) if (!returnedFiles.contains(file)) file.delete();
        createdFiles.clear();
        returnedFiles.clear();
        files.clear();
        lastProviderFailure = null;
    }

    private InternetProvider.Response download(JsonArray args) throws IOException {
        if (args.size() != 3 && args.size() != 5) {
            throw new IllegalArgumentException("downloadFile expects three or five arguments");
        }
        InternetProvider.Response response = args.size() == 3
                ? require(internet).downloadFile(string(args, 0), headers(args, 1), optional(args, 2))
                : require(internet).downloadFile(string(args, 0), headers(args, 1), optional(args, 2), string(args, 3), string(args, 4));
        if (response.code < 200 || response.code >= 300 || response.body == null || response.body.isBlank()) {
            return response;
        }
        return new InternetProvider.Response(response.code, response.message, response.method, response.location, response.protocol, grant(new File(response.body)), response.headers);
    }

    private String grant(File file) {
        String reference = "tibu-file:" + UUID.randomUUID();
        files.put(reference, file);
        return reference;
    }

    /**
     * Decodes base64 bytes before granting access to a temporary file.
     */
    private File createTemporaryFile(String base64) throws IOException {
        if (base64.length() > 69_905_068) throw new IOException("File exceeds 50 MiB");
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid base64 content", failure);
        }
        if (bytes.length > 52_428_800) {
            throw new IOException("File exceeds 50 MiB");
        }
        File temporary = File.createTempFile("tibu-file-", ".tmp");
        try {
            Files.write(temporary.toPath(), bytes);
            createdFiles.add(temporary);
            return temporary;
        } catch (IOException failure) {
            temporary.delete();
            throw failure;
        }
    }

    private File resolve(String reference) {
        File file = files.get(reference);
        if (file == null) {
            throw new IllegalArgumentException("Unknown collector file reference");
        }
        return file;
    }

    private static <T> T require(T provider) {
        if (provider == null) {
            throw new IllegalStateException("Providers are unavailable during input form validation");
        }
        return provider;
    }

    private static String string(JsonArray args, int index) {
        JsonElement value = args.get(index);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Provider argument must be a string");
        }
        return value.getAsString();
    }

    private static String optional(JsonArray args, int index) {
        return index >= args.size() || args.get(index).isJsonNull() ? null : string(args, index);
    }

    private static Map<String, String> headers(JsonArray args, int index) {
        if (index >= args.size() || args.get(index).isJsonNull()) {
            return null;
        }
        Map<String, String> result = new LinkedHashMap<>();
        args.get(index).getAsJsonObject().entrySet().forEach(entry -> {
            if (!entry.getValue().isJsonPrimitive() || !entry.getValue().getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("HTTP headers must be strings");
            }
            result.put(entry.getKey(), entry.getValue().getAsString());
        });
        return result;
    }

    /**
     * Rejects unknown enum names instead of silently changing invalid DTO fields to null.
     */
    private static final class StrictEnums implements TypeAdapterFactory {
        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
            Class<?> enumType = type.getRawType();
            if (!enumType.isEnum()) {
                return null;
            }
            return new TypeAdapter<T>() {
                @Override
                public void write(JsonWriter writer, T value) throws IOException {
                    writer.value(((Enum<?>) value).name());
                }

                @Override
                public T read(JsonReader reader) throws IOException {
                    if (reader.peek() != com.google.gson.stream.JsonToken.STRING) {
                        throw new JsonParseException("Collector enum values must be strings");
                    }
                    try {
                        return (T) Enum.valueOf((Class) enumType, reader.nextString());
                    } catch (IllegalArgumentException failure) {
                        throw new JsonParseException("Unknown collector enum value", failure);
                    }
                }
            }.nullSafe();
        }
    }
}
