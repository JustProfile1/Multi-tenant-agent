package dev.agentworkbench;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class WorkbenchApplication {
    public static void main(String[] args) {
        configureLocalProperties();
        SpringApplication.run(WorkbenchApplication.class, args);
    }

    private static void configureLocalProperties() {
        Path workingDirectory = Path.of("").toAbsolutePath().normalize();
        Path parent = workingDirectory.getParent();
        Path projectRoot = Files.exists(workingDirectory.resolve(".env"))
                ? workingDirectory
                : (parent != null && Files.exists(parent.resolve(".env")) ? parent : workingDirectory);
        Path dataDirectory = projectRoot.resolve(".data");
        try {
            Files.createDirectories(dataDirectory);
            Properties dotenv = new Properties();
            Path dotenvPath = projectRoot.resolve(".env");
            if (Files.isRegularFile(dotenvPath)) {
                try (BufferedReader reader = Files.newBufferedReader(dotenvPath, StandardCharsets.UTF_8)) {
                    dotenv.load(reader);
                }
                dotenv.forEach((key, value) -> {
                    String name = String.valueOf(key);
                    if (System.getenv(name) == null && System.getProperty(name) == null) {
                        System.setProperty(name, String.valueOf(value));
                    }
                });
            }
            String workspaceSetting = System.getProperty("WORKSPACES_ROOT", "./.data/workspaces");
            Path workspacePath = Path.of(workspaceSetting);
            if (!workspacePath.isAbsolute()) {
                workspacePath = projectRoot.resolve(workspacePath);
            }
            Files.createDirectories(workspacePath.normalize());
            System.setProperty("workspaces.root", workspacePath.normalize().toString());

            if (System.getenv("SPRING_DATASOURCE_URL") == null && System.getProperty("spring.datasource.url") == null) {
                String databasePath = dataDirectory.resolve("workbench").toAbsolutePath().normalize()
                        .toString().replace('\\', '/');
                System.setProperty(
                        "spring.datasource.url",
                        "jdbc:h2:file:" + databasePath
                                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_ON_EXIT=FALSE"
                );
            }
        } catch (IOException error) {
            throw new IllegalStateException("Could not initialize local workbench storage", error);
        }
    }
}
