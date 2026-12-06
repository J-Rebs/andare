package com.andare.lang.java;

import com.andare.lang.ProjectStructure;
import com.andare.lang.SourceSymbol;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Analyzes Maven, Gradle, or plain Java project directories into a {@link ProjectStructure}.
 */
public final class JavaProjectAnalyzer {

    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", "target", "build", ".gradle", "node_modules", ".idea", ".vscode", ".andare");
    private static final int MAX_FILES = 500;
    private static final Pattern GRADLE_DEP_PATTERN =
            Pattern.compile("(?:implementation|api|compileOnly|runtimeOnly|testImplementation|testRuntimeOnly)\\s*\\(?\\s*[\"']([^\"']+)[\"']\\s*\\)?");
    private static final Pattern GRADLE_INCLUDE_PATTERN =
            Pattern.compile("include\\s*\\(?\\s*[\"']([^\"']+)[\"']\\s*\\)?");
    private static final Pattern GRADLE_JAVA_VERSION_PATTERN =
            Pattern.compile("(?:JavaLanguageVersion\\.of\\s*\\(|sourceCompatibility\\s*=\\s*(?:JavaVersion\\.VERSION_|[\"'])?|VERSION_)(\\d+)");

    private final JavaSourceParser parser = new JavaSourceParser();

    public boolean isJavaProject(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return false;
        }
        if (Files.exists(root.resolve("pom.xml"))
                || Files.exists(root.resolve("build.gradle"))
                || Files.exists(root.resolve("build.gradle.kts"))
                || Files.exists(root.resolve("src/main/java"))) {
            return true;
        }
        try (var stream = Files.walk(root, 4)) {
            return stream.anyMatch(p -> Files.isRegularFile(p) && p.toString().endsWith(".java"));
        } catch (IOException e) {
            return false;
        }
    }

    public ProjectStructure analyze(Path root) throws IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        String buildSystem = detectBuildSystem(normalizedRoot);
        List<String> modules = new ArrayList<>();
        List<String> dependencies = new ArrayList<>();
        String javaVersion = "unknown";

        if ("Maven".equals(buildSystem)) {
            MavenInfo info = parsePom(normalizedRoot.resolve("pom.xml"));
            javaVersion = info.javaVersion();
            modules.addAll(info.modules());
            dependencies.addAll(info.dependencies());
            for (String mod : info.modules()) {
                Path modPom = normalizedRoot.resolve(mod).resolve("pom.xml");
                if (Files.isRegularFile(modPom)) {
                    MavenInfo sub = parsePom(modPom);
                    for (String dep : sub.dependencies()) {
                        if (!dependencies.contains(dep)) {
                            dependencies.add(dep);
                        }
                    }
                }
            }
        } else if ("Gradle".equals(buildSystem)) {
            GradleInfo info = parseGradle(normalizedRoot);
            javaVersion = info.javaVersion();
            modules.addAll(info.modules());
            dependencies.addAll(info.dependencies());
        }

        List<Path> javaFiles = collectJavaFiles(normalizedRoot);
        Set<Path> sourceRoots = new LinkedHashSet<>();
        Set<Path> testRoots = new LinkedHashSet<>();
        Map<String, List<SourceSymbol>> typesByPackage = new LinkedHashMap<>();
        List<String> entrypoints = new ArrayList<>();

        Map<String, SourceSymbol> mainClassesByName = new LinkedHashMap<>();
        Map<String, SourceSymbol> testClassesByBase = new LinkedHashMap<>();

        for (Path file : javaFiles) {
            Path rel = normalizedRoot.relativize(file);
            String relStr = rel.toString().replace('\\', '/');
            boolean isTest = relStr.contains("/src/test/") || relStr.startsWith("src/test/");
            Path rootCandidate = inferJavaRoot(normalizedRoot, rel);
            if (rootCandidate != null) {
                if (isTest) {
                    testRoots.add(rootCandidate);
                } else {
                    sourceRoots.add(rootCandidate);
                }
            }

            String content = Files.readString(file, StandardCharsets.UTF_8);
            String pkg = parser.extractPackage(content);
            List<SourceSymbol> symbols = parser.parseWithFilePath(file, content);

            for (SourceSymbol sym : symbols) {
                if (sym.isType()) {
                    typesByPackage.computeIfAbsent(pkg, k -> new ArrayList<>()).add(sym);
                    if (isTest) {
                        String base = stripTestSuffix(sym.name());
                        testClassesByBase.putIfAbsent(base, sym);
                    } else if (sym.parentType().isEmpty()) {
                        mainClassesByName.putIfAbsent(sym.name(), sym);
                    }
                    if (sym.annotations().contains("@SpringBootApplication")
                            && !entrypoints.contains(sym.qualifiedName())) {
                        entrypoints.add(sym.qualifiedName());
                    }
                } else if ("method".equals(sym.kind())
                        && "main".equals(sym.name())
                        && sym.signature().contains("static")
                        && sym.signature().contains("String")) {
                    String owner = sym.qualifiedName().contains("#")
                            ? sym.qualifiedName().substring(0, sym.qualifiedName().indexOf('#'))
                            : sym.parentType();
                    if (!entrypoints.contains(owner)) {
                        entrypoints.add(owner);
                    }
                }
            }
        }

        Map<String, String> testPairings = new LinkedHashMap<>();
        for (Map.Entry<String, SourceSymbol> entry : mainClassesByName.entrySet()) {
            SourceSymbol testSym = testClassesByBase.get(entry.getKey());
            if (testSym != null) {
                testPairings.put(
                        normalizedRoot.relativize(entry.getValue().file()).toString(),
                        normalizedRoot.relativize(testSym.file()).toString());
            }
        }

        return new ProjectStructure(
                "java",
                buildSystem,
                "Java " + javaVersion,
                normalizedRoot,
                modules,
                List.copyOf(sourceRoots),
                List.copyOf(testRoots),
                dependencies,
                typesByPackage,
                entrypoints,
                testPairings);
    }

    private static String detectBuildSystem(Path root) {
        if (Files.isRegularFile(root.resolve("pom.xml"))) {
            return "Maven";
        }
        if (Files.isRegularFile(root.resolve("build.gradle"))
                || Files.isRegularFile(root.resolve("build.gradle.kts"))) {
            return "Gradle";
        }
        return "Plain Java";
    }

    private record MavenInfo(String javaVersion, List<String> modules, List<String> dependencies) {}

    private static MavenInfo parsePom(Path pomPath) {
        String javaVer = "unknown";
        List<String> modules = new ArrayList<>();
        List<String> deps = new ArrayList<>();
        if (!Files.isRegularFile(pomPath)) {
            return new MavenInfo(javaVer, modules, deps);
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            Document doc = factory.newDocumentBuilder().parse(pomPath.toFile());
            Element root = doc.getDocumentElement();

            String release = firstTextByTag(root, "maven.compiler.release");
            String source = firstTextByTag(root, "maven.compiler.source");
            String javaVersionProp = firstTextByTag(root, "java.version");
            if (!release.isEmpty()) {
                javaVer = release;
            } else if (!source.isEmpty()) {
                javaVer = source;
            } else if (!javaVersionProp.isEmpty()) {
                javaVer = javaVersionProp;
            }

            NodeList modNodes = root.getElementsByTagName("module");
            for (int i = 0; i < modNodes.getLength(); i++) {
                String text = modNodes.item(i).getTextContent().trim();
                if (!text.isEmpty() && !modules.contains(text)) {
                    modules.add(text);
                }
            }

            NodeList depNodes = root.getElementsByTagName("dependency");
            for (int i = 0; i < depNodes.getLength(); i++) {
                Node node = depNodes.item(i);
                if (node instanceof Element el) {
                    String g = directChildText(el, "groupId");
                    String a = directChildText(el, "artifactId");
                    String v = directChildText(el, "version");
                    if (!a.isEmpty()) {
                        String label = g.isEmpty() ? a : g + ":" + a;
                        if (!v.isEmpty()) {
                            label += ":" + v;
                        }
                        if (!deps.contains(label)) {
                            deps.add(label);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall back to defaults on malformed pom.xml.
        }
        return new MavenInfo(javaVer, modules, deps);
    }

    private record GradleInfo(String javaVersion, List<String> modules, List<String> dependencies) {}

    private static GradleInfo parseGradle(Path root) {
        String javaVer = "unknown";
        List<String> modules = new ArrayList<>();
        List<String> deps = new ArrayList<>();

        for (String name : List.of("settings.gradle", "settings.gradle.kts")) {
            Path settings = root.resolve(name);
            if (Files.isRegularFile(settings)) {
                try {
                    String content = Files.readString(settings, StandardCharsets.UTF_8);
                    Matcher m = GRADLE_INCLUDE_PATTERN.matcher(content);
                    while (m.find()) {
                        modules.add(m.group(1).replace(":", ""));
                    }
                } catch (IOException ignored) {
                    // Best-effort settings parse.
                }
            }
        }

        for (String name : List.of("build.gradle", "build.gradle.kts")) {
            Path build = root.resolve(name);
            if (Files.isRegularFile(build)) {
                try {
                    String content = Files.readString(build, StandardCharsets.UTF_8);
                    Matcher vm = GRADLE_JAVA_VERSION_PATTERN.matcher(content);
                    if (vm.find()) {
                        javaVer = vm.group(1);
                    }
                    Matcher dm = GRADLE_DEP_PATTERN.matcher(content);
                    while (dm.find()) {
                        String dep = dm.group(1);
                        if (!deps.contains(dep)) {
                            deps.add(dep);
                        }
                    }
                } catch (IOException ignored) {
                    // Best-effort build parse.
                }
            }
        }
        return new GradleInfo(javaVer, modules, deps);
    }

    private static String firstTextByTag(Element root, String tag) {
        NodeList list = root.getElementsByTagName(tag);
        if (list.getLength() > 0) {
            return list.item(0).getTextContent().trim();
        }
        return "";
    }

    private static String directChildText(Element parent, String tag) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element el && tag.equals(el.getTagName())) {
                return el.getTextContent().trim();
            }
        }
        return "";
    }

    private static List<Path> collectJavaFiles(Path root) throws IOException {
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(root)) {
                    String name = dir.getFileName().toString();
                    if (IGNORED_DIRS.contains(name) || name.startsWith(".")) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (file.getFileName().toString().endsWith(".java")) {
                    files.add(file);
                    if (files.size() >= MAX_FILES) {
                        return FileVisitResult.TERMINATE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    private static Path inferJavaRoot(Path root, Path relFile) {
        String s = relFile.toString().replace('\\', '/');
        int mainIdx = s.indexOf("src/main/java/");
        if (mainIdx >= 0) {
            return root.resolve(s.substring(0, mainIdx + "src/main/java".length()));
        }
        int testIdx = s.indexOf("src/test/java/");
        if (testIdx >= 0) {
            return root.resolve(s.substring(0, testIdx + "src/test/java".length()));
        }
        if (s.startsWith("src/")) {
            return root.resolve("src");
        }
        return root;
    }

    private static String stripTestSuffix(String name) {
        if (name.endsWith("Tests")) {
            return name.substring(0, name.length() - 5);
        }
        if (name.endsWith("Test")) {
            return name.substring(0, name.length() - 4);
        }
        if (name.endsWith("IT")) {
            return name.substring(0, name.length() - 2);
        }
        return name;
    }
}
