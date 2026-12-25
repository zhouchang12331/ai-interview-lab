package cn.interviewlab;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import static cn.interviewlab.InterviewAgent.*;

@Service
class ReportJob {
    private final InterviewMapper interviews;
    private final InterviewAgent agent;
    private final KnowledgeBase knowledge;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;

    ReportJob(InterviewMapper interviews, InterviewAgent agent, KnowledgeBase knowledge,
              ObjectMapper json, JdbcTemplate jdbc) {
        this.interviews = interviews;
        this.agent = agent;
        this.knowledge = knowledge;
        this.json = json;
        this.jdbc = jdbc;
    }

    Runnable prepare(TaskStore.Job job) {
        var row = interviews.selectOne(new QueryWrapper<Interview>().eq("owner", job.owner())
                .eq("id", job.id()).eq("revision", job.version()).isNull("report"));
        if (row == null) throw new IllegalStateException("面试版本已变化");
        var turns = turns(row);
        String resume = row.resumeId == null ? "" : jdbc.queryForObject(
                "SELECT content FROM resumes WHERE owner=? AND id=?", String.class, row.owner, row.resumeId);
        var context = new Context(row.role, row.difficulty, row.questionLimit, resume, turns);
        var result = agent.evaluate(context, scoringEvidence(row, turns));
        String report;
        try {
            report = json.writeValueAsString(result);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法序列化报告", error);
        }
        return () -> {
            int saved = jdbc.update("""
                    UPDATE interviews SET report=? WHERE id=? AND owner=? AND revision=? AND report IS NULL
                    """, report, row.id, row.owner, row.revision);
            if (saved != 1) throw new IllegalStateException("面试版本已变化");
        };
    }

    private java.util.Map<Integer, List<KnowledgeBase.Source>> scoringEvidence(Interview row, List<Turn> turns) {
        var evidence = new java.util.LinkedHashMap<Integer, List<KnowledgeBase.Source>>();
        if (row.knowledgeTopic == null) {
            return evidence;
        }
        for (int index = 0; index < turns.size(); index++) {
            Turn turn = turns.get(index);
            try {
                var hits = knowledge.searchForScoring(row.owner, row.knowledgeTopic, row.difficulty,
                        InterviewRetrievalQueries.forScoring(row.knowledgeTopic, turn),
                        InterviewRetrievalQueries.answerHint(turn.answer()));
                var supplemental = hits.stream().filter(source -> turn.source() == null
                        || !source.chunkId().equals(turn.source().chunkId())).limit(2).toList();
                if (!supplemental.isEmpty()) {
                    evidence.put(index + 1, supplemental);
                }
            } catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(ReportJob.class).warn(
                        "RAG 评分补充检索失败，沿用出题快照，题号={}，异常类型={}", index + 1,
                        failure.getClass().getSimpleName());
            }
        }
        return evidence;
    }

    List<Turn> turns(Interview row) {
        try {
            return json.readValue(row.turns, new TypeReference<List<Turn>>() {});
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法读取面试记录", error);
        }
    }
}
