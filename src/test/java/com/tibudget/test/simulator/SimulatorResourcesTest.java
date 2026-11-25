package com.tibudget.test.simulator;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

class SimulatorResourcesTest {
    @Test
    void stylesheetIsAvailableInTheSimulatorPackage() {
        assertNotNull(SimulatorWindow.class.getResource("simulator.css"), "The simulator window and dialogs need the packaged stylesheet");
        assertNotNull(SimulatorWindow.class.getResource("background.png"), "The stylesheet needs the packaged background image");
        assertNotNull(SimulatorWindow.class.getResource("application-icon.png"), "The simulator window needs the application icon");
        assertNotNull(SimulatorWindow.class.getResource("icon-tibu.png"), "The About dialog needs the Tibu icon");
    }
}
