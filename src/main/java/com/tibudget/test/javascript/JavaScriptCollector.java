package com.tibudget.test.javascript;

import com.google.gson.*;
import com.tibudget.api.*;
import com.tibudget.api.exceptions.*;
import com.tibudget.dto.*;

import java.net.URI;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Presents a JavaScript plugin as a CollectorPlugin so the existing simulator supplies all providers and state.
 */
public final class JavaScriptCollector implements CollectorPlugin, AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(JavaScriptCollector.class.getName());

    private final JavaScriptCollectorPackage plugin;
    private final AtomicBoolean stopRequested = new AtomicBoolean();
    private final Map<String, Object> configuration = new LinkedHashMap<>();
    private Map<String, String> initialSettings = Map.of();
    private List<AccountDto> previousAccounts = List.of();
    private List<RecurringPaymentDto> previousRecurringPayments = List.of();
    private JavaScriptHostBridge bridge = new JavaScriptHostBridge(null, null, null, null);
    private JavaScriptRuntime runtime;
    private boolean closed;
    private volatile Snapshot snapshot = new Snapshot();

    JavaScriptCollector(JavaScriptCollectorPackage plugin) {
        this.plugin = plugin;
        plugin.inputs().forEach(input -> configuration.put(input.name(), input.defaultValue()));
    }

    /**
     * Returns package metadata without starting QuickJS.
     */
    public JavaScriptCollectorPackage plugin() {
        return plugin;
    }

    /**
     * Applies explicit values over manifest defaults before initialize(context) runs.
     */
    public void configure(Map<String, Object> values) {
        checkNotStarted();
        Set<String> names = new HashSet<>();
        plugin.inputs().forEach(input -> names.add(input.name()));
        if (!names.containsAll(values.keySet())) {
            throw new IllegalArgumentException("Unknown collector input name");
        }
        configuration.putAll(values);
        Set<String> hidden = new HashSet<>();
        for (var input : plugin.inputs()) {
            if (input.type() == Boolean.class && configuration.get(input.name()) instanceof Boolean) {
                hidden.addAll(List.of(Boolean.TRUE.equals(configuration.get(input.name())) ? input.input().hideFieldset() : input.input().showFieldset()));
            }
        }
        for (var input : plugin.inputs()) {
            if (!input.input().fieldset().isEmpty() && hidden.contains(input.input().fieldset())) {
                continue;
            }
            Object value = configuration.get(input.name());
            if (input.input().required() && (value == null || value instanceof String text && text.isBlank())) {
                throw new IllegalArgumentException("Required input: " + input.name());
            }
            if (value != null && !input.type().isInstance(value)) {
                throw new IllegalArgumentException("Input value does not match its declared type: " + input.name());
            }
            if (value instanceof String text && input.input().maxlen() >= 0 && text.length() > input.input().maxlen()) {
                throw new IllegalArgumentException("Input exceeds its maximum length: " + input.name());
            }
            if (value != null && !input.choices().isEmpty() && !input.choices().contains(value)) {
                throw new IllegalArgumentException("Unknown input choice: " + input.name());
            }
        }
    }

    @Override
    public void init(InternetProvider internet, CounterpartyProvider counterparties, OTPProvider otp, PDFToolsProvider pdf,
                     Map<String, String> settings, List<AccountDto> accounts, List<RecurringPaymentDto> recurringPayments) {
        checkNotStarted();
        bridge = new JavaScriptHostBridge(internet, counterparties, otp, pdf);
        initialSettings = settings;
        previousAccounts = accounts;
        previousRecurringPayments = recurringPayments;
    }

    @Override
    public List<MessageDto> validate() {
        try {
            JsonArray value = invoke("validate", null).getAsJsonArray();
            List<MessageDto> messages = new ArrayList<>();
            for (JsonElement element : value) {
                MessageDto message = bridge.gson.fromJson(element, MessageDto.class);
                if (message == null || message.getType() == null || message.getMessageKey() == null || message.getMessageKey().isBlank()) {
                    throw new IllegalArgumentException("Invalid collector validation message");
                }
                messages.add(message);
            }
            return messages;
        } catch (MessagesException failure) {
            return failure.getMessages().getAllMessages();
        } catch (Exception failure) {
            IllegalStateException validationFailure = new IllegalStateException("JavaScript input validation failed", failure);
            LOGGER.log(Level.WARNING, validationFailure.getMessage(), validationFailure);
            throw validationFailure;
        }
    }

    @Override
    public boolean collect() throws CollectError, AccessDeny, TemporaryUnavailable, ConnectionFailure, ParameterError {
        JsonElement result = run("collect", null);
        if (result == null || result.isJsonNull()) {
            throw new CollectError("JavaScript collector method collect returned null or undefined");
        }
        return result.getAsBoolean();
    }

    @Override
    public String initConnection(URI uri) throws CollectError, AccessDeny, TemporaryUnavailable, ConnectionFailure, ParameterError {
        JsonElement result = run("initConnection", uri.toString());
        if (result == null || result.isJsonNull()) {
            throw new CollectError("JavaScript collector method initConnection returned null or undefined");
        }
        return result.getAsString();
    }

    private JsonElement run(String method, String argument) throws CollectError, AccessDeny, TemporaryUnavailable, ConnectionFailure, ParameterError {
        try {
            return invoke(method, argument);
        } catch (CollectError | AccessDeny | TemporaryUnavailable | ConnectionFailure | ParameterError failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new CollectError("JavaScript collector failed", failure);
        }
    }

    /**
     * Starts lazily because the simulator applies input values after supplying providers.
     * Form validation uses the same lifecycle with empty previous state and unavailable providers.
     */
    private synchronized JsonElement invoke(String method, String argument) throws Exception {
        if (closed) {
            throw new IllegalStateException("JavaScript collector is closed");
        }
        if (runtime == null) {
            runtime = new JavaScriptRuntime(bridge, stopRequested);
            runtime.evaluate(Files.readString(plugin.resource("main.js")), "main.js", true);
            runtime.evaluate("import Collector from './main.js'; globalThis.__tibuRuntime.load(Collector);", "collector-loader.js", true);
            JsonObject initialization = new JsonObject();
            initialization.add("configuration", bridge.gson.toJsonTree(configuration));
            initialization.add("settings", bridge.gson.toJsonTree(initialSettings));
            initialization.add("previousAccounts", bridge.gson.toJsonTree(previousAccounts));
            initialization.add("previousRecurringPayments", bridge.gson.toJsonTree(previousRecurringPayments));
            decode(runtime.evaluate("await __tibuRuntime.initialize(JSON.parse(" + bridge.gson.toJson(initialization.toString()) + "))", "collector-initialize.js", false));
        }
        return decode(runtime.evaluate("await __tibuRuntime.run(" + bridge.gson.toJson(method) + ", " + bridge.gson.toJson(argument) + ")", "collector-lifecycle.js", false));
    }

    private JsonElement decode(Object response) throws Exception {
        JsonObject result = JsonParser.parseString((String) response).getAsJsonObject();
        if (!result.get("ok").getAsBoolean()) {
            throw bridge.exception(result.getAsJsonObject("error"));
        }
        JsonObject state = result.getAsJsonObject("snapshot");
        for (String name : List.of("accounts", "transactions", "recurringPayments")) {
            if (!state.get(name).isJsonArray() || state.getAsJsonArray(name).asList().stream().anyMatch(JsonElement::isJsonNull)) {
                throw new IllegalArgumentException("Collector result must contain DTO arrays");
            }
        }
        for (var value : state.getAsJsonObject("settings").entrySet()) {
            if (!value.getValue().isJsonPrimitive() || !value.getValue().getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Collector settings must contain string values");
            }
        }
        JsonElement progress = state.get("progress");
        if (!progress.isJsonPrimitive() || !progress.getAsJsonPrimitive().isNumber() || progress.getAsBigDecimal().intValueExact() < 0 || progress.getAsInt() > 100) {
            throw new IllegalArgumentException("Collector progress must be an integer between 0 and 100");
        }
        for (String name : List.of("configurationName", "configurationIdHash", "openIdJSONConfiguration", "datadomeClientId")) {
            JsonElement value = state.get(name);
            if (!value.isJsonNull() && (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())) {
                throw new IllegalArgumentException("Collector metadata must be a string or null");
            }
        }
        snapshot = bridge.gson.fromJson(state, Snapshot.class);
        return result.get("value");
    }

    private void checkNotStarted() {
        if (runtime != null || closed) {
            throw new IllegalStateException("Collector configuration is already in use");
        }
    }

    @Override
    public void stop() {
        stopRequested.set(true);
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (runtime != null) {
                runtime.close();
                runtime = null;
            }
        } finally {
            bridge.close();
        }
    }

    @Override public List<AccountDto> getAccounts() { return snapshot.accounts; }
    @Override public List<TransactionDto> getTransactions() { return snapshot.transactions; }
    @Override public List<RecurringPaymentDto> getRecurringPayments() { return snapshot.recurringPayments; }
    @Override public Map<String, String> getSettings() { return snapshot.settings; }
    @Override public String getConfigurationName() { return snapshot.configurationName; }
    @Override public String getConfigurationIdHash() { return snapshot.configurationIdHash; }
    @Override public int getProgress() { return snapshot.progress; }
    @Override public String getOpenIdJSONConfiguration() { return snapshot.openIdJSONConfiguration; }
    @Override public String getDatadomeClientId() { return snapshot.datadomeClientId; }

    /**
     * Holds the last complete lifecycle response so UI and result getters never access JNI.
     */
    private static final class Snapshot {
        List<AccountDto> accounts = List.of();
        List<TransactionDto> transactions = List.of();
        List<RecurringPaymentDto> recurringPayments = List.of();
        Map<String, String> settings = Map.of();
        String configurationName;
        String configurationIdHash;
        String openIdJSONConfiguration;
        String datadomeClientId;
        int progress;
    }
}
