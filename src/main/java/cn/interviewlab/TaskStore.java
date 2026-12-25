package cn.interviewlab;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@Service
class TaskStore {
    enum Kind { REPORT, INDEX }
    record Dispatch(String id, Kind kind) {}
    record Job(String id, String owner, Kind kind, int version, String mode, UUID token) {}
    record View(String id, String status, String error) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    TaskStore(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    void enqueue(String id, String owner, Kind kind, int version, String mode) {
        jdbc.update("INSERT INTO async_task(id,owner,kind,version,mode) VALUES (?,?,?,?,?)",
                id, owner, kind.name(), version, mode);
    }

    View get(String owner, String id) {
        return jdbc.query("""
                SELECT id,status,error FROM async_task WHERE owner=? AND id=? AND status <> 'CANCELLED'
                """, (rs, i) -> new View(rs.getString(1), rs.getString(2), rs.getString(3)), owner, id)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在。"));
    }

    void cancelReport(String owner, String id) {
        jdbc.update("""
                UPDATE async_task SET status='CANCELLED',token=NULL,lease_until=NULL,updated_at=now()
                WHERE owner=? AND id=? AND kind='REPORT'
                """, owner, id);
    }

    View retry(String owner, String id) {
        if (jdbc.update("""
                UPDATE async_task SET status='PENDING',retries=0,error=NULL,due_at=now(),updated_at=now()
                WHERE owner=? AND id=? AND status='FAILED'
                """, owner, id) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "任务不可重试。");
        }
        return get(owner, id);
    }

    // 先短暂预留投递窗口。进程在 XADD 前退出或 Redis 丢失消息，窗口到期后仍能重新投递。
    List<Dispatch> reserve() {
        jdbc.update("""
                UPDATE async_task SET status='PENDING',token=NULL,lease_until=NULL,due_at=now(),updated_at=now()
                WHERE status='RUNNING' AND lease_until <= now()
                """);
        return jdbc.query("""
                UPDATE async_task SET status='PENDING',due_at=now()+interval '10 seconds'
                WHERE id IN (SELECT id FROM async_task WHERE status IN ('PENDING','RETRY_WAIT')
                    AND due_at<=now() ORDER BY due_at LIMIT 32 FOR UPDATE SKIP LOCKED)
                RETURNING id,kind
                """, (rs, i) -> new Dispatch(rs.getString(1), Kind.valueOf(rs.getString(2))));
    }

    void published(String id) {
        jdbc.update("""
                UPDATE async_task SET due_at=now()+interval '2 minutes' WHERE id=? AND status='PENDING'
                """, id);
    }

    Job claim(String id, Kind kind) {
        return jdbc.query("""
                UPDATE async_task SET status='RUNNING',token=?,lease_until=now()+interval '2 minutes',
                    updated_at=now(),error=NULL
                WHERE id=? AND kind=? AND status='PENDING'
                RETURNING owner,version,mode,token
                """, (rs, i) -> new Job(id, rs.getString(1), kind, rs.getInt(2), rs.getString(3),
                        rs.getObject(4, UUID.class)), UUID.randomUUID(), id, kind.name()).stream().findFirst().orElse(null);
    }

    void renew(Job job) {
        jdbc.update("""
                UPDATE async_task SET lease_until=now()+interval '2 minutes'
                WHERE id=? AND token=? AND status='RUNNING' AND lease_until>now()
                """, job.id(), job.token());
    }

    // 先锁任务再写业务结果，删除面试也采用相同锁顺序。模型调用在事务外执行。
    void complete(Job job, Runnable save) {
        tx.executeWithoutResult(state -> {
            int owned = jdbc.update("""
                    UPDATE async_task SET status='SUCCESS',token=NULL,lease_until=NULL,updated_at=now()
                    WHERE id=? AND status='RUNNING' AND token=? AND lease_until>now()
                    """, job.id(), job.token());
            if (owned == 1) save.run();
        });
    }

    void fail(Job job, boolean retryable, String error) {
        jdbc.update("""
                UPDATE async_task SET status=CASE WHEN ? AND retries<3 THEN 'RETRY_WAIT' ELSE 'FAILED' END,
                    due_at=now()+interval '1 second' * CASE retries WHEN 0 THEN 5 WHEN 1 THEN 15 ELSE 45 END,
                    retries=retries+1,error=?,token=NULL,lease_until=NULL,updated_at=now()
                WHERE id=? AND status='RUNNING' AND token=? AND lease_until>now()
                """, retryable, error, job.id(), job.token());
    }
}
