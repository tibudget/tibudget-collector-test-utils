package com.tibudget.test.simulator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@EnabledOnOs({OS.LINUX, OS.MAC})
class SimulatorLauncherTest {
    @TempDir Path temp;

    @Test
    void preparesMissingClasspathAndPreservesArgumentsAndWorkingDirectory() throws Exception {
        Path project = prepareLauncher("mkdir -p \"$(dirname \"$0\")/target\"\nprintf '%s' 'dependency with spaces.jar' > \"$(dirname \"$0\")/target/simulator-classpath.txt\"\n");
        Path javaHome = temp.resolve("jdk with spaces");
        Files.createDirectories(javaHome.resolve("bin"));
        Path arguments = temp.resolve("arguments.txt");
        writeExecutable(javaHome.resolve("bin/java"), "printf '%s\\n' \"$PWD\" \"$@\" > \"$LAUNCHER_ARGUMENTS\"\n");

        ProcessBuilder builder = new ProcessBuilder(project.resolve("simulate").toString(), "--plugin-dir", "plugin with spaces");
        builder.directory(temp.toFile());
        builder.environment().put("JAVA_HOME", javaHome.toString());
        builder.environment().put("LAUNCHER_ARGUMENTS", arguments.toString());
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), new String(process.getErrorStream().readAllBytes()));
            assertEquals(List.of(temp.toRealPath().toString(), "-cp", project + "/target/classes:dependency with spaces.jar",
                    "com.tibudget.test.simulator.TibuSimulator", "--plugin-dir", "plugin with spaces"), Files.readAllLines(arguments));
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void stopsWhenMavenFails() throws Exception {
        Path project = prepareLauncher("exit 42\n");
        Process process = new ProcessBuilder(project.resolve("simulate").toString()).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(42, process.exitValue());
            assertFalse(Files.exists(project.resolve("target")));
        } finally {
            process.destroyForcibly();
        }
    }

    private Path prepareLauncher(String mavenScript) throws Exception {
        Path project = Files.createDirectories(temp.resolve("project with spaces"));
        Path launcher = Files.copy(Path.of("simulate"), project.resolve("simulate"));
        assertTrue(launcher.toFile().setExecutable(true));
        writeExecutable(project.resolve("mvnw"), mavenScript);
        return project;
    }

    private void writeExecutable(Path path, String script) throws Exception {
        Files.writeString(path, "#!/bin/sh\nset -eu\n" + script);
        assertTrue(path.toFile().setExecutable(true));
    }
}
