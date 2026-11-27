package com.tibudget.test.runner;

import com.tibudget.test.diagnostics.DiagnosticRedactor;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.tibudget.api.CollectorPlugin;
import com.tibudget.test.javascript.JavaScriptCollector;
import com.tibudget.api.Input;
import com.tibudget.api.exceptions.ParameterError;
import com.tibudget.dto.MessageDto;

import java.beans.Introspector;
import java.beans.PropertyDescriptor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Supplier;

/**
 * Read, validate and apply Java {@link Input} declarations or JavaScript manifest fields.
 * Java collectors retain their documented getter/setter contract.
 */
public final class CollectorInputs {
    private static final Gson JSON = new GsonBuilder().serializeNulls()
            .registerTypeAdapter(Date.class, (com.google.gson.JsonSerializer<Date>) (date, type, context) -> new com.google.gson.JsonPrimitive(date.getTime()))
            .registerTypeAdapter(java.io.File.class, (com.google.gson.JsonSerializer<java.io.File>) (file, type, context) -> new com.google.gson.JsonPrimitive(file.getPath()))
            .registerTypeAdapter(java.io.File.class, (com.google.gson.JsonDeserializer<java.io.File>) (value, type, context) -> new java.io.File(value.getAsString()))
            .create();
    private final List<Property> properties = new ArrayList<>();
    private final Map<String, PropertyDescriptor> descriptors = new HashMap<>();
    private final Supplier<CollectorPlugin> factory;
    private final ResourceBundle messages;

    public CollectorInputs(Supplier<CollectorPlugin> factory, ResourceBundle messages) throws Exception {
        this.factory = factory;
        this.messages = messages;
        CollectorPlugin collector = factory.get();
        if (collector instanceof JavaScriptCollector javascript) {
            properties.addAll(javascript.plugin().inputs());
            return;
        }
        for (PropertyDescriptor descriptor : Introspector.getBeanInfo(collector.getClass()).getPropertyDescriptors()) descriptors.put(descriptor.getName(), descriptor);
        Set<String> names = new HashSet<>();
        for (Class<?> type = collector.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                Input input = field.getAnnotation(Input.class);
                if (input == null) continue;
                PropertyDescriptor descriptor = descriptors.get(field.getName());
                if (!names.add(field.getName()) || Modifier.isStatic(field.getModifiers()) || Modifier.isFinal(field.getModifiers()) || descriptor == null
                        || descriptor.getReadMethod() == null || descriptor.getWriteMethod() == null || descriptor.getPropertyType() != field.getType()) {
                    throw new IllegalStateException("Input needs a unique name and matching public getter/setter: " + field.getName());
                }
                Class<?> valueType = field.getType();
                if (!supported(valueType) || input.password() && valueType != String.class) throw new IllegalStateException("Unsupported input type: " + field.getName());
                properties.add(new Property(field.getName(), valueType, input, descriptor.getReadMethod().invoke(collector)));
            }
        }
        properties.sort(Comparator.comparingInt((Property property) -> property.input.order()).thenComparing(Property::name));
    }

    /**
     * Return the input definitions in form order.
     */
    public List<Property> properties() {
        return List.copyOf(properties);
    }

    /**
     * Validate the submitted values on a separate collector instance.
     */
    public void validate(Map<String, Object> values) throws Exception {
        CollectorPlugin candidate = factory.get();
        try {
            apply(candidate, values);
            List<MessageDto> errors = candidate.validate().stream().filter(message -> message.getType() == MessageDto.MessageType.ERROR).toList();
            if (!errors.isEmpty()) {
                throw new IllegalArgumentException(errors.stream().map(error -> message(error.getMessageKey(), error.getMessageKey()))
                        .reduce((first, next) -> first + "\n" + next).orElse("Invalid inputs"));
            }
        } finally {
            closeJavaScript(candidate);
        }
    }

    public JsonArray schema() {
        JsonArray schema = new JsonArray();
        for (Property property : properties) {
            JsonObject input = new JsonObject();
            input.addProperty("name", property.name);
            input.addProperty("type", property.type.getSimpleName());
            input.addProperty("required", property.input.required());
            input.addProperty("password", property.input.password());
            input.addProperty("maxLength", property.input.maxlen());
            if (!property.choices.isEmpty()) input.add("choices", JSON.toJsonTree(property.choices));
            schema.add(input);
        }
        return schema;
    }

    public void checkNames(JsonObject saved) {
        Set<String> names = new HashSet<>();
        properties.forEach(property -> names.add(property.name));
        if (!names.containsAll(saved.keySet())) throw new IllegalArgumentException("Unknown collector input name");
    }

    public JsonObject savedValues(Map<String, Object> values) {
        return JSON.toJsonTree(values).getAsJsonObject();
    }

    public Map<String, Object> restore(JsonObject saved, DiagnosticRedactor redactor) throws Exception {
        Map<String, Object> values = new LinkedHashMap<>();
        for (Property property : properties) {
            if (!saved.has(property.name) && descriptors.containsKey(property.name)) {
                continue;
            }
            Object value = property.defaultValue;
            if (saved.has(property.name)) {
                value = descriptors.containsKey(property.name) ? JSON.fromJson(saved.get(property.name), property.type)
                        : com.tibudget.test.javascript.JavaScriptCollectorPackage.inputValue(saved.get(property.name), property.type);
            }
            values.put(property.name, value);
        }
        protect(values, redactor);
        CollectorPlugin candidate = factory.get();
        try {
            apply(candidate, values);
            if (candidate.validate().stream().anyMatch(message -> message.getType() == MessageDto.MessageType.ERROR)) {
                throw new IllegalArgumentException("Saved inputs need validation in Settings");
            }
            return values;
        } finally {
            closeJavaScript(candidate);
        }
    }

    private static void closeJavaScript(CollectorPlugin collector) {
        if (collector instanceof JavaScriptCollector javascript) {
            javascript.close();
        }
    }

    public void apply(CollectorPlugin collector, Map<String, Object> values) throws Exception {
        if (collector instanceof JavaScriptCollector javascript) {
            javascript.configure(values);
            return;
        }
        for (Property property : properties) {
            if (!values.containsKey(property.name)) continue;
            try {
                descriptors.get(property.name).getWriteMethod().invoke(collector, values.get(property.name));
            } catch (InvocationTargetException failure) {
                String key = failure.getCause() instanceof ParameterError error ? error.getMessage() : "Input setter failed";
                throw new IllegalArgumentException(property.name + ": " + message(key, key));
            }
        }
    }

    public String identity(Map<String, Object> values) throws Exception {
        StringBuilder identity = new StringBuilder();
        for (Property property : properties) {
            if (!property.input.password()) identity.append(property.name).append('=').append(values.get(property.name)).append('\n');
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity.toString().getBytes(StandardCharsets.UTF_8)));
    }

    public void protect(Map<String, Object> values, DiagnosticRedactor redactor) {
        for (Property property : properties) {
            Object value = values.get(property.name);
            if (value instanceof String text && (property.input.password() || redactor.sensitive(property.name))) redactor.remember(text);
        }
    }

    private String message(String key, String fallback) {
        return messages != null && messages.containsKey(key) ? messages.getString(key) : fallback;
    }

    private static boolean supported(Class<?> type) {
        return type == String.class || type == Boolean.class || type == boolean.class || type == Character.class || type == char.class || type.isEnum()
                || type == Byte.class || type == byte.class || type == Short.class || type == short.class || type == Integer.class || type == int.class
                || type == Long.class || type == long.class || type == Float.class || type == float.class || type == Double.class || type == double.class;
    }

    public static Object convert(String text, Class<?> type, Input input) {
        if (text.isEmpty() && !input.required() && !type.isPrimitive()) return null;
        if (input.maxlen() >= 0 && text.length() > input.maxlen()) throw new IllegalArgumentException("Input exceeds its maximum length");
        if (type == String.class) return text;
        if (type == Date.class) return new Date(Long.parseLong(text));
        if (type == java.io.File.class) return new java.io.File(text);
        if (type == com.tibudget.dto.AccountDto.class) return JSON.fromJson(text, type);
        try {
            if (type == char.class || type == Character.class) {
                if (text.length() != 1) throw new IllegalArgumentException();
                return text.charAt(0);
            }
            if (type == byte.class || type == Byte.class) return Byte.valueOf(text);
            if (type == short.class || type == Short.class) return Short.valueOf(text);
            if (type == int.class || type == Integer.class) return Integer.valueOf(text);
            if (type == long.class || type == Long.class) return Long.valueOf(text);
            if (type == float.class || type == Float.class) {
                float value = Float.parseFloat(text);
                if (!Float.isFinite(value)) throw new IllegalArgumentException();
                return value;
            }
            if (type == double.class || type == Double.class) {
                double value = Double.parseDouble(text);
                if (!Double.isFinite(value)) throw new IllegalArgumentException();
                return value;
            }
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Expected " + type.getSimpleName() + " input");
        }
        throw new IllegalArgumentException("Unsupported input type");
    }

    /**
     * Describe an input using the {@link Input} contract and its default value.
     */
    public record Property(String name, Class<?> type, Input input, Object defaultValue, List<Object> choices) {
        public Property(String name, Class<?> type, Input input, Object defaultValue) {
            this(name, type, input, defaultValue, type.isEnum() ? List.of(type.getEnumConstants()) : List.of());
        }
    }
}
