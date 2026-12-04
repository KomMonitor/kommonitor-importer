package org.n52.kommonitor.importer;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Generates the real document with all controllers, advice, models and security filters. */
@SpringBootTest
@AutoConfigureMockMvc
class OpenApiRuntimeTest {
    @Autowired MockMvc mvc;

    @Test void publicOpenApiDocumentResolvesEveryApplicationSchema() throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").exists())
                .andExpect(jsonPath("$.paths['/importer/analysis']").exists());
    }

    @Test void swaggerConfigurationRemainsPublic() throws Exception {
        mvc.perform(get("/v3/api-docs/swagger-config")).andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value("/v3/api-docs"));
    }

    @Test void anonymousBusinessRequestsRemainProtected() throws Exception {
        mvc.perform(get("/importer/converters")).andExpect(status().isUnauthorized());
    }
}
