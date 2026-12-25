package cn.interviewlab;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import static cn.interviewlab.WorkspaceFilter.OWNER;

@RestController
@RequestMapping("/api/tasks")
class TaskController {
    private final TaskStore tasks;
    private final ConcurrentHashMap<SseEmitter, Subscription> listeners = new ConcurrentHashMap<>();

    TaskController(TaskStore tasks) {
        this.tasks = tasks;
    }

    @GetMapping("/{id}")
    TaskStore.View status(@RequestAttribute(OWNER) String owner, @PathVariable String id) {
        return tasks.get(owner, id);
    }

    @PostMapping("/{id}/retry")
    TaskStore.View retry(@RequestAttribute(OWNER) String owner, @PathVariable String id) {
        return tasks.retry(owner, id);
    }

    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter events(@RequestAttribute(OWNER) String owner, @PathVariable String id) throws IOException {
        var snapshot = tasks.get(owner, id);
        var emitter = new SseEmitter(300_000L);
        emitter.onCompletion(() -> listeners.remove(emitter));
        emitter.onTimeout(() -> listeners.remove(emitter));
        emitter.onError(error -> listeners.remove(emitter));
        emitter.send(snapshot);
        if (terminal(snapshot)) emitter.complete();
        else listeners.put(emitter, new Subscription(owner, snapshot, System.nanoTime()));
        return emitter;
    }

    private record Subscription(String owner, TaskStore.View last, long sentAt) {}

    private boolean terminal(TaskStore.View task) {
        return "SUCCESS".equals(task.status()) || "FAILED".equals(task.status());
    }

    // 以已提交的数据库快照为准，重连、跨实例执行都能恢复最新进度。
    @Scheduled(fixedDelay = 1000)
    void notifyChanges() {
        listeners.forEach((emitter, subscription) -> {
            try {
                var task = tasks.get(subscription.owner(), subscription.last().id());
                long now = System.nanoTime();
                if (!task.equals(subscription.last())) emitter.send(task);
                else if (now - subscription.sentAt() > 15_000_000_000L) emitter.send(SseEmitter.event().comment("ping"));
                else return;
                if (terminal(task)) {
                    listeners.remove(emitter);
                    emitter.complete();
                } else {
                    listeners.replace(emitter, subscription, new Subscription(subscription.owner(), task, now));
                }
            } catch (IOException | RuntimeException error) {
                listeners.remove(emitter);
                emitter.complete();
            }
        });
    }
}
