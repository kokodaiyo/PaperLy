package cn.paperly.assistant;

import cn.paperly.defense.StudentBookings.Preview;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class Conversation {
    record Context(List<String> history, List<UUID> sessions, List<UUID> students) {}
    record Action(UUID id, String kind) {}
    record Reply(String text, List<String> rows, String path, Action action) {
        static Reply note(String text, String path) { return new Reply(text, List.of(), path, null); }
    }

    private final String id;
    private final MessageWindowChatMemory memory = MessageWindowChatMemory.builder().maxMessages(8).build();
    List<UUID> sessions;
    List<UUID> students;
    Preview preview;

    Conversation(UUID chat, Context context) {
        id = chat.toString();
        sessions = context.sessions();
        students = context.students();
        var messages = new ArrayList<Message>();
        for (String text : context.history()) {
            messages.add(messages.size() % 2 == 0 ? new UserMessage(text) : new AssistantMessage(text));
        }
        if (!messages.isEmpty()) memory.add(id, messages);
    }

    List<Message> messages() { return memory.get(id); }

    // Store a compact description of the exchange. Never replay a previous authorization or result.
    Context remember(String question, String tool, Reply reply) {
        var summary = tool + "，展示 " + reply.rows().size() + " 条，"
                + (reply.action() == null ? "未执行写操作" : "已给出待确认卡片");
        int length = Math.min(120, question.codePointCount(0, question.length()));
        var excerpt = question.substring(0, question.offsetByCodePoints(0, length));
        memory.add(id, List.of(new UserMessage(excerpt), new AssistantMessage(summary)));
        return new Context(messages().stream().map(Message::getText).toList(), sessions, students);
    }
}
