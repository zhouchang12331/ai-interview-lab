package cn.interviewlab;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import static cn.interviewlab.WorkspaceFilter.OWNER;

@RestController
@RequestMapping("/api/knowledge")
class KnowledgeController {
    private final KnowledgeBase knowledge;
    private final ResumeStorage storage;

    KnowledgeController(KnowledgeBase knowledge, ResumeStorage storage) {
        this.knowledge = knowledge;
        this.storage = storage;
    }

    @GetMapping
    List<KnowledgeBase.Document> list(@RequestAttribute(OWNER) String owner) {
        return knowledge.list(owner);
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    KnowledgeBase.Document upload(@RequestAttribute(OWNER) String owner, @RequestParam("file") MultipartFile file,
                                  @RequestParam("topic") String topic, @RequestParam("difficulty") String difficulty) {
        if (!topic.matches(KnowledgeBase.TOPICS) || !difficulty.matches(KnowledgeBase.DIFFICULTIES)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择 Java 后端主题和难度。");
        }
        return knowledge.upload(owner, topic, difficulty, file);
    }

    @GetMapping("/{id}")
    KnowledgeBase.Document detail(@RequestAttribute(OWNER) String owner, @PathVariable String id) {
        return knowledge.get(owner, id);
    }

    @GetMapping("/{id}/file")
    ResponseEntity<byte[]> download(@RequestAttribute(OWNER) String owner, @PathVariable String id) {
        var document = knowledge.get(owner, id);
        String disposition = ContentDisposition.attachment().filename(document.filename(), StandardCharsets.UTF_8)
                .build().toString();
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition).header("X-Content-Type-Options", "nosniff")
                .body(storage.download(KnowledgeBase.BUCKET, id));
    }
}
