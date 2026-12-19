package cn.interviewlab;

import java.util.List;

interface InterviewAgent {
    record Turn(String question, String answer, KnowledgeBase.Source source, String criteria) {
        Turn(String question, String answer) {
            this(question, answer, null, null);
        }
    }
    record Question(String question) {}
    record Review(int questionNumber, Integer score, String evidence, String suggestion) {}
    record Report(Integer score, String summary, List<String> strengths, List<String> improvements,
                  List<Review> reviews) {
        Report(Integer score, String summary, List<String> strengths, List<String> improvements) {
            this(score, summary, strengths, improvements, List.of());
        }
    }
    record Context(String role, String difficulty, int questionLimit, String resume, List<Turn> turns) {}

    Question ask(Context context);
    default Turn askFromKnowledge(Context context, List<KnowledgeBase.Source> sources) {
        throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "知识库面试需要启用 AI 模式。");
    }
    Report evaluate(Context context);
    Report analyze(String resume);
}
