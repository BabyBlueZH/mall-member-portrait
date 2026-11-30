package com.macro.mall.portrait;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Service
class PortraitJobs {
    static final int JOBS_PER_ROUND = 8;
    record Job(long id,String memberId,String status,int progress,String error) {}
    record State(long id,String member,OffsetDateTime asOf,OffsetDateTime since,long high,long cursor,boolean pending) {}
    record Row(long seq,String category,String type) {}
    private record Draft(State job, PortraitSummaries.Metrics metrics, List<PortraitStore.Event> evidence) {}
    record Snapshot(String memberId,long jobId,Instant asOf,long views,long payments,
                    List<PortraitSummaries.Category> categories,List<PortraitStore.Event> evidence,
                    String summary,String summaryMode,boolean summaryCached) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final PortraitSummaries summaries;
    private final ThreadPoolTaskExecutor workers;
    private final int pageSize;
    private static final Logger log = LoggerFactory.getLogger(PortraitJobs.class);

    PortraitJobs(JdbcTemplate db,TransactionTemplate tx,ObjectMapper json,PortraitSummaries summaries,
                 @Qualifier("portraitWorkers") ThreadPoolTaskExecutor workers,
                 @Value("${portrait.worker.page-size:200}") int pageSize) {
        this.db=db; this.tx=tx; this.json=json; this.summaries=summaries;
        this.pageSize=Math.max(1,Math.min(1000,pageSize));
        this.workers=workers;
    }

    public synchronized Job submit(String member) {
        return tx.execute(status -> enqueue(member));
    }

    public synchronized List<Job> submitBatch(List<String> members) {
        if (members == null || members.isEmpty() || members.size() > JOBS_PER_ROUND) {
            throw new ResponseStatusException(BAD_REQUEST, "每次提交 1 到 8 位会员");
        }
        return tx.execute(status -> members.stream().distinct().map(this::enqueue).toList());
    }

    private Job enqueue(String member) {
        PortraitStore.check(member, 120, "memberId");
        if (db.queryForList("SELECT 1 FROM portrait_identity WHERE member_id=? LIMIT 1", Integer.class, member).isEmpty()) {
            throw new ResponseStatusException(NOT_FOUND, "找不到会员");
        }
        var asOf = PortraitStore.utc(Instant.now().truncatedTo(ChronoUnit.MICROS));
        var since = asOf.minusDays(30);
        long high = db.query("""
                SELECT seq FROM portrait_event WHERE member_id=? AND NOT duplicate_business ORDER BY seq DESC LIMIT 1
                """, (rs, n) -> rs.getLong(1), member).stream().findFirst().orElse(0L);
        var pending = db.queryForList("""
                SELECT id FROM portrait_job WHERE member_id=? AND high_water=? AND state IN ('PENDING','RUNNING')
                ORDER BY id DESC LIMIT 1
                """, Long.class, member, high);
        if (!pending.isEmpty()) return job(pending.getFirst());
        // Capture the boundary now, but leave counting and aggregation to the worker.
        var id = db.queryForObject("""
                SELECT id FROM FINAL TABLE (INSERT INTO portrait_job(member_id,as_of,since_time,high_water,total_count,state)
                VALUES(?,?,?,?,0,'PENDING'))
                """, Long.class, member, asOf, since, high);
        return job(id);
    }

    Job job(long id) {
        return db.query("SELECT * FROM portrait_job WHERE id=?",(rs,n)->{
            String state = rs.getString("state");
            long total = rs.getLong("total_count");
            int progress = "SUCCEEDED".equals(state) ? 100 : (int)Math.min(99,rs.getLong("processed")*100/Math.max(1,total));
            return new Job(id,rs.getString("member_id"),state,progress,rs.getString("error_text"));
        },id).stream().findFirst().orElseThrow(()->new ResponseStatusException(NOT_FOUND,"任务不存在"));
    }

    JsonNode snapshot(String member) {
        String payload = db.query("SELECT payload FROM portrait_snapshot WHERE member_id=?",
                (rs,n)->rs.getString(1),member).stream().findFirst()
                .orElseThrow(()->new ResponseStatusException(NOT_FOUND,"会员尚无已完成快照"));
        try { return json.readTree(payload); }
        catch (Exception ex) { throw new IllegalStateException("快照格式无效",ex); }
    }

    private static State state(ResultSet rs) throws SQLException {
        return new State(rs.getLong("id"),rs.getString("member_id"),rs.getObject("as_of",OffsetDateTime.class),
                rs.getObject("since_time",OffsetDateTime.class),rs.getLong("high_water"),
                rs.getLong("cursor_seq"),"PENDING".equals(rs.getString("state")));
    }

    // One coordinator groups finished drafts into model batches. Only the oldest active job
    // of each member may advance, so an old job cannot overwrite a newer member snapshot.
    @Scheduled(fixedDelayString="${portrait.worker.delay-ms:300}")
    public void advance() {
        var active = db.query("""
                SELECT j.* FROM portrait_job j WHERE j.state IN ('RUNNING','PENDING')
                AND NOT EXISTS (SELECT 1 FROM portrait_job earlier WHERE earlier.member_id=j.member_id
                    AND earlier.id<j.id AND earlier.state IN ('RUNNING','PENDING'))
                ORDER BY j.id LIMIT ?
                """,(rs,n)->state(rs),JOBS_PER_ROUND);
        if (active.isEmpty()) return;
        var preparation = active.stream()
                .map(job -> CompletableFuture.supplyAsync(() -> prepare(job), workers))
                .toList();
        var ready = preparation.stream().map(CompletableFuture::join).filter(Objects::nonNull).toList();
        if (ready.isEmpty()) return;
        try {
            var results = summaries.summarizeBatch(ready.stream().map(Draft::metrics).toList());
            for (int i = 0; i < ready.size(); i++) {
                var draft = ready.get(i);
                try {
                    publish(draft, results.get(i));
                } catch (Exception ex) {
                    fail(draft.job(), ex);
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private Draft prepare(State job) {
        try {
            if (job.pending()) {
                db.update("""
                        UPDATE portrait_job SET state='RUNNING', total_count=(
                            SELECT COUNT(*) FROM portrait_event WHERE member_id=? AND NOT duplicate_business
                            AND seq<=? AND occurred_at>=? AND occurred_at<=?
                        ) WHERE id=? AND state='PENDING'
                        """, job.member(), job.high(), job.since(), job.asOf(), job.id());
            }
            var rows = db.query("""
                    SELECT seq,category,event_type FROM portrait_event
                    WHERE member_id=? AND NOT duplicate_business
                        AND seq>? AND seq<=? AND occurred_at>=? AND occurred_at<=?
                    ORDER BY seq LIMIT ?
                    """,(rs,n)->new Row(rs.getLong(1),rs.getString(2),rs.getString(3)),
                    job.member(),job.cursor(),job.high(),job.since(),job.asOf(),pageSize);
            if (rows.isEmpty()) return draft(job);
            checkpoint(job,rows);
        } catch (Exception ex) {
            fail(job, ex);
        }
        return null;
    }

    private void fail(State job, Exception cause) {
        log.error("Portrait job {} failed",job.id(),cause);
        tx.executeWithoutResult(status -> {
            db.update("UPDATE portrait_job SET state='FAILED', error_text=? WHERE id=?",
                    "画像生成失败，请检查服务端日志后重新提交",job.id());
            db.update("DELETE FROM portrait_job_category WHERE job_id=?",job.id());
        });
    }

    private void checkpoint(State job,List<Row> rows) {
        Map<String,long[]> counts = new HashMap<>();
        for (Row row: rows) {
            var pair = counts.computeIfAbsent(row.category(),ignored->new long[2]);
            pair["VIEW".equals(row.type()) ? 0 : 1]++;
        }
        tx.executeWithoutResult(status -> {
            counts.forEach((category,count)-> {
                int updated = db.update("""
                        UPDATE portrait_job_category SET view_count=view_count+?,pay_count=pay_count+?
                        WHERE job_id=? AND category=?
                        """,count[0],count[1],job.id(),category);
                if (updated==0) db.update("INSERT INTO portrait_job_category(job_id,category,view_count,pay_count) VALUES(?,?,?,?)",
                        job.id(),category,count[0],count[1]);
            });
            // Commit each page's counts together with its cursor. A JVM kill cannot split them.
            db.update("UPDATE portrait_job SET processed=processed+?,cursor_seq=? WHERE id=?",
                    rows.size(),rows.get(rows.size()-1).seq(),job.id());
        });
    }

    private Draft draft(State j) {
        var categories = db.query("""
                SELECT category,view_count,pay_count FROM portrait_job_category WHERE job_id=?
                ORDER BY view_count+pay_count DESC,category
                """,(rs,n)->new PortraitSummaries.Category(rs.getString(1),rs.getLong(2),rs.getLong(3)),j.id());
        long views = categories.stream().mapToLong(PortraitSummaries.Category::views).sum();
        long payments = categories.stream().mapToLong(PortraitSummaries.Category::payments).sum();
        var evidence = db.query("""
                SELECT * FROM portrait_event WHERE member_id=? AND NOT duplicate_business
                    AND seq<=? AND occurred_at>=? AND occurred_at<=?
                ORDER BY occurred_at DESC,seq DESC LIMIT 100
                """,(rs,n)->PortraitStore.event(rs),j.member(),j.high(),j.since(),j.asOf());
        return new Draft(j, new PortraitSummaries.Metrics(categories,views,payments), evidence);
    }

    private void publish(Draft draft, PortraitSummaries.Result summary) throws Exception {
        State j = draft.job();
        var metrics = draft.metrics();
        String payload = json.writeValueAsString(new Snapshot(j.member(),j.id(),j.asOf().toInstant(),
                metrics.views(),metrics.payments(),metrics.categories(),draft.evidence(),
                summary.text(),summary.mode(),summary.cached()));
        tx.executeWithoutResult(status -> {
            db.update("MERGE INTO portrait_snapshot(member_id,job_id,payload) KEY(member_id) VALUES(?,?,?)",
                    j.member(),j.id(),payload);
            db.update("UPDATE portrait_job SET state='SUCCEEDED' WHERE id=?",j.id());
            db.update("DELETE FROM portrait_job_category WHERE job_id=?",j.id());
        });
    }
}
