package cn.interviewlab;

import io.lettuce.core.Consumer;
import io.lettuce.core.RedisClient;
import io.lettuce.core.XClaimArgs;
import io.lettuce.core.XReadArgs;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static cn.interviewlab.TaskStore.Kind.REPORT;
import static org.assertj.core.api.Assertions.*;

class AsyncTaskTest {
    @Test
    void distinguishesTransientErrorsFromInvalidInput() {
        assertThat(TaskStreams.retryable(new ResponseStatusException(HttpStatus.BAD_REQUEST))).isFalse();
        assertThat(TaskStreams.retryable(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS))).isTrue();
        assertThat(TaskStreams.retryable(new IllegalStateException(new ResponseStatusException(HttpStatus.UNAUTHORIZED))))
                .isFalse();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RAG_TEST_JDBC_URL", matches = ".+")
    void rollbackLeaseFencingRetriesAndCancellation() {
        try (var db = new RagTestDatabase()) {
            var tx = new TransactionTemplate(new DataSourceTransactionManager(db.jdbc.getDataSource()));
            var store = new TaskStore(db.jdbc, tx);
            String id = UUID.randomUUID().toString();
            try {
                tx.executeWithoutResult(status -> {
                    store.enqueue(id, db.owner, REPORT, 3, "demo");
                    status.setRollbackOnly();
                });
                assertThatThrownBy(() -> store.get(db.owner, id)).isInstanceOf(ResponseStatusException.class);
                store.enqueue(id, db.owner, REPORT, 3, "demo");
                assertThatThrownBy(() -> store.get("other", id)).isInstanceOf(ResponseStatusException.class);
                var old = store.claim(id, REPORT);
                assertThat(store.claim(id, REPORT)).isNull();
                db.jdbc.update("UPDATE async_task SET lease_until=now() WHERE id=?", id);
                store.reserve();
                var job = store.claim(id, REPORT);
                store.complete(old, () -> fail("旧消费者不能写回"));
                assertThatThrownBy(() -> store.complete(job, () -> { throw new IllegalStateException(); }))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(store.get(db.owner, id).status()).isEqualTo("RUNNING");
                store.fail(job, true, "timeout");
                for (int attempt = 1; attempt <= 3; attempt++) {
                    assertThat(store.get(db.owner, id).status()).isEqualTo("RETRY_WAIT");
                    assertThat(store.claim(id, REPORT)).isNull();
                    db.jdbc.update("UPDATE async_task SET due_at=now() WHERE id=?", id);
                    store.reserve();
                    store.fail(store.claim(id, REPORT), true, "timeout");
                }
                assertThat(store.get(db.owner, id).status()).isEqualTo("FAILED");
                store.retry(db.owner, id);
                var pending = store.claim(id, REPORT);
                store.cancelReport(db.owner, id);
                store.complete(pending, () -> fail("已删除的面试不能写回"));
                assertThatThrownBy(() -> store.get(db.owner, id)).isInstanceOf(ResponseStatusException.class);
            } finally {
                db.jdbc.update("DELETE FROM async_task WHERE id=?", id);
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RAG_TEST_JDBC_URL", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "TASK_TEST_REDIS_URL", matches = ".+")
    @SuppressWarnings("unchecked")
    void recoversPendingAndLostMessagesWithoutDuplicateResults() {
        String url = System.getenv("TASK_TEST_REDIS_URL");
        var client = RedisClient.create(url);
        try (var db = new RagTestDatabase(); var connection = client.connect()) {
            String id = UUID.randomUUID().toString();
            String stream = id + ":REPORT";
            var commands = connection.sync();
            var store = new TaskStore(db.jdbc, new TransactionTemplate(
                    new DataSourceTransactionManager(db.jdbc.getDataSource())));
            var calls = new AtomicInteger();
            var saves = new AtomicInteger();
            var reports = new ReportJob(null, null, null, null, null) {
                @Override
                Runnable prepare(TaskStore.Job job) {
                    calls.incrementAndGet();
                    return saves::incrementAndGet;
                }
            };
            var worker = new TaskStreams(store, reports, null, "demo", url, id);
            try {
                store.enqueue(id, db.owner, REPORT, 3, "demo");
                worker.publish();
                assertThat(commands.xlen(stream)).isOne();
                commands.del(stream);
                db.jdbc.update("UPDATE async_task SET due_at=now() WHERE id=?", id);
                worker.reports();
                worker.publish();
                var abandoned = Consumer.from("interview-workers", "crashed");
                var message = commands.xreadgroup(abandoned, XReadArgs.StreamOffset.lastConsumed(stream)).get(0);
                commands.xclaim(stream, abandoned, new XClaimArgs().minIdleTime(0).idle(Duration.ofMinutes(3)),
                        message.getId());
                worker.reports();
                assertThat(store.get(db.owner, id).status()).isEqualTo("SUCCESS");
                commands.xadd(stream, Map.of("taskId", id));
                worker.reports();
                assertThat(saves.get()).isOne();
                assertThat(calls.get()).isOne();
                assertThat(commands.xlen(stream)).isZero();
            } finally {
                worker.close();
                commands.del(stream);
                db.jdbc.update("DELETE FROM async_task WHERE id=?", id);
            }
        } finally {
            client.shutdown();
        }
    }
}
