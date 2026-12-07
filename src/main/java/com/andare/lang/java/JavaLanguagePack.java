package com.andare.lang.java;

import com.andare.lang.LanguagePack;
import com.andare.lang.LogIssue;
import com.andare.lang.ProjectStructure;
import com.andare.lang.SourceSymbol;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * First-class {@link LanguagePack} for Java (Maven, Gradle, and plain Java projects).
 */
public final class JavaLanguagePack implements LanguagePack {

    private final JavaProjectAnalyzer projectAnalyzer = new JavaProjectAnalyzer();
    private final JavaSourceParser sourceParser = new JavaSourceParser();
    private final JavaLogAnalyzer logAnalyzer = new JavaLogAnalyzer();
    private final JavaAstRepoMapper astRepoMapper = new JavaAstRepoMapper();

    @Override
    public String id() {
        return "java";
    }

    @Override
    public String displayName() {
        return "Java (Maven / Gradle)";
    }

    @Override
    public Set<String> fileExtensions() {
        return Set.of(".java");
    }

    @Override
    public boolean detectProject(Path root) {
        return projectAnalyzer.isJavaProject(root);
    }

    @Override
    public ProjectStructure analyzeProject(Path root) throws IOException {
        return projectAnalyzer.analyze(root);
    }

    @Override
    public String buildDenseRepoMap(Path root, int maxChars) throws IOException {
        return astRepoMapper.buildDenseMap(root, maxChars);
    }

    @Override
    public String buildBm25RepoSlice(Path root, String query, int topK, int maxChars) throws IOException {
        return astRepoMapper.buildBm25Slice(root, query, topK, maxChars);
    }

    public JavaAstRepoMapper astRepoMapper() {
        return astRepoMapper;
    }

    @Override
    public List<SourceSymbol> parseFile(Path file, String content) {
        return sourceParser.parseWithFilePath(file, content);
    }

    @Override
    public List<LogIssue> parseLog(String logContent, Path projectRoot) {
        return logAnalyzer.parseLog(logContent, projectRoot);
    }

    @Override
    public Optional<List<String>> defaultBuildCommand(Path root) {
        if (root == null) {
            return Optional.empty();
        }
        if (Files.isRegularFile(root.resolve("pom.xml"))) {
            String mvn = Files.isExecutable(root.resolve("mvnw")) ? "./mvnw" : "mvn";
            return Optional.of(List.of(mvn, "-q", "test-compile"));
        }
        if (Files.isRegularFile(root.resolve("build.gradle"))
                || Files.isRegularFile(root.resolve("build.gradle.kts"))) {
            String gradle = Files.isExecutable(root.resolve("gradlew")) ? "./gradlew" : "gradle";
            return Optional.of(List.of(gradle, "testClasses"));
        }
        return Optional.empty();
    }

    @Override
    public Optional<List<String>> defaultTestCommand(Path root, String targetTest) {
        if (root == null) {
            return Optional.empty();
        }
        boolean hasTarget = targetTest != null && !targetTest.isBlank();
        if (Files.isRegularFile(root.resolve("pom.xml"))) {
            String mvn = Files.isExecutable(root.resolve("mvnw")) ? "./mvnw" : "mvn";
            if (hasTarget) {
                return Optional.of(List.of(mvn, "test", "-Dtest=" + targetTest.trim()));
            }
            return Optional.of(List.of(mvn, "test"));
        }
        if (Files.isRegularFile(root.resolve("build.gradle"))
                || Files.isRegularFile(root.resolve("build.gradle.kts"))) {
            String gradle = Files.isExecutable(root.resolve("gradlew")) ? "./gradlew" : "gradle";
            if (hasTarget) {
                return Optional.of(List.of(gradle, "test", "--tests", targetTest.trim()));
            }
            return Optional.of(List.of(gradle, "test"));
        }
        return Optional.empty();
    }
}
