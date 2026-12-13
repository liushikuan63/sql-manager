package com.sqlmanager.controller;

import com.sqlmanager.common.driver.JdbcDriverStore;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** DBX-06 driver management API: list, import, remove and every rejection path. */
class JdbcDriverControllerTest {

    private static final String DRIVER_CLASS = "org.postgresql.Driver";

    private JdbcDriverStore newStore() throws Exception {
        Path root = Files.createTempDirectory("driver-controller");
        JdbcDriverStore store = new JdbcDriverStore(root);
        store.init();
        return store;
    }

    private MockMvc mvc(JdbcDriverStore store) {
        JdbcDriverController controller = new JdbcDriverController();
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "driverStore", store);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void listReportsEveryJdbcProductWithItsOwnStatus() throws Exception {
        JdbcDriverStore store = newStore();
        mvc(store).perform(get("/drivers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[?(@.dbType=='GBASE8A')].status").value("MISSING"))
                .andExpect(jsonPath("$.data[?(@.dbType=='GBASE8S')].driverClass").value("com.gbasedbt.jdbc.Driver"))
                .andExpect(jsonPath("$.data[?(@.dbType=='OSCAR')].driverClass").value("com.oscar.Driver"))
                .andExpect(jsonPath("$.data[?(@.dbType=='POSTGRESQL')].status").value("BUNDLED"));
    }

    @Test
    void importingARealJarMakesTheProductUsable() throws Exception {
        JdbcDriverStore store = newStore();
        MockMultipartFile file = jarPart();
        mvc(store).perform(multipart("/drivers/GBASE8A/import")
                        .file(file)
                        .param("driverClass", DRIVER_CLASS)
                        .param("urlTemplate", "jdbc:gbase://{host}:{port}/{database}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.status").value("IMPORTED"))
                .andExpect(jsonPath("$.data.driverClass").value(DRIVER_CLASS))
                .andExpect(jsonPath("$.data.sha256").isNotEmpty());

        assertEquals("IMPORTED", store.describe("GBASE8A").getStatus());
        assertTrue(store.find("GBASE8A").buildUrl("h", 5258, "db").startsWith("jdbc:gbase://h:5258/db"));
    }

    @Test
    void removingAnImportedDriverRestoresMissingState() throws Exception {
        JdbcDriverStore store = newStore();
        mvc(store).perform(multipart("/drivers/OSCAR/import")
                        .file(jarPart())
                        .param("driverClass", DRIVER_CLASS))
                .andExpect(status().isOk());

        mvc(store).perform(delete("/drivers/OSCAR"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        assertEquals("MISSING", store.describe("OSCAR").getStatus());
    }

    @Test
    void removingAProductWithoutDriverFailsExplicitly() throws Exception {
        JdbcDriverStore store = newStore();
        mvc(store).perform(delete("/drivers/GBASE8S"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    void unknownProductAndEmptyFileAreRejected() throws Exception {
        JdbcDriverStore store = newStore();
        mvc(store).perform(multipart("/drivers/NOT_A_DB/import").file(jarPart()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));

        mvc(store).perform(multipart("/drivers/GBASE8A/import")
                        .file(new MockMultipartFile("file", "empty.jar", "application/java-archive", new byte[0])))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void jarMissingTheDeclaredClassIsRejectedWithAnActionableMessage() throws Exception {
        JdbcDriverStore store = newStore();
        mvc(store).perform(multipart("/drivers/GBASE8A/import")
                        .file(jarPart())
                        .param("driverClass", "com.vendor.DoesNotExist"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("com.vendor.DoesNotExist")));
        assertEquals("MISSING", store.describe("GBASE8A").getStatus());
    }

    @Test
    void nonRelationalProductCannotImportJdbcDriver() throws Exception {
        JdbcDriverStore store = newStore();
        mvc(store).perform(multipart("/drivers/MONGODB/import").file(jarPart()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));
    }

    private MockMultipartFile jarPart() throws Exception {
        Path jar = Paths.get(Class.forName(DRIVER_CLASS).getProtectionDomain().getCodeSource()
                .getLocation().toURI());
        try (InputStream input = Files.newInputStream(jar)) {
            return new MockMultipartFile("file", "vendor-driver.jar",
                    "application/java-archive", input);
        }
    }
}
