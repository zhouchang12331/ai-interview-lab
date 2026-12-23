package cn.interviewlab;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class RrfMerger {
    private RrfMerger() {}

    record Hit(KnowledgeBase.Source source, double score) {}

    static List<Hit> merge(int k, List<List<KnowledgeBase.Source>> rankings) {
        Map<KnowledgeBase.ChunkId, Hit> fused = new HashMap<>();
        for (var ranking : rankings) {
            Set<KnowledgeBase.ChunkId> seen = new HashSet<>();
            int rank = 0;
            for (var source : ranking) {
                var id = source.chunkId();
                if (seen.add(id)) {
                    Hit vote = new Hit(source, 1.0 / (k + ++rank));
                    fused.merge(id, vote, (first, next) -> new Hit(first.source(), first.score() + next.score()));
                }
            }
        }
        return fused.values().stream().sorted(Comparator.comparingDouble(Hit::score).reversed()
                .thenComparing(hit -> hit.source().documentId())
                .thenComparingInt(hit -> hit.source().ordinal())).toList();
    }
}
