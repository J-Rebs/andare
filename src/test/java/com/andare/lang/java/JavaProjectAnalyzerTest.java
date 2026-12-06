package com.andare.lang.java;

import com.andare.lang.ProjectStructure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaProjectAnalyzerTest {

    private final JavaProjectAnalyzer analyzer = new JavaProjectAnalyzer();

    @Test
    void analyzesMavenProjectWithDependenciesEntrypointAndTestPairing(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.acme</groupId>
                  <artifactId>demo</artifactId>
                  <version>1.0.0</version>
                  <properties>
                    <maven.compiler.release>21</maven.compiler.release>
                  </properties>
                  <dependencies>
                    <dependency>
                      <groupId>com.google.code.gson</groupId>
                      <artifactId>gson</artifactId>
                      <version>2.11.0</version>
                    </dependency>
                  </dependencies>
                </project>
                """);

        Path mainPkg = root.resolve("src/main/java/com/acme");
        Path testPkg = root.resolve("src/test/java/com/acme");
        Files.createDirectories(mainPkg);
        Files.createDirectories(testPkg);

        Files.writeString(mainPkg.resolve("App.java"), """
                package com.acme;
                public class App {
                    public static void main(String[] args) {}
                }
                """);
        Files.writeString(mainPkg.resolve("Calculator.java"), """
                package com.acme;
                public class Calculator {
                    public int add(int a, int b) { return a + b; }
                }
                """);
        Files.writeString(testPkg.resolve("CalculatorTest.java"), """
                package com.acme;
                public class CalculatorTest {
                    void addsNumbers() {}
                }
                """);

        ProjectStructure structure = analyzer.analyze(root);
        assertEquals("Maven", structure.buildSystem());
        assertEquals("Java 21", structure.runtimeVersion());
        assertTrue(structure.dependencies().contains("com.google.code.gson:gson:2.11.0"));
        assertTrue(structure.entrypoints().contains("com.acme.App"));
        assertEquals("src/test/java/com/acme/CalculatorTest.java",
                structure.testPairings().get("src/main/java/com/acme/Calculator.java"));
        assertTrue(structure.toCompactSummary(4000).contains("Calculator"));
    }

    @Test
    void analyzesGradleMultiModuleProject(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("settings.gradle.kts"), """
                rootProject.name = "sample"
                include(":core")
                include(":api")
                """);
        Files.writeString(root.resolve("build.gradle.kts"), """
                java {
                    toolchain {
                        languageVersion.set(JavaLanguageVersion.of(21))
                    }
                }
                dependencies {
                    implementation("org.slf4j:slf4j-api:2.0.12")
                }
                """);
        Path coreMain = root.resolve("core/src/main/java/org/sample");
        Files.createDirectories(coreMain);
        Files.writeString(coreMain.resolve("Engine.java"), """
                package org.sample;
                public class Engine {}
                """);

        ProjectStructure structure = analyzer.analyze(root);
        assertEquals("Gradle", structure.buildSystem());
        assertEquals("Java 21", structure.runtimeVersion());
        assertTrue(structure.modules().contains("core"));
        assertTrue(structure.modules().contains("api"));
        assertTrue(structure.dependencies().contains("org.slf4j:slf4j-api:2.0.12"));
    }
}
