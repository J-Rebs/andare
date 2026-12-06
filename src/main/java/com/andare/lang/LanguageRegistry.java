package com.andare.lang;

import com.andare.lang.java.JavaLanguagePack;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Registry of available {@link LanguagePack} implementations.
 * Built-in packs are registered first, followed by any {@link ServiceLoader} packs.
 */
public final class LanguageRegistry {

    private final List<LanguagePack> packs = new ArrayList<>();

    public LanguageRegistry() {
        this(true);
    }

    public LanguageRegistry(boolean loadServiceProviders) {
        packs.add(new JavaLanguagePack());
        if (loadServiceProviders) {
            for (LanguagePack pack : ServiceLoader.load(LanguagePack.class)) {
                register(pack);
            }
        }
    }

    public synchronized void register(LanguagePack pack) {
        if (pack == null) {
            return;
        }
        packs.removeIf(existing -> existing.id().equalsIgnoreCase(pack.id()));
        packs.add(pack);
    }

    public synchronized List<LanguagePack> all() {
        return List.copyOf(packs);
    }

    public synchronized Optional<LanguagePack> findById(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        String target = id.trim().toLowerCase(Locale.ROOT);
        for (LanguagePack pack : packs) {
            if (pack.id().equalsIgnoreCase(target)) {
                return Optional.of(pack);
            }
        }
        return Optional.empty();
    }

    public synchronized Optional<LanguagePack> findForFile(Path file) {
        if (file == null || file.getFileName() == null) {
            return Optional.empty();
        }
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        for (LanguagePack pack : packs) {
            for (String ext : pack.fileExtensions()) {
                String normalizedExt = ext.startsWith(".") ? ext.toLowerCase(Locale.ROOT) : "." + ext.toLowerCase(Locale.ROOT);
                if (name.endsWith(normalizedExt)) {
                    return Optional.of(pack);
                }
            }
        }
        return Optional.empty();
    }

    public synchronized Optional<LanguagePack> detectForWorkspace(Path root) {
        if (root == null) {
            return Optional.empty();
        }
        for (LanguagePack pack : packs) {
            if (pack.detectProject(root)) {
                return Optional.of(pack);
            }
        }
        return Optional.empty();
    }
}
