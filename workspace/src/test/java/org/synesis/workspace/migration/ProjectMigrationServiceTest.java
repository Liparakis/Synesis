package org.synesis.workspace.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.synesis.workspace.application.ProjectApplicationService;

/**
 * Focused safety tests for project schema detection.
 */
final class ProjectMigrationServiceTest {

    /**
     * Proves that a current project reports up to date, that executing the plan leaves the metadata file untouched,
     * and that the project identity is still readable.
     */
    @Test
    void currentProjectIsExplicitlyUpToDateAndIdentityRemainsReadable() throws Exception {
        Path project = Files.createTempDirectory("project-migration-");
        var location = new ProjectApplicationService().init(project)
                .location();
        String before = Files.readString(location.metadataFile());
        var service = new ProjectMigrationService(project.resolve("admin"));
        var plan = service.prepare(project);
        assertEquals(ProjectMigrationService.Outcome.UP_TO_DATE,
                plan.entry()
                        .outcome());
        assertEquals(ProjectMigrationService.Outcome.UP_TO_DATE,
                service.execute(plan)
                        .outcome());
        assertEquals(before, Files.readString(location.metadataFile()));
        assertEquals(location.projectId()
                .toString(), plan.entry()
                .projectId());
    }

    /**
     * Proves that a metadata file with a schema version newer than this build understands is reported as unsupported
     * rather than rewritten or accepted.
     */
    @Test
    void newerSchemaFailsClosed() throws Exception {
        Path project = Files.createTempDirectory("project-migration-");
        var location = new ProjectApplicationService().init(project)
                .location();
        Files.writeString(location.metadataFile(),
                "{\"schemaVersion\":99,\"projectId\":\"" + location.projectId()
                        + "\",\"createdAt\":\"2020-01-01T00:00:00Z\"}");
        var service = new ProjectMigrationService(project.resolve("admin"));
        assertEquals(ProjectMigrationService.Outcome.UNSUPPORTED_SCHEMA,
                service.inspect(project)
                        .outcome());
    }

    /**
     * Proves that a version 1 metadata file is accepted as up to date and is not rewritten.
     */
    @Test
    void versionOneSchemaRemainsReadableWithoutMigrationRewrite() throws Exception {
        Path project = Files.createTempDirectory("project-migration-v1-");
        var location = new ProjectApplicationService().init(project)
                .location();
        var v1 = "{\"schemaVersion\":1,\"projectId\":\"" + location.projectId()
                + "\",\"createdAt\":\"" + location.createdAt() + "\"}";
        Files.writeString(location.metadataFile(), v1);
        var service = new ProjectMigrationService(project.resolve("admin"));
        assertEquals(ProjectMigrationService.Outcome.UP_TO_DATE,
                service.inspect(project)
                        .outcome());
        assertEquals(v1, Files.readString(location.metadataFile()));
    }
}
