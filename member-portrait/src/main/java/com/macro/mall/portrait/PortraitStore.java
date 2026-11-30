package com.macro.mall.portrait;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
public class PortraitStore {
    public record Identity(String source, String externalId, String memberId) {}
    public record Event(String source, String eventId, String externalId, String type,
                        String product, String category, Instant occurredAt, String businessKey) {
        public Event(String source, String eventId, String externalId, String type,
                     String product, String category, Instant occurredAt) {
            this(source, eventId, externalId, type, product, category, occurredAt, null);
        }
    }
    public record Batch(List<Identity> members, List<Event> events) {}
    public record ImportResult(int inserted, int duplicates) {}
    public record DemoResult(String memberId, int inserted, int duplicates) {}
    public record Receipt(Event event, boolean counted) {}
    private record DemoSeed(Instant time, String suffix) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    public PortraitStore(JdbcTemplate db, TransactionTemplate tx) {
        this.db = db;
        this.tx = tx;
    }

    // Single-instance imports serialize mapping and immutable event checks in one transaction.
    public synchronized ImportResult ingest(Batch batch) {
        return tx.execute(status -> write(batch));
    }

    private ImportResult write(Batch batch) {
        if (batch == null || batch.members() == null || batch.events() == null ||
            batch.events().size() > 1000 || batch.members().size() > 1000) {
            throw new ResponseStatusException(BAD_REQUEST, "每批最多 1000 条身份映射和 1000 条事件，两个数组均需提供");
        }
        for (Identity alias : batch.members()) {
            if (alias == null) throw new ResponseStatusException(BAD_REQUEST, "身份映射不能为空");
            check(alias.source(), 80, "source");
            check(alias.externalId(), 120, "externalId");
            check(alias.memberId(), 120, "memberId");
            var ids = memberFor(alias.source(), alias.externalId());
            if (ids.isEmpty()) {
                db.update("INSERT INTO portrait_identity(source_name,external_id,member_id) VALUES(?,?,?)",
                        alias.source(), alias.externalId(), alias.memberId());
            } else if (!ids.get(0).equals(alias.memberId())) {
                throw new ResponseStatusException(CONFLICT, "同一来源身份已绑定到其他会员");
            }
        }
        int inserted = 0;
        for (Event e : batch.events()) {
            if (e == null) throw new ResponseStatusException(BAD_REQUEST, "事件不能为空");
            check(e.source(),80,"source");
            check(e.eventId(),160,"eventId");
            check(e.externalId(),120,"externalId");
            check(e.product(),240,"product");
            check(e.category(),120,"category");
            if (e.businessKey() != null) check(e.businessKey(),160,"businessKey");
            if (!("VIEW".equals(e.type()) || "PAY".equals(e.type())) || e.occurredAt() == null) {
                throw new ResponseStatusException(BAD_REQUEST, "事件需提供 VIEW/PAY 和 occurredAt");
            }
            var ids = memberFor(e.source(),e.externalId());
            if (ids.isEmpty()) throw new ResponseStatusException(BAD_REQUEST, "找不到来源身份映射");
            Event normalized = new Event(e.source(),e.eventId(),e.externalId(),e.type(),e.product(),e.category(),
                    e.occurredAt().truncatedTo(ChronoUnit.MICROS),e.businessKey());
            var existing = db.query("SELECT * FROM portrait_event WHERE source_name=? AND event_id=?",
                    (rs,n) -> event(rs),e.source(),e.eventId());
            if (!existing.isEmpty()) {
                Event saved = existing.getFirst();
                // Allow older receipts to acquire an explicit business key on their first replay.
                if (saved.businessKey() == null && normalized.businessKey() != null
                        && new Event(saved.source(), saved.eventId(), saved.externalId(), saved.type(),
                        saved.product(), saved.category(), saved.occurredAt(), normalized.businessKey()).equals(normalized)) {
                    if (matchBusinessEvent(normalized, ids.getFirst())) {
                        throw new ResponseStatusException(CONFLICT, "旧记录与已绑定的业务键冲突");
                    }
                    db.update("UPDATE portrait_event SET business_key=? WHERE source_name=? AND event_id=?",
                            normalized.businessKey(), normalized.source(), normalized.eventId());
                } else if (!saved.equals(normalized)) {
                    throw new ResponseStatusException(CONFLICT, "已有来源事件与当前内容冲突");
                }
                continue;
            }
            boolean duplicateBusiness = matchBusinessEvent(normalized, ids.getFirst());
            db.update("""
                    INSERT INTO portrait_event(source_name,event_id,external_id,member_id,event_type,product,category,
                                               occurred_at,business_key,duplicate_business)
                    VALUES(?,?,?,?,?,?,?,?,?,?)
                    """,e.source(),e.eventId(),e.externalId(),ids.getFirst(),e.type(),e.product(),e.category(),
                    utc(normalized.occurredAt()),normalized.businessKey(),duplicateBusiness);
            if (!duplicateBusiness) inserted++;
        }
        return new ImportResult(inserted, batch.events().size()-inserted);
    }

    private boolean matchBusinessEvent(Event event, String member) {
        if (event.businessKey() == null) return false;
        // The first source is canonical. A second source for that business key retains a receipt.
        var owners = db.queryForList("SELECT member_id FROM portrait_business_event WHERE event_type=? AND business_key=?",
                String.class, event.type(), event.businessKey());
        if (owners.isEmpty()) {
            db.update("INSERT INTO portrait_business_event VALUES(?,?,?)", event.type(), event.businessKey(), member);
            return false;
        }
        if (!owners.getFirst().equals(member)) {
            throw new ResponseStatusException(CONFLICT, "业务键已归属其他会员");
        }
        return true;
    }

    private List<String> memberFor(String source,String externalId) {
        return db.queryForList("SELECT member_id FROM portrait_identity WHERE source_name=? AND external_id=?",
                String.class,source,externalId);
    }

    static void check(String value,int max,String field) {
        if (value == null || value.isBlank() || value.length() > max) {
            throw new ResponseStatusException(BAD_REQUEST, field+" 为空或过长");
        }
    }

    static OffsetDateTime utc(Instant time) { return time.atOffset(ZoneOffset.UTC); }

    static Event event(ResultSet rs) throws SQLException {
        return new Event(rs.getString("source_name"),rs.getString("event_id"),rs.getString("external_id"),
                rs.getString("event_type"),rs.getString("product"),rs.getString("category"),
                rs.getObject("occurred_at",OffsetDateTime.class).toInstant(),rs.getString("business_key"));
    }

    public synchronized DemoResult demo() {
        return tx.execute(status -> {
            var seeds = db.query("SELECT base_time,id_suffix FROM portrait_demo_seed WHERE id=1",
                    (rs,n) -> new DemoSeed(rs.getObject(1, OffsetDateTime.class).toInstant(), rs.getString(2)));
            Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            DemoSeed seed = seeds.isEmpty() ? new DemoSeed(now, "") : seeds.getFirst();
            // Start a new generation once every event from the previous demo has aged out.
            boolean renew = seed.time().minusSeconds(60).isBefore(now.minus(30, ChronoUnit.DAYS));
            if (renew) seed = new DemoSeed(now, "-" + now.getEpochSecond());
            if (seeds.isEmpty() || renew) {
                db.update("MERGE INTO portrait_demo_seed(id,base_time,id_suffix) KEY(id) VALUES(1,?,?)",
                        utc(seed.time()), seed.suffix());
            }
            String suffix = seed.suffix();
            Instant base = seed.time();
            var aliases = List.of(new Identity("demo-browse","VIS-7","M001"),new Identity("demo-order","BUY-42","M001"));
            var events = List.of(
                new Event("demo-browse","V1"+suffix,"VIS-7","VIEW","机械键盘","数码配件",base.minusSeconds(86400)),
                new Event("demo-browse","V2"+suffix,"VIS-7","VIEW","无线鼠标","数码配件",base.minusSeconds(7200)),
                new Event("demo-browse","V3"+suffix,"VIS-7","VIEW","咖啡杯","生活用品",base.minusSeconds(3600)),
                new Event("demo-order","P1"+suffix,"BUY-42","PAY","机械键盘","数码配件",
                        base.minusSeconds(60), "demo:order:P1"+suffix));
            var result = write(new Batch(aliases,events));
            return new DemoResult("M001",result.inserted(),result.duplicates());
        });
    }

    public List<String> members() {
        return db.queryForList("SELECT DISTINCT member_id FROM portrait_identity ORDER BY member_id",String.class);
    }

    public List<Receipt> receipts(String memberId, String type, String businessKey) {
        check(memberId, 120, "memberId");
        check(businessKey, 160, "businessKey");
        if (!"VIEW".equals(type) && !"PAY".equals(type)) {
            throw new ResponseStatusException(BAD_REQUEST, "type 需为 VIEW 或 PAY");
        }
        return db.query("""
                SELECT * FROM portrait_event WHERE member_id=? AND event_type=? AND business_key=?
                ORDER BY seq LIMIT 100
                """, (rs, row) -> new Receipt(event(rs), !rs.getBoolean("duplicate_business")),
                memberId, type, businessKey);
    }
}
