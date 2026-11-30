package com.macro.mall.portrait;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import java.time.Instant;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:portrait-workflow;DB_CLOSE_DELAY=-1",
        "portrait.worker.page-size=1","portrait.worker.delay-ms=3600000"})
@AutoConfigureMockMvc
class PortraitWorkflowTest {
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired PortraitJobs worker;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;

    @Test
    void matchesSharedPaymentAcrossDifferentSourceIds() throws Exception {
        var firstIdentity = new PortraitStore.Identity("trade-export", "A14", "MK");
        var secondIdentity = new PortraitStore.Identity("shop-api", "B15", "MK");
        var otherIdentity = new PortraitStore.Identity("broker", "C16", "OTHER");
        var now = Instant.now().minusSeconds(20);
        var first = new PortraitStore.Event("trade-export", "A1", "A14", "PAY", "订单 8",
                "家居", now, "mall:order:8");
        var second = new PortraitStore.Event("shop-api", "B75", "B15", "PAY", "订单 8",
                "家居", now.plusSeconds(1), "mall:order:8");
        var other = new PortraitStore.Event("broker", "C20", "C16", "PAY", "订单 8",
                "家居", now, "mall:order:8");
        var batch = new PortraitStore.Batch(List.of(firstIdentity, secondIdentity, otherIdentity), List.of(first, second));
        assertThat(importEvents(batch, 200).path("inserted").asInt()).isEqualTo(1);
        assertThat(importEvents(batch, 200).path("duplicates").asInt()).isEqualTo(2);
        importEvents(new PortraitStore.Batch(List.of(), List.of(other)), 409);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM portrait_event WHERE member_id='MK'", Long.class)).isEqualTo(2);
        long job = worker.submit("MK").id();
        worker.advance();
        worker.advance();
        var snapshot = worker.snapshot("MK");
        assertThat(snapshot.path("jobId").asLong()).isEqualTo(job);
        assertThat(snapshot.path("payments").asInt()).isEqualTo(1);
        assertThat(snapshot.path("evidence").size()).isEqualTo(1);
        http.perform(get("/api/portrait/members/MK/receipts").param("type", "PAY").param("businessKey", "mall:order:8"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].counted").value(true)).andExpect(jsonPath("$[1].counted").value(false));
        http.perform(get("/api/portrait/members/OTHER/receipts").param("type", "PAY").param("businessKey", "mall:order:8"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void replayRollbackAndAtomicSnapshotsThroughPublicEndpoints() throws Exception {
        var identity = new PortraitStore.Identity("shop","R-9","M9");
        var now = Instant.now().minusSeconds(15);
        var viewed = new PortraitStore.Event("shop","V-7","R-9","VIEW","杯","日用",now);
        var paid = new PortraitStore.Event("shop","P-1","R-9","PAY","杯","日用",now);
        var old = new PortraitStore.Event("shop","V-old","R-9","VIEW","杯","日用",now.minusSeconds(31L*86400));
        var first = new PortraitStore.Batch(List.of(identity),List.of(viewed,old));
        assertThat(importEvents(first,200).path("inserted").asInt()).isEqualTo(2);
        assertThat(importEvents(first,200).path("duplicates").asInt()).isEqualTo(2);
        var conflict = new PortraitStore.Event("shop","V-7","R-9","PAY","杯","日用",now);
        importEvents(new PortraitStore.Batch(List.of(),List.of(paid,conflict)),409);

        long id = submit();
        assertThat(submit()).isEqualTo(id);
        // This arrival is committed after submission and must appear only in the next job.
        assertThat(importEvents(new PortraitStore.Batch(List.of(),List.of(paid)),200).path("inserted").asInt()).isEqualTo(1);
        worker.advance();
        http.perform(get("/api/portrait/members/M9")).andExpect(status().isNotFound());
        worker.advance();
        JsonNode snapshot = snapshot();
        assertThat(snapshot.path("jobId").asLong()).isEqualTo(id);
        assertThat(snapshot.path("views").asInt()).isEqualTo(1);
        assertThat(snapshot.path("payments").asInt()).isZero();

        long next = submit();
        worker.advance();
        assertThat(snapshot().path("jobId").asLong()).isEqualTo(id);
        worker.advance();
        worker.advance();
        snapshot = snapshot();
        assertThat(snapshot.path("jobId").asLong()).isEqualTo(next);
        assertThat(snapshot.path("payments").asInt()).isEqualTo(1);
        assertThat(snapshot.path("evidence").size()).isEqualTo(2);
        assertThat(snapshot.path("categories").get(0).path("views").asInt()).isEqualTo(1);
        assertThat(worker.job(next).status()).isEqualTo("SUCCEEDED");
        assertThat(worker.job(next).progress()).isEqualTo(100);
    }

    private JsonNode importEvents(PortraitStore.Batch batch,int expected) throws Exception {
        var result = http.perform(post("/api/portrait/import").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(batch))).andExpect(status().is(expected)).andReturn();
        return expected==200 ? json.readTree(result.getResponse().getContentAsByteArray()) : null;
    }

    private long submit() throws Exception {
        var result = http.perform(post("/api/portrait/jobs").contentType(MediaType.APPLICATION_JSON)
                .content("{\"memberId\":\"M9\"}")).andExpect(status().isAccepted()).andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray()).path("id").asLong();
    }

    private JsonNode snapshot() throws Exception {
        return json.readTree(http.perform(get("/api/portrait/members/M9")).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsByteArray());
    }
}
