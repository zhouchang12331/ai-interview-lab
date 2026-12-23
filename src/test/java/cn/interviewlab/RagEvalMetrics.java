package cn.interviewlab;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

record RagEvalMetrics(double recall, double precision, double mrr, double ndcg) {
    static RagEvalMetrics score(List<KnowledgeBase.Source> results, Set<KnowledgeBase.ChunkId> gold, int k) {
        if (gold.isEmpty() || k < 1) {
            throw new IllegalArgumentException("需要非空相关片段标签和正数 K");
        }
        Set<KnowledgeBase.ChunkId> matched = new HashSet<>();
        double reciprocalRank = 0;
        double dcg = 0;
        for (int i = 0; i < Math.min(results.size(), k); i++) {
            var id = results.get(i).chunkId();
            if (gold.contains(id) && matched.add(id)) {
                if (reciprocalRank == 0) {
                    reciprocalRank = 1.0 / (i + 1);
                }
                dcg += discount(i);
            }
        }
        double ideal = 0;
        for (int i = 0; i < Math.min(gold.size(), k); i++) {
            ideal += discount(i);
        }
        return new RagEvalMetrics((double) matched.size() / gold.size(), (double) matched.size() / k,
                reciprocalRank, dcg / ideal);
    }

    static RagEvalMetrics average(List<RagEvalMetrics> rows) {
        if (rows.isEmpty()) throw new IllegalArgumentException("评测结果为空");
        return new RagEvalMetrics(rows.stream().mapToDouble(RagEvalMetrics::recall).average().orElseThrow(),
                rows.stream().mapToDouble(RagEvalMetrics::precision).average().orElseThrow(),
                rows.stream().mapToDouble(RagEvalMetrics::mrr).average().orElseThrow(),
                rows.stream().mapToDouble(RagEvalMetrics::ndcg).average().orElseThrow());
    }

    private static double discount(int zeroBasedRank) {
        return Math.log(2) / Math.log(zeroBasedRank + 2);
    }
}
