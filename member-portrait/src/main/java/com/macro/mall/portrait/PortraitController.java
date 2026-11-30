package com.macro.mall.portrait;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/portrait")
class PortraitController {
    record Request(String memberId) {}
    record BatchRequest(List<String> memberIds) {}
    private final PortraitStore store;
    private final PortraitJobs jobs;
    PortraitController(PortraitStore store,PortraitJobs jobs) { this.store=store; this.jobs=jobs; }

    @PostMapping("/demo")
    PortraitStore.DemoResult demo() { return store.demo(); }
    @PostMapping("/import")
    PortraitStore.ImportResult ingest(@RequestBody PortraitStore.Batch batch) { return store.ingest(batch); }
    @GetMapping("/members")
    List<String> members() { return store.members(); }
    @PostMapping("/jobs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    PortraitJobs.Job submit(@RequestBody Request request) { return jobs.submit(request.memberId()); }
    @PostMapping("/jobs/batch")
    @ResponseStatus(HttpStatus.ACCEPTED)
    List<PortraitJobs.Job> submitBatch(@RequestBody BatchRequest request) { return jobs.submitBatch(request.memberIds()); }
    @GetMapping("/jobs/{id}")
    PortraitJobs.Job job(@PathVariable("id") long id) { return jobs.job(id); }
    @GetMapping("/members/{memberId}")
    JsonNode snapshot(@PathVariable("memberId") String memberId) { return jobs.snapshot(memberId); }
    @GetMapping("/members/{memberId}/receipts")
    List<PortraitStore.Receipt> receipts(@PathVariable("memberId") String memberId,
                                         @RequestParam("type") String type,
                                         @RequestParam("businessKey") String businessKey) {
        return store.receipts(memberId, type, businessKey);
    }
}
