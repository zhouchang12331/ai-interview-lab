package cn.interviewlab;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static cn.interviewlab.WorkspaceFilter.OWNER;

@RestController
@RequestMapping("/api/resumes/{resumeId}/assessments")
class ResumeAssessmentController {
    private static final java.util.Map<String, String> LEVELS = java.util.Map.of(
            "初级", "基础", "中级", "进阶", "高级", "挑战");

    record Request(@NotNull @Pattern(regexp = "初级|中级|高级") String targetLevel) {}
    record Entry(String id, String targetLevel, int score, OffsetDateTime createdAt) {}
    record Assessment(Entry entry, ResumeAssessment report) {}

    private final ResumeMapper resumes;
    private final JdbcTemplate jdbc;
    private final KnowledgeBase knowledge;
    private final ObjectProvider<SpringAiInterviewAgent> agents;
    private final ObjectMapper json;

    ResumeAssessmentController(ResumeMapper resumes, JdbcTemplate jdbc, KnowledgeBase knowledge,
                               ObjectProvider<SpringAiInterviewAgent> agents, ObjectMapper json) {
        this.resumes = resumes;
        this.jdbc = jdbc;
        this.knowledge = knowledge;
        this.agents = agents;
        this.json = json;
    }

    @GetMapping
    List<Entry> history(@RequestAttribute(OWNER) String owner, @PathVariable String resumeId) {
        resume(owner, resumeId);
        return jdbc.query("""
                SELECT id, target_level, score, created_at FROM resume_assessments
                WHERE resume_id = ? ORDER BY created_at DESC, id DESC
                """, (row, index) -> entry(row), resumeId);
    }

    @GetMapping("/{id}")
    Assessment detail(@RequestAttribute(OWNER) String owner, @PathVariable String resumeId, @PathVariable String id) {
        resume(owner, resumeId);
        return jdbc.query("SELECT * FROM resume_assessments WHERE resume_id = ? AND id = ?",
                (row, index) -> new Assessment(entry(row), decode(row.getString("report"))), resumeId, id)
                .stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "简历评估记录不存在。"));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Assessment create(@RequestAttribute(OWNER) String owner, @PathVariable String resumeId,
                      @Valid @RequestBody Request request) {
        Resume resume = resume(owner, resumeId);
        var agent = agents.getIfAvailable();
        if (agent == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请启用 AI 模式后再评估简历。");
        }
        var sources = knowledge.searchForResume(owner, LEVELS.get(request.targetLevel()), resume.content);
        var report = agent.assessResume(resume.content, request.targetLevel(), sources);
        String id = UUID.randomUUID().toString();
        Entry saved = jdbc.queryForObject("""
                INSERT INTO resume_assessments (id, resume_id, target_level, score, report)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id, target_level, score, created_at
                """, (row, index) -> entry(row), id, resumeId, request.targetLevel(), report.score(), encode(report));
        return new Assessment(saved, report);
    }

    private Resume resume(String owner, String id) {
        Resume row = resumes.selectOne(new QueryWrapper<Resume>().eq("owner", owner).eq("id", id));
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "简历不存在。");
        }
        return row;
    }

    private Entry entry(ResultSet row) throws SQLException {
        return new Entry(row.getString("id"), row.getString("target_level"), row.getInt("score"),
                row.getObject("created_at", OffsetDateTime.class));
    }

    private ResumeAssessment decode(String report) {
        try {
            return json.readValue(report, ResumeAssessment.class);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法读取简历评估", error);
        }
    }

    private String encode(ResumeAssessment report) {
        try {
            return json.writeValueAsString(report);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法保存简历评估", error);
        }
    }
}
