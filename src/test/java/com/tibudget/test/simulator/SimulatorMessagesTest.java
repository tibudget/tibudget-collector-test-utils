package com.tibudget.test.simulator;

import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.ResourceBundle;

import static org.junit.jupiter.api.Assertions.*;

class SimulatorMessagesTest {
    @Test
    void usesFrenchForFrenchLocalesAndEnglishForOtherLanguages() {
        assertEquals("▶  Collecter", new SimulatorMessages(Locale.FRANCE).get("button.collect"));
        assertEquals("▶  Collecter", new SimulatorMessages(Locale.CANADA_FRENCH).get("button.collect"));
        assertEquals("▶  Collect", new SimulatorMessages(Locale.US).get("button.collect"));
        assertEquals("▶  Collect", new SimulatorMessages(Locale.GERMANY).get("button.collect"));
        assertEquals("▶  Collect", new SimulatorMessages(Locale.ROOT).get("button.collect"));
    }

    @Test
    void followsTheSystemDisplayLanguageAndKeepsEnglishAsTheFallback() {
        Locale original = Locale.getDefault(Locale.Category.DISPLAY);
        try {
            Locale.setDefault(Locale.Category.DISPLAY, Locale.FRANCE);
            assertEquals("Collecter et enregistrer", SimulatorMessages.system().get("button.record"));
            assertEquals("Collect & Record", new SimulatorMessages(Locale.JAPAN).get("button.record"));

            Locale.setDefault(Locale.Category.DISPLAY, Locale.UK);
            assertEquals("Collect & Record", SimulatorMessages.system().get("button.record"));
        } finally {
            Locale.setDefault(Locale.Category.DISPLAY, original);
        }
    }

    @Test
    void providesEveryTranslationAndFormatsHelpWithApostrophesAndPaths() {
        var control = ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES);
        ResourceBundle english = ResourceBundle.getBundle("com.tibudget.test.simulator.simulator", Locale.ROOT, control);
        ResourceBundle french = ResourceBundle.getBundle("com.tibudget.test.simulator.simulator", Locale.FRENCH, control);
        // ResourceBundle normally hides missing translations by falling back to the base bundle.
        assertEquals(english.keySet(), french.keySet());
        var frenchFile = new java.util.Properties();
        try (var stream = getClass().getResourceAsStream("simulator_fr.properties")) {
            assertNotNull(stream);
            frenchFile.load(new java.io.InputStreamReader(stream, java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException failure) {
            fail(failure);
        }
        assertEquals(english.keySet(), frenchFile.stringPropertyNames());
        for (String key : english.keySet()) {
            assertFalse(english.getString(key).isBlank(), key);
            assertFalse(french.getString(key).isBlank(), key);
        }

        String help = new SimulatorMessages(Locale.FRANCE).get("about.content", 1000, "/tmp/state.json", "/tmp/cookies.bin", "/tmp/downloads", "/tmp/scenarios");
        assertTrue(help.contains("1000 derniers échanges HTTP"));
        assertTrue(help.contains("l’état de la collecte"));
        assertTrue(help.contains("État local : /tmp/state.json"));
        assertFalse(help.contains("%s"));
    }

    @Test
    void translatesInputErrorsWithoutChangingCollectorMessages() {
        SimulatorMessages french = new SimulatorMessages(Locale.FRENCH);
        assertEquals("Champ obligatoire : login", french.inputError(new IllegalArgumentException("Required input: login")));
        assertEquals("Valeur de type int attendue", french.inputError(new IllegalArgumentException("Expected int input")));
        assertEquals("Le champ dépasse sa longueur maximale", french.inputError(new IllegalArgumentException("Input exceeds its maximum length")));
        assertEquals("Message du collecteur", french.inputError(new IllegalArgumentException("Message du collecteur")));
    }
}
