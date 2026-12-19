package cn.interviewlab;

import java.util.List;

record ResumeAssessment(int score, String summary, List<Dimension> dimensions, List<Suggestion> suggestions) {
    record Dimension(String label, int score, int maxScore, String reason) {}
    record Suggestion(String original, String issue, String rewrite, KnowledgeBase.Source source) {}
}
