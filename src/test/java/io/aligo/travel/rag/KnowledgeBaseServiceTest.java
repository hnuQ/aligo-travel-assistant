package io.aligo.travel.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aligo.travel.context.RequestIdentity;
import org.junit.jupiter.api.Test;

class KnowledgeBaseServiceTest {
    private final KnowledgeBaseService.KnowledgeTool tool =
            new KnowledgeBaseService.KnowledgeTool(new KnowledgeBaseService());
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void returnsOnlyActiveEvidenceFromTheAuthenticatedTenant() throws Exception {
        JsonNode demo = hits("tenant-demo", "酒店差标");
        assertEquals(1, demo.size());
        JsonNode hit = demo.get(0);
        assertEquals("tenant-demo-travel-demo", hit.path("documentId").asText());
        assertEquals("general", hit.path("section").asText());
        assertEquals("2025-01-01", hit.path("effectiveFrom").asText());
        assertTrue(hit.path("sourceLocator").asText().endsWith("/tenant-demo-travel-demo/general"));
        assertTrue(hit.path("excerpt").asText().contains("300 元"));
        assertFalse(demo.toString().contains("250 元"));

        JsonNode alibaba = hits("tenant-alibaba", "酒店差标");
        assertFalse(alibaba.isEmpty());
        for (JsonNode evidence : alibaba) {
            assertEquals("tenant-alibaba-travel-demo", evidence.path("documentId").asText());
        }
    }

    @Test
    void doesNotFallBackToEvidenceFromAnotherTenant() throws Exception {
        assertFalse(hits("tenant-alibaba", "发票材料清单").isEmpty());
        assertTrue(hits("tenant-demo", "发票材料清单").isEmpty());
    }

    private JsonNode hits(String tenant, String query) throws Exception {
        RequestIdentity identity = new RequestIdentity("demo-user", tenant, "policy-test");
        return mapper.readTree(tool.kb_search(query, 20, identity)).path("hits");
    }
}
