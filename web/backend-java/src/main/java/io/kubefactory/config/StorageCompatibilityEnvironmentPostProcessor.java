package io.kubefactory.config;

import io.kubefactory.credential.MasterKeyProvider;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;

/** Chooses storage before datasource creation without moving or rewriting historical state. */
public final class StorageCompatibilityEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {
    @Override
    public int getOrder() { return ConfigDataEnvironmentPostProcessor.ORDER + 1; }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        applyLegacyPropertyAliases(environment);
        Path directory = Path.of(environment.getProperty("kubefactory.data-dir", "data"))
                .toAbsolutePath().normalize();
        if (directory.toString().contains(";")) throw new IllegalStateException("数据目录不能包含分号");
        // An explicit URL is never rewritten; existing local data still requires its original key.
        if (environment.containsProperty("spring.datasource.url")) {
            Path database = localDatabaseFile(environment.getProperty("spring.datasource.url"));
            if (database != null) {
                boolean exists = Files.exists(database, LinkOption.NOFOLLOW_LINKS);
                if (exists) requireDatabaseFile(database);
                prepareKey(environment, directory, exists);
            }
            return;
        }
        Path legacy = directory.resolve("kubefoundry.mv.db");
        Path current = directory.resolve("kubefactory.mv.db");
        boolean hasLegacy = Files.exists(legacy, LinkOption.NOFOLLOW_LINKS);
        boolean hasCurrent = Files.exists(current, LinkOption.NOFOLLOW_LINKS);
        if (hasLegacy) requireDatabaseFile(legacy);
        if (hasCurrent) requireDatabaseFile(current);
        if (hasLegacy && hasCurrent) {
            throw new IllegalStateException("新旧数据库同时存在，请显式配置 spring.datasource.url，禁止自动选择数据库");
        }
        Map<String, Object> values = new LinkedHashMap<>();
        prepareKey(environment, directory, hasLegacy || hasCurrent);
        String basename = hasLegacy ? "kubefoundry" : "kubefactory";
        values.put("spring.datasource.url", "jdbc:h2:file:"
                + directory.resolve(basename).toString().replace('\\', '/')
                + ";MODE=PostgreSQL" + (hasLegacy || hasCurrent ? ";IFEXISTS=TRUE" : ""));
        environment.getPropertySources().addFirst(new MapPropertySource("kubefactory-storage-compatibility", values));
    }

    private static void prepareKey(ConfigurableEnvironment environment, Path directory, boolean existingDatabase) {
        MasterKeyProvider keys = new MasterKeyProvider();
        if (existingDatabase) {
            keys.loadExisting(directory);
            environment.getPropertySources().addFirst(new MapPropertySource("kubefactory-existing-storage-key",
                    Map.of("kubefactory.storage.require-existing-master-key", true)));
        } else {
            // Initialize a fresh key before H2 can create its first database, including on an empty first boot.
            keys.loadOrCreate(directory);
        }
    }

    private static Path localDatabaseFile(String url) {
        if (url == null || !url.startsWith("jdbc:h2:")) return null;
        String file = url.substring("jdbc:h2:".length()).split(";", 2)[0];
        if (file.startsWith("file:")) file = file.substring("file:".length());
        else if (file.startsWith("mem:") || file.startsWith("tcp:") || file.startsWith("ssl:")
                || file.startsWith("zip:")) return null;
        if (file.isEmpty()) return null;
        if (file.startsWith("~/")) file = System.getProperty("user.home") + file.substring(1);
        return Path.of(file + ".mv.db").toAbsolutePath().normalize();
    }

    private static void requireDatabaseFile(Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(file) || !Files.isWritable(file)) {
            throw new IllegalStateException("数据库必须是当前服务账户可读写的普通文件，不能是符号链接");
        }
    }

    /** Legacy explicit properties override defaults, while an equally-prioritized new property wins. */
    private static void applyLegacyPropertyAliases(ConfigurableEnvironment environment) {
        Set<String> legacyNames = new LinkedHashSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (source instanceof EnumerablePropertySource<?> enumerable) {
                for (String name : enumerable.getPropertyNames()) {
                    if (name.startsWith("kubefoundry.")) legacyNames.add(name);
                }
            }
        }
        Map<String, Object> aliases = new LinkedHashMap<>();
        for (String legacy : legacyNames) {
            String current = "kubefactory." + legacy.substring("kubefoundry.".length());
            for (PropertySource<?> source : environment.getPropertySources()) {
                if ("configurationProperties".equals(source.getName())) continue;
                if (source.getProperty(current) != null) break;
                if (source.getProperty(legacy) != null) {
                    aliases.put(current, environment.getProperty(legacy));
                    break;
                }
            }
        }
        if (!aliases.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource("kubefactory-legacy-properties", aliases));
        }
    }
}
