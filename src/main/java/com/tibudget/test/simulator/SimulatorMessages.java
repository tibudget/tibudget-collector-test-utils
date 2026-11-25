package com.tibudget.test.simulator;

import java.util.Locale;
import java.util.ResourceBundle;

/**
 * Read simulator interface text for the system display language, with English as the fallback.
 * Collector messages and technical logs use their own text.
 */
final class SimulatorMessages {
    private final Locale locale;
    private final ResourceBundle messages;

    SimulatorMessages(Locale locale) {
        this.locale = locale.getLanguage().equals(Locale.FRENCH.getLanguage()) ? Locale.FRENCH : Locale.ENGLISH;
        messages = ResourceBundle.getBundle("com.tibudget.test.simulator.simulator", this.locale,
                ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES));
    }

    static SimulatorMessages system() {
        return new SimulatorMessages(Locale.getDefault(Locale.Category.DISPLAY));
    }

    String get(String key, Object... arguments) {
        String value = messages.getString(key);
        return arguments.length == 0 ? value : String.format(locale, value, arguments);
    }

    String inputError(Exception failure) {
        String message = failure.getMessage();
        if (message != null && message.startsWith("Required input: ")) return get("inputs.required", message.substring("Required input: ".length()));
        if ("Input exceeds its maximum length".equals(message)) return get("inputs.tooLong");
        if ("Unsupported input type".equals(message)) return get("inputs.unsupportedType");
        if (message != null && message.startsWith("Expected ") && message.endsWith(" input")) {
            return get("inputs.expectedType", message.substring("Expected ".length(), message.length() - " input".length()));
        }
        return message == null ? get("inputs.invalid", failure.getClass().getSimpleName()) : message;
    }
}
