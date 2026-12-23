package cn.interviewlab;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

final class InterviewRetrievalQueries {
    private static final Map<String, List<String>> TOPICS = Map.of(
            "Java", List.of("集合 ConcurrentHashMap", "并发 CAS 线程池", "JVM 垃圾回收", "异常与泛型"),
            "Spring", List.of("@Transactional 事务传播", "Spring Bean 生命周期", "AOP 代理", "依赖注入"),
            "MySQL", List.of("联合索引 回表", "事务隔离 MVCC", "行锁 死锁", "EXPLAIN 执行计划"),
            "Redis", List.of("缓存一致性", "Redis RDB AOF", "缓存淘汰 TTL", "Redis 集群"));
    private static final List<String> EXTRA = List.of("RabbitMQ", "MyBatis-Plus", "Kafka", "Spring Boot");

    private InterviewRetrievalQueries() {}

    static String forQuestion(String role, String topic, String difficulty, String resume, List<InterviewAgent.Turn> turns) {
        List<String> focusAreas = TOPICS.getOrDefault(topic, List.of(topic));
        String previous = turns.stream().map(InterviewAgent.Turn::question)
                .reduce("", (left, right) -> left + " " + right).toLowerCase(Locale.ROOT);
        String focus = focusAreas.stream().filter(area -> Stream.of(area.split(" "))
                        .noneMatch(term -> previous.contains(term.toLowerCase(Locale.ROOT))))
                .findFirst().orElseGet(() -> focusAreas.get(turns.size() % focusAreas.size()));
        return String.join(" ", role, topic, difficulty, focus, technicalTerms(resume));
    }

    static String forScoring(String topic, InterviewAgent.Turn turn) {
        String rubric = turn.criteria() == null ? "" : turn.criteria();
        String anchor = turn.question() + " " + topic + " " + rubric;
        String normalized = anchor.toLowerCase(Locale.ROOT);
        String matchingHints = Stream.of(answerHint(turn.answer()).split(" ")).filter(term -> !term.isBlank())
                .filter(term -> normalized.contains(term.toLowerCase(Locale.ROOT)))
                .reduce("", (prefix, term) -> prefix + " " + term);
        return anchor + " 技术正确性 边界条件 推理依据" + matchingHints;
    }

    static String answerHint(String answer) {
        return technicalTerms(answer);
    }

    private static String technicalTerms(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String normalized = text.toLowerCase(Locale.ROOT);
        return String.join(" ", Stream.concat(TOPICS.values().stream().flatMap(List::stream)
                        .flatMap(area -> Stream.of(area.split(" "))), EXTRA.stream())
                .distinct().sorted().filter(term -> normalized.contains(term.toLowerCase(Locale.ROOT))).limit(8).toList());
    }
}
