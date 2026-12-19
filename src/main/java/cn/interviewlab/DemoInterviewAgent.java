package cn.interviewlab;

import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "spring.ai.model.chat", havingValue = "demo")
class DemoInterviewAgent implements InterviewAgent {
    private static final List<String> QUESTIONS = List.of(
            "你会如何验证方案的正确性？请举例说明测试范围和边界条件。",
            "如果上线后核心指标异常，你会怎样定位问题？请说明排查顺序。",
            "描述一次你做过的技术取舍。当时有哪些备选方案，你如何作出决定？",
            "如果需求在交付前发生变化，你会如何调整计划并向团队说明影响？",
            "如果需要从头重做这个项目，你会优先改进什么？",
            "请举例说明你如何衡量一个改动带来的实际收益。",
            "请分享一次复盘中发现的问题，以及你后来如何避免它再次发生。"
    );

    @Override
    public Question ask(Context context) {
        if (context.turns().isEmpty()) {
            String detail = context.resume().isBlank() ? "一个近期项目" : "简历中一个与岗位相关的项目";
            return new Question("请结合你应聘的" + context.role() + "岗位，介绍" + detail + "。你承担了哪些工作？");
        }
        int index = context.turns().size() - 1;
        String lastAnswer = context.turns().get(index).answer();
        if (index == 0 && lastAnswer.length() < 80) {
            return new Question("请补充一个具体例子。你遇到了什么难点，采取了哪些步骤，最后如何确认效果？");
        }
        return new Question(QUESTIONS.get(index));
    }

    @Override
    public Report evaluate(Context context) {
        long detailed = context.turns().stream().filter(turn -> turn.answer().length() >= 80).count();
        int score = 50 + (int) (30 * detailed / context.turns().size());
        return new Report(score, "演示规则统计了回答的完整度。有 " + detailed + " 道回答达到 80 字。",
                List.of("完成了 " + context.turns().size() + " 道练习题"),
                List.of("补充你的具体行动、技术取舍和可验证的结果。", "尝试用情境、任务、行动、结果来组织回答。"));
    }

    @Override
    public Report analyze(String resume) {
        return new Report(resume.length() >= 300 ? 75 : 55, "演示规则读取了 " + resume.length() + " 字的简历内容。",
                List.of("简历包含可供面试引用的文本"),
                List.of("为每个主要项目补充职责、决策依据和量化成果。"));
    }
}
