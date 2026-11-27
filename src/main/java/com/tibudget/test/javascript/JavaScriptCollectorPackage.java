package com.tibudget.test.javascript;

import com.google.gson.*;
import com.tibudget.api.Input;
import com.tibudget.dto.AccountDto;
import com.tibudget.test.runner.CollectorInputs;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * Reads an unpacked JavaScript plugin using the same fixed paths as the Android package format.
 */
public final class JavaScriptCollectorPackage {
    private final Path directory;
    private final JsonObject manifest;
    private final List<CollectorInputs.Property> inputs;

    public JavaScriptCollectorPackage(Path directory) throws IOException {
        this.directory = directory.toRealPath();
        JsonElement document = JsonParser.parseString(Files.readString(resource("manifest.json")));
        if (!document.isJsonObject()) {
            throw new IllegalArgumentException("Plugin manifest.json must contain a JSON object");
        }
        manifest = document.getAsJsonObject();
        for (String name : List.of("sdk_version", "version", "author", "default_locale", "host_permissions", "inputs")) {
            if (!manifest.has(name) || manifest.get(name).isJsonNull()) {
                throw new IllegalArgumentException("Plugin manifest.json is missing required property '" + name + "'");
            }
        }
        if (!Set.of("sdk_version", "version", "author", "default_locale", "host_permissions", "inputs").containsAll(manifest.keySet())) {
            Set<String> unknown = new TreeSet<>(manifest.keySet());
            unknown.removeAll(Set.of("sdk_version", "version", "author", "default_locale", "host_permissions", "inputs"));
            throw new IllegalArgumentException("Unknown plugin manifest.json properties: " + String.join(", ", unknown));
        }
        for (String name : List.of("sdk_version", "version", "author", "default_locale")) {
            JsonElement value = manifest.get(name);
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() || value.getAsString().isBlank()) {
                throw new IllegalArgumentException("Plugin manifest.json property '" + name + "' must be a nonempty string");
            }
        }
        for (String name : List.of("host_permissions", "inputs")) {
            if (!manifest.get(name).isJsonArray()) {
                throw new IllegalArgumentException("Plugin manifest.json property '" + name + "' must be an array");
            }
        }
        Set<String> hosts = new HashSet<>();
        for (JsonElement value : manifest.getAsJsonArray("host_permissions")) {
            String host = ((String) inputValue(value, String.class)).toLowerCase(Locale.ROOT);
            if (!host.matches("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?") || !hosts.add(host)) {
                throw new IllegalArgumentException("Host permissions must be unique plain hostnames");
            }
        }
        resource("main.js");
        resource("logo.png");
        inputs = readInputs();
        messages(Locale.forLanguageTag(manifest.get("default_locale").getAsString()));
    }

    /**
     * Creates a fresh adapter; the native runtime starts only when a lifecycle method is called.
     */
    public JavaScriptCollector createCollector() {
        return new JavaScriptCollector(this);
    }

    /**
     * Returns a stable, separate workspace key for each plugin directory.
     */
    public String identity() {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(directory.toString().getBytes(StandardCharsets.UTF_8));
            return "javascript-" + HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /**
     * Returns the declared input fields in form order.
     */
    public List<CollectorInputs.Property> inputs() {
        return inputs;
    }

    /**
     * Resolves resources inside the plugin, including symbolic link targets.
     */
    public Path resource(String name) throws IOException {
        Path path = directory.resolve(name).toRealPath();
        if (!path.startsWith(directory) || !Files.isRegularFile(path)) {
            throw new IOException("Plugin resource must be a file inside its directory");
        }
        return path;
    }

    /**
     * Loads flat message maps with per-key fallback from the requested locale to the default locale.
     */
    public ResourceBundle messages(Locale locale) throws IOException {
        Map<String, String> values = new LinkedHashMap<>();
        LinkedHashSet<String> locales = new LinkedHashSet<>();
        locales.add(manifest.get("default_locale").getAsString());
        locales.add(locale.getLanguage());
        locales.add(locale.toLanguageTag());
        for (String tag : locales) {
            if (tag.isEmpty()) {
                continue;
            }
            if (!tag.matches("[A-Za-z0-9]+(?:[-_][A-Za-z0-9]+)*")) {
                throw new IllegalArgumentException("Invalid plugin locale");
            }
            String name = "_locales/" + tag + "/messages.json";
            if (!Files.exists(directory.resolve(name))) {
                if (tag.equals(manifest.get("default_locale").getAsString())) {
                    throw new IOException("Default plugin messages are missing");
                }
                continue;
            }
            JsonParser.parseString(Files.readString(resource(name))).getAsJsonObject().entrySet().forEach(entry -> {
                if (!entry.getValue().isJsonPrimitive() || !entry.getValue().getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("Plugin messages must be strings");
                }
                values.put(entry.getKey(), entry.getValue().getAsString());
            });
        }
        return new ResourceBundle() {
            @Override
            protected Object handleGetObject(String key) {
                return values.get(key);
            }

            @Override
            public Enumeration<String> getKeys() {
                return Collections.enumeration(values.keySet());
            }
        };
    }

    /**
     * Reads input values without JavaScript-style coercion of strings, booleans or fractional integers.
     * File inputs are explicit local paths granted by the simulator, never paths supplied by plugin code.
     */
    public static Object inputValue(JsonElement value, Class<?> type) {
        if (value.isJsonNull()) {
            return null;
        }
        if (type == AccountDto.class) {
            if (!value.isJsonObject()) {
                throw new IllegalArgumentException("Account inputs must be DTO objects");
            }
            return new GsonBuilder().registerTypeAdapter(Date.class, (JsonDeserializer<Date>) (date, target, context) -> (Date) inputValue(date, Date.class))
                    .create().fromJson(value, AccountDto.class);
        }
        if (!value.isJsonPrimitive()) {
            throw new IllegalArgumentException("Input must be a scalar value");
        }
        JsonPrimitive scalar = value.getAsJsonPrimitive();
        if (type == String.class || type == File.class) {
            if (!scalar.isString()) {
                throw new IllegalArgumentException("Input must be a string");
            }
            return type == File.class ? new File(scalar.getAsString()) : scalar.getAsString();
        }
        if (type == Boolean.class && scalar.isBoolean()) {
            return scalar.getAsBoolean();
        }
        if (type == Integer.class && scalar.isNumber()) {
            return scalar.getAsBigDecimal().intValueExact();
        }
        if (type == Date.class && scalar.isNumber()) {
            long milliseconds = scalar.getAsBigDecimal().longValueExact();
            if (milliseconds < -8_640_000_000_000_000L || milliseconds > 8_640_000_000_000_000L) {
                throw new IllegalArgumentException("Date input is outside the JavaScript date range");
            }
            return new Date(milliseconds);
        }
        throw new IllegalArgumentException("Input value does not match its declared type");
    }

    private List<CollectorInputs.Property> readInputs() {
        List<CollectorInputs.Property> fields = new ArrayList<>();
        Set<String> names = new HashSet<>();
        JsonArray declarations = manifest.getAsJsonArray("inputs");
        if (declarations == null) {
            throw new IllegalArgumentException("Plugin manifest needs an inputs array");
        }
        for (JsonElement declaration : declarations) {
            JsonObject input = declaration.getAsJsonObject();
            String name = input.get("name").getAsString();
            if (!name.matches("[A-Za-z_][A-Za-z0-9_]*") || !names.add(name)) {
                throw new IllegalArgumentException("Plugin inputs need unique, nonempty names");
            }
            if (!Set.of("name", "type", "defaultValue", "required", "size", "maxLength", "order", "password", "fieldset", "hideFieldset", "showFieldset", "choices").containsAll(input.keySet())) {
                throw new IllegalArgumentException("Unknown plugin input property");
            }
            String kind = input.get("type").getAsString();
            Class<?> type = switch (kind) {
                case "STRING", "CHOICE" -> String.class;
                case "INTEGER" -> Integer.class;
                case "BOOLEAN" -> Boolean.class;
                case "DATE" -> Date.class;
                case "FILE" -> File.class;
                case "ACCOUNT" -> AccountDto.class;
                default -> throw new IllegalArgumentException("Unsupported plugin input type: " + kind);
            };
            List<Object> choices = new ArrayList<>();
            if (kind.equals("CHOICE")) {
                input.getAsJsonArray("choices").forEach(choice -> choices.add(inputValue(choice, String.class)));
                if (choices.isEmpty() || choices.stream().anyMatch(choice -> ((String) choice).isBlank()) || new HashSet<>(choices).size() != choices.size()) {
                    throw new IllegalArgumentException("Choice inputs need unique choices");
                }
            }
            Object defaultValue = null;
            if (input.has("defaultValue") && !input.get("defaultValue").isJsonNull()) {
                if (type == File.class || type == AccountDto.class) {
                    throw new IllegalArgumentException("File and account inputs cannot declare non-null defaults");
                }
                JsonElement value = input.get("defaultValue");
                defaultValue = inputValue(value, type);
            }
            ManifestInput options = new ManifestInput(input);
            if (options.size() != -1 && options.size() <= 0 || options.maxlen() < -1) {
                throw new IllegalArgumentException("Invalid input size or maximum length");
            }
            if (!kind.equals("STRING") && (options.password() || options.size() != -1 || options.maxlen() != -1)) {
                throw new IllegalArgumentException("Text options require a STRING input");
            }
            if (!kind.equals("CHOICE") && input.has("choices") && !input.getAsJsonArray("choices").isEmpty()) {
                throw new IllegalArgumentException("Only CHOICE inputs may declare choices");
            }
            if (type != Boolean.class && (options.hideFieldset().length > 0 || options.showFieldset().length > 0)) {
                throw new IllegalArgumentException("Only BOOLEAN inputs may control fieldsets");
            }
            if (defaultValue instanceof String text && options.maxlen() >= 0 && text.length() > options.maxlen()
                    || defaultValue != null && !choices.isEmpty() && !choices.contains(defaultValue)) {
                throw new IllegalArgumentException("Input default does not match its constraints");
            }
            fields.add(new CollectorInputs.Property(name, type, options, defaultValue, List.copyOf(choices)));
        }
        validateFieldsets(fields);
        fields.sort(Comparator.comparingInt(field -> field.input().order()));
        return List.copyOf(fields);
    }

    private static void validateFieldsets(List<CollectorInputs.Property> fields) {
        Set<String> groups = new HashSet<>();
        fields.forEach(field -> groups.add(field.input().fieldset()));
        Map<String, Set<String>> dependencies = new HashMap<>();
        for (var field : fields) {
            Set<String> hidden = new HashSet<>(List.of(field.input().hideFieldset()));
            Set<String> shown = new HashSet<>(List.of(field.input().showFieldset()));
            if (!Collections.disjoint(hidden, shown)) {
                throw new IllegalArgumentException("A field cannot both hide and show the same group");
            }
            hidden.addAll(shown);
            for (String group : hidden) {
                if (group.isBlank() || !groups.contains(group) || group.equals(field.input().fieldset())) {
                    throw new IllegalArgumentException("Fieldset rules must target another existing group");
                }
            }
            dependencies.computeIfAbsent(field.input().fieldset(), ignored -> new HashSet<>()).addAll(hidden);
        }
        for (String group : groups) {
            checkFieldsetCycle(group, dependencies, new HashSet<>());
        }
    }

    private static void checkFieldsetCycle(String group, Map<String, Set<String>> dependencies, Set<String> path) {
        if (!path.add(group)) {
            throw new IllegalArgumentException("Cyclic fieldset rules are not supported");
        }
        for (String target : dependencies.getOrDefault(group, Set.of())) {
            checkFieldsetCycle(target, dependencies, path);
        }
        path.remove(group);
    }

    /**
     * Adapts manifest form options to the simulator's existing input model.
     */
    private record ManifestInput(JsonObject definition) implements Input {
        @Override public Class<? extends Annotation> annotationType() { return Input.class; }
        @Override public boolean required() { return bool("required", true); }
        @Override public boolean password() { return bool("password", false); }
        @Override public int size() { return number("size", -1); }
        @Override public int maxlen() { return number("maxLength", -1); }
        @Override public int order() { return number("order", -1); }
        @Override public String fieldset() { return definition.has("fieldset") ? definition.get("fieldset").getAsString() : ""; }
        @Override public String[] hideFieldset() { return strings("hideFieldset"); }
        @Override public String[] showFieldset() { return strings("showFieldset"); }

        private boolean bool(String name, boolean fallback) {
            return definition.has(name) ? (Boolean) inputValue(definition.get(name), Boolean.class) : fallback;
        }

        private int number(String name, int fallback) {
            return definition.has(name) ? definition.get(name).getAsBigDecimal().intValueExact() : fallback;
        }

        private String[] strings(String name) {
            if (!definition.has(name)) {
                return new String[0];
            }
            return definition.getAsJsonArray(name).asList().stream().map(JsonElement::getAsString).toArray(String[]::new);
        }
    }
}
