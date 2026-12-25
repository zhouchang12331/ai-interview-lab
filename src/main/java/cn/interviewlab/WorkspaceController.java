package cn.interviewlab;

import java.time.OffsetDateTime;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import static cn.interviewlab.WorkspaceFilter.OWNER;
import static cn.interviewlab.InterviewAgent.*;

@RestController
@RequestMapping("/api")
class WorkspaceController {
    record ResumeView(String id, String filename, Report analysis, OffsetDateTime createdAt) {}
    record TurnView(String question, String answer, KnowledgeBase.Source source) {}
    record InterviewView(String id, String role, String difficulty, int questionLimit, int revision,
                         List<TurnView> turns, Report report, OffsetDateTime createdAt, String knowledgeTopic, TaskStore.View task) {}
    record Snapshot(String mode, List<ResumeView> resumes, List<InterviewView> interviews,
                    List<KnowledgeBase.Document> knowledge) {}
    record Start(@NotBlank @Size(max = 100) String role,
                 @NotNull @Pattern(regexp = "基础|进阶|挑战") String difficulty,
                 @Min(3) @Max(8) int questionLimit,
                 @Size(max = 36) String resumeId,
                 @Pattern(regexp = KnowledgeBase.TOPICS) String knowledgeTopic) {}
    record Answer(@NotBlank @Size(max = 2000) String answer, @NotNull @Min(0) Integer revision) {}

    private final ResumeMapper resumes;
    private final InterviewMapper interviews;
    private final ResumeStorage storage;
    private final InterviewAgent agent;
    private final KnowledgeBase knowledge;
    private final ObjectMapper json;
    private final String mode;
    private final ReportJob reports;
    private final TaskStore tasks;
    private final TransactionTemplate transaction;

    WorkspaceController(ResumeMapper resumes, InterviewMapper interviews, ResumeStorage storage,
                        InterviewAgent agent, KnowledgeBase knowledge, ObjectMapper json,
                        ReportJob reports, TaskStore tasks, TransactionTemplate transaction,
                        @Value("${spring.ai.model.chat}") String mode) {
        this.resumes = resumes;
        this.interviews = interviews;
        this.storage = storage;
        this.agent = agent;
        this.knowledge = knowledge;
        this.json = json;
        this.mode = mode;
        this.reports = reports;
        this.tasks = tasks;
        this.transaction = transaction;
    }

    @GetMapping("/workspace")
    Snapshot workspace(@RequestAttribute(OWNER) String owner) {
        var resumeList = resumes.selectList(new QueryWrapper<Resume>().eq("owner", owner)
                .select("id", "filename", "analysis", "ai_analysis", "created_at").orderByDesc("created_at").last("LIMIT 50"));
        var interviewList = interviews.selectList(new QueryWrapper<Interview>().eq("owner", owner)
                .orderByDesc("created_at").last("LIMIT 50"));
        return new Snapshot(mode, resumeList.stream().map(this::view).toList(),
                interviewList.stream().map(this::view).toList(), knowledge.list(owner));
    }

    @PostMapping("/resumes")
    @ResponseStatus(HttpStatus.CREATED)
    ResumeView upload(@RequestAttribute(OWNER) String owner, @RequestParam("file") MultipartFile file) {
        Resume row = new Resume();
        row.id = UUID.randomUUID().toString();
        row.owner = owner;
        row.filename = storage.filename(file);
        row.content = storage.extract(file, row.filename);
        row.createdAt = OffsetDateTime.now();
        storage.put(row.id, file, row.filename);
        try {
            resumes.insert(row);
        } catch (RuntimeException error) {
            storage.removeAfterFailedUpload(row.id, error);
            throw error;
        }
        return view(row);
    }

    @PostMapping("/resumes/{id}/analysis")
    ResumeView analyze(@RequestAttribute(OWNER) String owner, @PathVariable String id) {
        Resume row = resume(owner, id);
        boolean ai = "openai".equals(mode);
        if ((ai ? row.aiAnalysis : row.analysis) == null) {
            String column = ai ? "ai_analysis" : "analysis";
            String analysis = write(agent.analyze(row.content));
            resumes.update(null, new UpdateWrapper<Resume>().eq("owner", owner).eq("id", id)
                    .isNull(column).set(column, analysis));
            row = resume(owner, id);
        }
        return view(row);
    }

    @GetMapping("/resumes/{id}/file")
    ResponseEntity<byte[]> download(@RequestAttribute(OWNER) String owner, @PathVariable String id) {
        Resume row = resume(owner, id);
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(row.filename, StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(storage.download(row.id));
    }

    @PostMapping("/interviews")
    @ResponseStatus(HttpStatus.CREATED)
    InterviewView start(@RequestAttribute(OWNER) String owner, @Valid @RequestBody Start input) {
        Interview row = new Interview();
        row.id = UUID.randomUUID().toString();
        row.owner = owner;
        row.role = input.role().strip();
        row.difficulty = input.difficulty();
        row.questionLimit = input.questionLimit();
        row.resumeId = input.resumeId() == null || input.resumeId().isBlank() ? null : input.resumeId();
        row.knowledgeTopic = input.knowledgeTopic();
        if (row.knowledgeTopic != null) {
            row.role = "Java 后端";
        }
        row.createdAt = OffsetDateTime.now();
        row.turns = write(List.of(nextQuestion(row, context(row, List.of()))));
        interviews.insert(row);
        return view(row);
    }

    @GetMapping("/interviews/{id}")
    InterviewView detail(@RequestAttribute(OWNER) String owner, @PathVariable String id) {
        return view(interview(owner, id));
    }

    @DeleteMapping("/interviews/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void delete(@RequestAttribute(OWNER) String owner, @PathVariable String id) {
        int revision = interview(owner, id).revision;
        tasks.cancelReport(owner, id);
        int deleted = interviews.delete(new QueryWrapper<Interview>().eq("owner", owner).eq("id", id)
                .eq("revision", revision));
        if (deleted == 0) {
            throw conflict();
        }
    }

    @PostMapping("/interviews/{id}/answers")
    InterviewView answer(@RequestAttribute(OWNER) String owner, @PathVariable String id,
                         @Valid @RequestBody Answer input) {
        Interview row = interview(owner, id);
        if (row.revision >= row.questionLimit) {
            if (sameSubmission(row, input)) return view(row);
            throw conflict();
        }
        if (row.revision != input.revision() || row.report != null) {
            throw conflict();
        }
        if (row.knowledgeTopic != null && !"openai".equals(mode)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请启用 AI 模式继续知识库面试。");
        }
        var turns = new ArrayList<>(reports.turns(row));
        int index = turns.size() - 1;
        Turn previous = turns.get(index);
        turns.set(index, new Turn(previous.question(), input.answer().strip(), previous.source(), previous.criteria()));
        boolean last = turns.size() >= row.questionLimit;
        if (!last) turns.add(nextQuestion(row, context(row, List.copyOf(turns))));
        row.turns = write(turns);
        int revision = row.revision++;
        boolean updated = Boolean.TRUE.equals(transaction.execute(status -> {
            int changed = interviews.update(null, new UpdateWrapper<Interview>().eq("owner", owner).eq("id", id)
                    .eq("revision", revision).set("revision", row.revision).set("turns", row.turns));
            if (changed == 1 && last) tasks.enqueue(id, owner, TaskStore.Kind.REPORT, row.revision, mode);
            return changed == 1;
        }));
        if (!updated) {
            Interview current = interview(owner, id);
            if (last && sameSubmission(current, input)) return view(current);
            throw conflict();
        }
        return view(row);
    }

    private boolean sameSubmission(Interview row, Answer input) {
        return row.revision == row.questionLimit && input.revision() == row.revision - 1
                && input.answer().strip().equals(reports.turns(row).get(row.questionLimit - 1).answer());
    }

    private Turn nextQuestion(Interview row, Context context) {
        if (row.knowledgeTopic == null) {
            return new Turn(agent.ask(context).question(), null);
        }
        String query = InterviewRetrievalQueries.forQuestion(context.role(), row.knowledgeTopic,
                row.difficulty, context.resume(), context.turns());
        var matches = knowledge.search(row.owner, row.knowledgeTopic, row.difficulty, query);
        var unused = matches.stream().filter(source -> context.turns().stream()
                .noneMatch(turn -> turn.source() != null && source.chunkId().equals(turn.source().chunkId()))).toList();
        return agent.askFromKnowledge(context, unused.isEmpty() ? matches : unused);
    }

    private Context context(Interview row, List<Turn> turns) {
        return new Context(row.role, row.difficulty, row.questionLimit,
                row.resumeId == null ? "" : resume(row.owner, row.resumeId).content, turns);
    }

    private Interview interview(String owner, String id) {
        Interview row = interviews.selectOne(new QueryWrapper<Interview>().eq("owner", owner).eq("id", id));
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "面试记录不存在。");
        }
        return row;
    }

    private Resume resume(String owner, String id) {
        Resume row = resumes.selectOne(new QueryWrapper<Resume>().eq("owner", owner).eq("id", id));
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "简历不存在。");
        }
        return row;
    }

    private ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "面试进度已更新，请重新打开记录。");
    }

    private ResumeView view(Resume row) {
        String analysis = "openai".equals(mode) ? row.aiAnalysis : row.analysis;
        return new ResumeView(row.id, row.filename, readReport(analysis), row.createdAt);
    }

    private InterviewView view(Interview row) {
        TaskStore.View task = null;
        if (row.report == null && row.revision == row.questionLimit) {
            task = tasks.get(row.owner, row.id);
            if ("SUCCESS".equals(task.status())) {
                row = interview(row.owner, row.id);
                task = null;
            }
        }
        boolean showSources = row.report != null;
        var visibleTurns = reports.turns(row).stream().map(turn -> new TurnView(turn.question(), turn.answer(),
                showSources ? turn.source() : null)).toList();
        return new InterviewView(row.id, row.role, row.difficulty, row.questionLimit, row.revision,
                visibleTurns, readReport(row.report), row.createdAt, row.knowledgeTopic, task);
    }

    private Report readReport(String value) {
        if (value == null) {
            return null;
        }
        try {
            return json.readValue(value, Report.class);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法读取评估报告", error);
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法保存面试结果", error);
        }
    }
}
