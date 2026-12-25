package cn.interviewlab;

import io.lettuce.core.Consumer;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.StreamMessage;
import io.lettuce.core.XAutoClaimArgs;
import io.lettuce.core.XGroupCreateArgs;
import io.lettuce.core.XReadArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import static cn.interviewlab.TaskStore.Kind;

@Component
@EnableScheduling
class TaskStreams {
    private static final Logger log = LoggerFactory.getLogger(TaskStreams.class);
    private static final String GROUP = "interview-workers";
    private final String consumer = UUID.randomUUID().toString();
    private final TaskStore tasks;
    private final ReportJob reports;
    private final KnowledgeBase knowledge;
    private final String mode;
    private final String prefix;
    private final RedisClient client;
    private StatefulRedisConnection<String, String> connection;
    private final Map<Kind, TaskStore.Job> active = new ConcurrentHashMap<>();
    private final Set<Kind> initialized = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean unavailable = new AtomicBoolean();

    TaskStreams(TaskStore tasks, ReportJob reports, KnowledgeBase knowledge,
                @Value("${spring.ai.model.chat}") String mode,
                @Value("${REDIS_URL:redis://127.0.0.1:${spring.data.redis.port}}") String url,
                @Value("${TASK_STREAM_PREFIX:interviewlab}") String prefix) {
        this.tasks = tasks;
        this.reports = reports;
        this.knowledge = knowledge;
        this.mode = mode;
        this.prefix = prefix;
        var uri = RedisURI.create(url);
        uri.setTimeout(Duration.ofSeconds(2));
        this.client = RedisClient.create(uri);
    }

    private synchronized RedisCommands<String, String> redis() {
        if (connection == null) connection = client.connect();
        return connection.sync();
    }

    private String stream(Kind kind) {
        return prefix + ":" + kind.name();
    }

    @Scheduled(fixedDelay = 1000)
    void publish() {
        try {
            for (var item : tasks.reserve()) {
                redis().xadd(stream(item.kind()), Map.of("taskId", item.id()));
                tasks.published(item.id());
            }
        } catch (io.lettuce.core.RedisException error) {
            disconnected(error);
        }
    }

    @Scheduled(fixedDelay = 500)
    void reports() {
        consume(Kind.REPORT);
    }

    @Scheduled(fixedDelay = 500)
    void indexes() {
        consume(Kind.INDEX);
    }

    @Scheduled(fixedDelay = 20000)
    void heartbeat() {
        active.values().forEach(tasks::renew);
    }

    @SuppressWarnings("unchecked")
    private void consume(Kind kind) {
        String key = stream(kind);
        try {
            var commands = redis();
            if (!initialized.contains(kind)) {
                try {
                    commands.xgroupCreate(XReadArgs.StreamOffset.from(key, "0-0"), GROUP,
                            XGroupCreateArgs.Builder.mkstream());
                } catch (RedisCommandExecutionException error) {
                    if (!error.getMessage().contains("BUSYGROUP")) throw error;
                }
                initialized.add(kind);
            }
            var member = Consumer.from(GROUP, consumer);
            var claimed = commands.xautoclaim(key, new XAutoClaimArgs<String>().consumer(member)
                    .minIdleTime(Duration.ofMinutes(2)).startId("0-0").count(1));
            var messages = claimed.getMessages();
            if (messages.isEmpty()) {
                messages = commands.xreadgroup(member, XReadArgs.Builder.count(1),
                        XReadArgs.StreamOffset.lastConsumed(key));
            }
            if (unavailable.getAndSet(false)) log.info("Redis Stream 已恢复");
            for (var message : messages) handle(commands, kind, message);
        } catch (io.lettuce.core.RedisException error) {
            initialized.remove(kind);
            disconnected(error);
        }
    }

    private void disconnected(Exception error) {
        if (!unavailable.getAndSet(true)) log.warn("Redis Stream 暂不可用，将自动恢复：{}", error.getClass().getSimpleName());
    }

    private void handle(RedisCommands<String, String> commands, Kind kind, StreamMessage<String, String> message) {
        var job = tasks.claim(message.getBody().get("taskId"), kind);
        if (job != null) {
            active.put(kind, job);
            try {
                if (!mode.equals(job.mode())) {
                    tasks.fail(job, false, "运行模式已改变，请恢复原模式后重试。");
                } else {
                    Runnable save = switch (kind) {
                        case REPORT -> reports.prepare(job);
                        case INDEX -> knowledge.prepareIndex(job);
                    };
                    tasks.complete(job, save);
                }
            } catch (RuntimeException error) {
                log.warn("任务 {} 执行异常：{}", job.id(), error.getClass().getSimpleName());
                String reason = error instanceof ResponseStatusException e && e.getStatusCode().value() == 400
                        ? e.getReason() : "处理失败，请检查模型与存储服务后重试。";
                tasks.fail(job, retryable(error), reason);
            } finally {
                active.remove(kind, job);
            }
        }
        // 已完成、已取消或其他消费者持有租约时，重复消息也可确认。
        commands.xack(message.getStream(), GROUP, message.getId());
        commands.xdel(message.getStream(), message.getId());
    }

    static boolean retryable(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.springframework.ai.retry.NonTransientAiException) return false;
            int status = 0;
            if (cause instanceof ResponseStatusException e) status = e.getStatusCode().value();
            if (cause instanceof RestClientResponseException e) status = e.getStatusCode().value();
            if (status >= 400 && status < 500 && status != 408 && status != 429) return false;
        }
        return true;
    }

    @PreDestroy
    void close() {
        if (connection != null) connection.close();
        client.shutdown();
    }
}
