package cn.interviewlab;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.http.HttpStatus;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

record KnowledgeFile(String filename, String contentType, List<Chunk> chunks) {
    record Chunk(int ordinal, String location, String text, String section) {}

    private static final int CHUNK_SIZE = 900;
    private static final int MAX_CHUNK_SIZE = 1100;
    private static final int OVERLAP = 96;
    private static final int MAX_CHUNKS = 100;
    private static final Map<String, String> TYPES = Map.of(
            "md", "text/markdown", "markdown", "text/markdown", "txt", "text/plain",
            "pdf", "application/pdf", "doc", "application/msword",
            "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");

    static KnowledgeFile validate(MultipartFile file) {
        String original = file.getOriginalFilename();
        String filename = original == null ? "" : original.replace('\\', '/').strip();
        filename = filename.substring(filename.lastIndexOf('/') + 1);
        int dot = filename.lastIndexOf('.');
        String extension = dot < 1 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (file.isEmpty() || filename.length() > 255 || filename.chars().anyMatch(Character::isISOControl)
                || !TYPES.containsKey(extension)) {
            throw invalid("请上传 Markdown、UTF-8 TXT、Word 或 PDF 文件。");
        }

        return new KnowledgeFile(filename, TYPES.get(extension), List.of());
    }

    static KnowledgeFile read(MultipartFile file) {
        try {
            return parse(validate(file).filename(), file.getBytes());
        } catch (IOException error) {
            throw invalid("无法读取文件。");
        }
    }

    static KnowledgeFile parse(String filename, byte[] bytes) {
        String extension = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        List<Chunk> chunks = new ArrayList<>();
        try {
            switch (extension) {
                case "pdf" -> readPdf(bytes, chunks);
                case "doc" -> {
                    try (var input = new java.io.ByteArrayInputStream(bytes); var extractor = new WordExtractor(input)) {
                        split(extractor.getText(), "", chunks);
                    }
                }
                case "docx" -> {
                    try (var input = new java.io.ByteArrayInputStream(bytes);
                         var extractor = new XWPFWordExtractor(new XWPFDocument(input))) {
                        split(extractor.getText(), "", chunks);
                    }
                }
                default -> {
                    var decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes));
                    if (decoded.toString().indexOf(0) >= 0) {
                        throw invalid("Markdown 和 TXT 必须使用 UTF-8 文本。");
                    }
                    String text = decoded.toString().replace("\uFEFF", "");
                    if ("txt".equals(extension)) {
                        split(text, "", chunks);
                    } else {
                        for (var section : MarkdownSections.parse(text)) {
                            split(section.body(), "", section.path(), chunks);
                        }
                    }
                }
            }
        } catch (ResponseStatusException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw invalid("无法提取文件文本，请检查格式、文件是否加密，以及 PDF 是否包含可选文字。");
        }
        if (chunks.isEmpty()) {
            throw invalid("未提取到文字。扫描版 PDF 需要先做 OCR。");
        }
        return new KnowledgeFile(filename, TYPES.get(extension), List.copyOf(chunks));
    }

    private static void readPdf(byte[] bytes, List<Chunk> chunks) throws IOException {
        try (var document = Loader.loadPDF(bytes)) {
            if (document.getNumberOfPages() > 60) {
                throw invalid("知识文档的 PDF 最多支持 60 页。");
            }
            var stripper = new PDFTextStripper();
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                split(stripper.getText(document), "第 " + page + " 页 · ", chunks);
            }
        }
    }

    private static void split(String raw, String location, List<Chunk> chunks) {
        split(raw, location, "", chunks);
    }

    private static void split(String raw, String location, String section, List<Chunk> chunks) {
        String text = raw.replace("\uFEFF", "").replace("\u0000", "").replace("\r\n", "\n").replace('\r', '\n').strip();
        for (int start = 0; start < text.length();) {
            if (chunks.size() == MAX_CHUNKS) {
                throw invalid("文档文字过多，请拆分为多个文件后上传。");
            }
            int end = Math.min(text.length(), start + MAX_CHUNK_SIZE);
            int next = end;
            if (end < text.length()) {
                int paragraph = text.lastIndexOf("\n\n", end - 2);
                if (paragraph >= start + CHUNK_SIZE / 2) {
                    end = paragraph;
                    next = paragraph + 2;
                } else {
                    end = Math.min(start + CHUNK_SIZE, end);
                    int sentence = end;
                    while (sentence > start + CHUNK_SIZE / 2 && "。！？；\n".indexOf(text.charAt(sentence - 1)) < 0) {
                        sentence--;
                    }
                    if (sentence > start + CHUNK_SIZE / 2) {
                        end = sentence;
                    }
                    if (Character.isLowSurrogate(text.charAt(end))) {
                        end--;
                    }
                    next = end - OVERLAP;
                    if (Character.isLowSurrogate(text.charAt(next))) {
                        next--;
                    }
                }
            }
            int ordinal = chunks.size() + 1;
            String excerpt = text.substring(start, end).strip();
            if (!excerpt.isEmpty()) {
                String content = section.isEmpty() ? excerpt : section + "\n\n" + excerpt;
                chunks.add(new Chunk(ordinal, location + "片段 " + ordinal, content, section));
            }
            start = next;
        }
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
