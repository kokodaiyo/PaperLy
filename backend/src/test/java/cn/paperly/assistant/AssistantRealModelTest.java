package cn.paperly.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

// Opt-in, paid provider check. Only synthetic questions and schemas leave the machine.
@EnabledIfEnvironmentVariable(named = "PAPERLY_TEST_ASSISTANT_LIVE", matches = "true")
class AssistantRealModelTest {
    @Test
    void routeSyntheticQuestions() {
        String name = System.getenv().getOrDefault("PAPERLY_ASSISTANT_MODEL", "deepseek-v4.1-flash-1214");
        var model = new AssistantModel(true, "https://aihubmix.com/v1",
                System.getenv("PAPERLY_ASSISTANT_API_KEY"), name, 25, new ObjectMapper());
        var chat = new Conversation(UUID.randomUUID(), new Conversation.Context(List.of(), List.of(), List.of()));
        var student = new StudentTools(chat, null, null, null);
        var staff = new StaffTools(chat, null, null, "", null);
        var teacher = staff.new Teacher(null, null);
        var admin = staff.new Admin(null, null);
        record Case(Object tools, String question, String tool, String args) {}
        var cases = List.of(
                new Case(student,"老师对我这次开题报告的意见是什么？","myReview","{}"),
                new Case(student,"我可以约哪些答辩场次？","mySessions","{}"),
                new Case(student,"帮我约第二个","prepareBooking","{\"index\":2}"),
                new Case(student,"我想取消当前答辩预约","prepareCancellation","{}"),
                new Case(teacher,"哪些报告还等我审核？","pendingReviews","{}"),
                new Case(teacher,"看第二个同学的提交记录","submissions","{\"student\":\"#2\"}"),
                new Case(teacher,"他按要求修改了吗？","revisionStatus","{\"student\":\"#1\"}"),
                new Case(admin,"各阶段开题的学生分别有多少？","overview","{}"),
                new Case(admin,"各场答辩还有几个名额？","capacity","{}"),
                new Case(admin,"查一下李小样的开题状态","studentStatus","{\"student\":\"李小样\"}"));
        int correct = 0;
        for (var test : cases) {
            if (test.tool().equals("pendingReviews") || test.tool().equals("overview")) {
                chat = new Conversation(UUID.randomUUID(), new Conversation.Context(List.of(), List.of(), List.of()));
            }
            long start = System.nanoTime();
            try {
                var result = model.choose(chat, test.question(), test.tools());
                boolean pass = test.tool().equals(result.name()) && test.args().equals(result.args());
                if (pass) correct++;
                System.out.printf("LIVE %s expected=%s actual=%s args=%s pass=%s ms=%d input=%s output=%s%n",
                        name, test.tool(), result.name(), result.args(), pass, (System.nanoTime()-start)/1_000_000,
                        result.input(), result.output());
                var refs = List.of(UUID.randomUUID(), UUID.randomUUID());
                if (result.name().equals("mySessions")) chat.sessions = refs;
                if (result.name().equals("pendingReviews")) chat.students = refs;
                if (result.name().equals("submissions")) chat.students = refs.subList(0,1);
                chat.remember(test.question(), result.name(), new Conversation.Reply("",List.of("1","2"),"",null));
            } catch (AssistantModel.Failure e) {
                System.out.println("LIVE " + test.tool() + " " + e.getMessage());
                if (e.getMessage().startsWith("HTTP_") || e.getMessage().contains("NETWORK")) break;
            }
        }
        assertThat(correct).isEqualTo(cases.size());
    }
}
