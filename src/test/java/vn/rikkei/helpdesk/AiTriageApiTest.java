package vn.rikkei.helpdesk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class AiTriageApiTest {
    private static HttpServer fake;
    private static volatile String reply = """
            Kết quả phân loại:
            ```json
            {"category":"billing","priority":"urgent","articleIds":[3,99999,3,1,4,5],
             "replyDraft":"  Chào anh/chị, chúng tôi sẽ kiểm tra.  "}
            ```
            Hoàn tất.
            """;
    private static final AtomicInteger calls = new AtomicInteger();
    private static volatile String lastRequest;
    private static volatile String lastAuthorization;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        try {
            fake = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            fake.createContext("/chat/completions", exchange -> {
                calls.incrementAndGet();
                lastRequest = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                lastAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
                String response = new ObjectMapper().writeValueAsString(Map.of(
                        "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", reply)))));
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            fake.start();
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        registry.add("llm.base-url", () -> "http://127.0.0.1:" + fake.getAddress().getPort());
        registry.add("llm.api-key", () -> "fake-test-key");
        registry.add("llm.model", () -> "fake-model");
        registry.add("llm.timeout-seconds", () -> "3");
    }

    @AfterAll
    static void stopFakeServer() {
        if (fake != null) fake.stop(0);
    }

    @Autowired MockMvc mvc;

    @Test
    void triageChuanHoaVaChiTraBaiVietCoTrongDatabase() throws Exception {
        int before = calls.get();
        mvc.perform(post("/api/ai/triage").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"Bị trừ tiền 2 lần\",\"body\":\"Đơn #A12 bị trừ tiền hai lần\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("BILLING"))
                .andExpect(jsonPath("$.priority").value("URGENT"))
                .andExpect(jsonPath("$.articles.length()").value(3))
                .andExpect(jsonPath("$.articles[0].id").value(3))
                .andExpect(jsonPath("$.articles[0].title").value("Hoàn tiền khi bị trừ tiền hai lần"))
                .andExpect(jsonPath("$.articles[1].id").value(1))
                .andExpect(jsonPath("$.articles[2].id").value(4))
                .andExpect(jsonPath("$.replyDraft").value("Chào anh/chị, chúng tôi sẽ kiểm tra."))
                .andExpect(jsonPath("$.needsReview").value(false))
                .andExpect(jsonPath("$.model").value("fake-model"));
        assertEquals(before + 1, calls.get());
        assertEquals("Bearer fake-test-key", lastAuthorization);

        JsonNode sent = new ObjectMapper().readTree(lastRequest);
        assertEquals("fake-model", sent.path("model").asText());
        assertEquals("system", sent.path("messages").get(0).path("role").asText());
        assertEquals("user", sent.path("messages").get(1).path("role").asText());
        assertTrue(sent.path("messages").get(0).path("content").asText().contains("Hoàn tiền khi bị trừ tiền hai lần"));
        assertTrue(sent.path("messages").get(1).path("content").asText().contains("Đơn #A12"));
    }

    @Test
    void dauVaoSaiKhongGoiLlm() throws Exception {
        int before = calls.get();
        mvc.perform(post("/api/ai/triage").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\" \",\"body\":\"nội dung\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));
        assertEquals(before, calls.get());
    }


    @Test
    void enumNgoaiDanhSachDuocTraNullVaCanReview() throws Exception {
        String original = reply;
        try {
            reply = """
                    {"category":"OTHER","priority":"CRITICAL","articleIds":[99999,99998],
                     "replyDraft":"  "}
                    """;
            mvc.perform(post("/api/ai/triage").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"subject\":\"Yêu cầu lạ\",\"body\":\"Nội dung cần phân loại\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.category").value(org.hamcrest.Matchers.nullValue()))
                    .andExpect(jsonPath("$.priority").value(org.hamcrest.Matchers.nullValue()))
                    .andExpect(jsonPath("$.articles.length()").value(0))
                    .andExpect(jsonPath("$.replyDraft").value(""))
                    .andExpect(jsonPath("$.needsReview").value(true));
        } finally {
            reply = original;
        }
    }

    @Test
    void jsonSaiDuocThuLaiMotLanVaTra502NeuVanSai() throws Exception {
        String original = reply;
        try {
            reply = "nội dung không phải JSON";
            int before = calls.get();
            mvc.perform(post("/api/ai/triage").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"subject\":\"Lỗi thanh toán\",\"body\":\"Khách bị trừ tiền\"}"))
                    .andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.error").value("AI_BAD_OUTPUT"));
            assertEquals(before + 2, calls.get());
        } finally {
            reply = original;
        }
    }
}
